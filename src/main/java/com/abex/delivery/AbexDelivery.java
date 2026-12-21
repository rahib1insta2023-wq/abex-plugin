package com.abex.delivery;

import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import com.google.gson.*;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;

public class AbexDelivery extends JavaPlugin {

    private static final String API_KEY = "AIzaSyDUNJFGmKxu3HFvdW_kQczHLzuwefOQo04";
    private static final String PROJECT_ID = "abex-786e7";
    private static final String RTDB_URL = "https://abex-786e7-default-rtdb.asia-southeast1.firebasedatabase.app";

    private String email, password, storeId, ownerUID;
    private String idToken, refreshToken;
    private long tokenExpiry = 0;

    private String setupCode = null;
    private boolean isSetupMode = false;
    private int setupPollCount = 0;

    private volatile boolean streaming = false;
    private Thread streamThread = null;
    private Set<String> processedIds = Collections.synchronizedSet(new HashSet<>());

    @Override
    public void onEnable() {
        loadData();
        startExpiryTimer();
        if (email == null || storeId == null || ownerUID == null) {
            getLogger().info("========================================");
            getLogger().info(" AbexDelivery - Not Connected Yet");
            getLogger().info(" Type '/abex setup' in Minecraft to connect.");
            getLogger().info("========================================");
            return;
        }
        if (!signIn()) {
            getLogger().warning("========================================");
            getLogger().warning(" AbexBase login FAILED");
            getLogger().warning(" Run: /abex reset");
            getLogger().warning(" Then: /abex setup");
            getLogger().warning("========================================");
            return;
        }
        startRTDBStream();
        getLogger().info("========================================");
        getLogger().info(" AbexDelivery connected to store: " + storeId);
        getLogger().info(" Mode: RTDB Realtime Streaming (instant)");
        getLogger().info("========================================");
    }

    // ═══════════════════════════════════════════════
    // RTDB SSE STREAMING
    // ═══════════════════════════════════════════════
    private void startRTDBStream() {
        stopRTDBStream();
        streaming = true;
        streamThread = new Thread(this::streamLoop, "AbexRTDB-Stream");
        streamThread.setDaemon(true);
        streamThread.start();
    }

    private void stopRTDBStream() {
        streaming = false;
        if (streamThread != null) {
            streamThread.interrupt();
            streamThread = null;
        }
    }

    private void streamLoop() {
        while (streaming && !Thread.currentThread().isInterrupted()) {
            try {
                if (!refreshTokenIfNeeded()) {
                    Thread.sleep(15000);
                    continue;
                }
                String urlStr = RTDB_URL + "/deliveries/" + ownerUID + ".json?auth=" + idToken;
                URL url = new URL(urlStr);
                HttpURLConnection c = (HttpURLConnection) url.openConnection();
                c.setRequestMethod("GET");
                c.setRequestProperty("Accept", "text/event-stream");
                c.setRequestProperty("Cache-Control", "no-cache");
                c.setConnectTimeout(15000);
                c.setReadTimeout(0);

                int code = c.getResponseCode();
                if (code != 200) {
                    getLogger().warning("RTDB stream HTTP " + code + " — retrying in 20s");
                    Thread.sleep(20000);
                    continue;
                }

                getLogger().info("🎧 RTDB stream connected (instant delivery active)");

                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    String eventType = null;
                    StringBuilder dataBuf = new StringBuilder();

                    while (streaming && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (eventType != null && dataBuf.length() > 0) {
                                handleSSEEvent(eventType, dataBuf.toString());
                            }
                            eventType = null;
                            dataBuf.setLength(0);
                            continue;
                        }
                        if (line.startsWith("event: ")) {
                            eventType = line.substring(7).trim();
                        } else if (line.startsWith("data: ")) {
                            if (dataBuf.length() > 0) dataBuf.append("\n");
                            dataBuf.append(line.substring(6));
                        }
                    }
                }
                getLogger().warning("RTDB stream disconnected — reconnecting...");
                Thread.sleep(3000);

            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                if (streaming) {
                    getLogger().warning("Stream error: " + e.getMessage() + " — retry in 10s");
                    try { Thread.sleep(10000); } catch (InterruptedException ignored) { break; }
                }
            }
        }
    }

    private void handleSSEEvent(String eventType, String data) {
        try {
            if ("keep-alive".equals(eventType)) return;
            if ("cancel".equals(eventType) || "auth_revoked".equals(eventType)) {
                idToken = null;
                return;
            }
            JsonObject event = new JsonParser().parse(data).getAsJsonObject();
            String path = event.get("path").getAsString();
            JsonElement body = event.get("data");
            if (body == null || !body.isJsonObject()) return;

            if (path.equals("/")) {
                // connect/reconnect: all waiting deliveries, oldest first
                Map<String, JsonElement> all = new TreeMap<>();
                for (Map.Entry<String, JsonElement> e : body.getAsJsonObject().entrySet()) all.put(e.getKey(), e.getValue());
                for (Map.Entry<String, JsonElement> e : all.entrySet()) {
                    deliver(e.getKey(), e.getValue());
                }
            } else if (path.indexOf('/', 1) < 0) {
                deliver(path.substring(1), body);
            }
        } catch (Exception e) {
            getLogger().warning("SSE handle error: " + e.getMessage());
        }
    }

    private void deliver(String deliveryId, JsonElement element) {
        if (element == null || !element.isJsonObject()) return;
        JsonObject d = element.getAsJsonObject();
        if (d.has("delivered") && d.get("delivered").getAsBoolean()) return;
        List<String> cmds = strings(d, "commands");
        if (cmds.isEmpty() || !processedIds.add(deliveryId)) return;

        final String playerName = text(d, "username", "Player");
        final String store = text(d, "storeName", storeId);
        List<String> itemNames = strings(d, "itemNames");
        final String itemsText = itemNames.isEmpty() ? "Unknown" : String.join(", ", itemNames);

        Bukkit.getScheduler().runTask(this, () -> {
            for (String raw : cmds) run(raw.replace("{player}", playerName));
            addExpiries(d, playerName);

                for (Player p : Bukkit.getOnlinePlayers()) {
                    try {
                        p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1.0f, 1.0f);
                        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1.0f, 1.5f);
                    } catch (Exception ignored) {}
                }

                Bukkit.broadcastMessage("");
                Bukkit.broadcastMessage("§8§m                                                        ");
                Bukkit.broadcastMessage("§6§l  ✦ §e§lORDER §a§lDELIVERED §e§l✦");
                Bukkit.broadcastMessage("§8§m                                                        ");
                Bukkit.broadcastMessage("§f  §b§l▶ §fPlayer: §e§l" + playerName);
                Bukkit.broadcastMessage("§f  §b§l▶ §fStore:  §a§l" + store);
                Bukkit.broadcastMessage("§f  §b§l▶ §fItem:   §d§l" + itemsText);
                Bukkit.broadcastMessage("§f  §b§l▶ §a§lSay §e§lGG §a§lfor §e§l" + playerName + " §a§l!");
                Bukkit.broadcastMessage("§8§m                                                        ");
                Bukkit.broadcastMessage("");

            Bukkit.getScheduler().runTaskAsynchronously(this, () -> markDeliveredRTDB(deliveryId));
            getLogger().info("Delivered order " + deliveryId + " to " + playerName);
        });
    }

    private void run(String raw) {
        String cmd = raw.startsWith("/") ? raw.substring(1) : raw;
        try { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd); }
        catch (Exception ex) { getLogger().warning("Cmd failed: " + cmd); }
    }

    private static String text(JsonObject o, String key, String fallback) {
        return o.has(key) && !o.get(key).getAsString().isEmpty() ? o.get(key).getAsString() : fallback;
    }

    private static List<String> strings(JsonObject o, String key) {
        List<String> out = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray()) {
            for (JsonElement e : o.getAsJsonArray(key)) if (!e.isJsonNull()) out.add(e.getAsString());
        }
        return out;
    }

    // ═══ RANK EXPIRY (saved in expiries.yml, survives restart) ═══
    private void addExpiries(JsonObject d, String player) {
        if (!d.has("expiries") || !d.get("expiries").isJsonArray()) return;
        File file = new File(getDataFolder(), "expiries.yml");
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        for (JsonElement e : d.getAsJsonArray("expiries")) {
            JsonObject x = e.getAsJsonObject();
            // same player + same product bought again = time is added
            String key = (player + "_" + text(x, "productId", "item")).replaceAll("[^A-Za-z0-9_-]", "-");
            long from = Math.max(System.currentTimeMillis(), y.getLong(key + ".at", 0));
            y.set(key + ".at", from + x.get("durationMs").getAsLong());
            List<String> cmds = new ArrayList<>();
            for (String c : strings(x, "commands")) cmds.add(c.replace("{player}", player));
            y.set(key + ".commands", cmds);
        }
        try { y.save(file); }
        catch (IOException ex) { getLogger().warning("Failed to save expiries.yml: " + ex.getMessage()); }
    }

    private void startExpiryTimer() {
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            File file = new File(getDataFolder(), "expiries.yml");
            if (!file.exists()) return;
            YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
            boolean changed = false;
            for (String key : y.getKeys(false)) {
                if (y.getLong(key + ".at") > System.currentTimeMillis()) continue;
                for (String c : y.getStringList(key + ".commands")) run(c);
                y.set(key, null);
                changed = true;
            }
            if (!changed) return;
            try { y.save(file); }
            catch (IOException ex) { getLogger().warning("Failed to save expiries.yml: " + ex.getMessage()); }
        }, 200L, 600L);
    }

    // ═══════════════════════════════════════════════
    // markDeliveredRTDB — PATCH → PUT
    // ═══════════════════════════════════════════════
    private void markDeliveredRTDB(String deliveryId) {
        try {
            if (idToken == null) refreshTokenIfNeeded();

            // ─── PUT delivered: true ───
            String url1 = RTDB_URL + "/deliveries/" + ownerUID + "/" + deliveryId + "/delivered.json?auth=" + idToken;
            URL u1 = new URL(url1);
            HttpURLConnection c1 = (HttpURLConnection) u1.openConnection();
            c1.setRequestMethod("PUT");
            c1.setDoOutput(true);
            c1.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c1.getOutputStream()) {
                o.write("true".getBytes(StandardCharsets.UTF_8));
            }
            int code1 = c1.getResponseCode();
            if (code1 != 200) getLogger().warning("markDelivered(delivered) HTTP " + code1);

            // ─── PUT deliveredAt: timestamp ───
            String url2 = RTDB_URL + "/deliveries/" + ownerUID + "/" + deliveryId + "/deliveredAt.json?auth=" + idToken;
            URL u2 = new URL(url2);
            HttpURLConnection c2 = (HttpURLConnection) u2.openConnection();
            c2.setRequestMethod("PUT");
            c2.setDoOutput(true);
            c2.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c2.getOutputStream()) {
                o.write(String.valueOf(System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8));
            }
            int code2 = c2.getResponseCode();
            if (code2 != 200) getLogger().warning("markDelivered(deliveredAt) HTTP " + code2);

            getLogger().info("✅ Marked delivery " + deliveryId + " as delivered");
        } catch (Exception e) {
            getLogger().warning("markDelivered error: " + e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════
    // COMMANDS
    // ═══════════════════════════════════════════════
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!cmd.getName().equalsIgnoreCase("abex")) return false;
        if (args.length == 0) { showHelp(sender); return true; }
        switch (args[0].toLowerCase()) {
            case "setup": handleSetup(sender); return true;
            case "status": showStatus(sender); return true;
            case "reset": handleReset(sender); return true;
            default: showHelp(sender); return true;
        }
    }

    private void showHelp(CommandSender s) {
        s.sendMessage("§6§l═══ AbexDelivery ═══");
        s.sendMessage("§e/abex setup §7- Connect to your store");
        s.sendMessage("§e/abex status §7- Show connection status");
        s.sendMessage("§e/abex reset §7- Disconnect");
    }

    private void handleSetup(CommandSender s) {
        if (email != null && storeId != null) {
            s.sendMessage("§cAlready connected to: §e" + storeId);
            s.sendMessage("§7Run §e/abex reset §7first.");
            return;
        }
        if (isSetupMode) {
            s.sendMessage("§eSetup in progress. Code: §a" + setupCode);
            return;
        }
        setupCode = "ABX-" + randomCode(4) + "-" + randomCode(4);
        isSetupMode = true;
        setupPollCount = 0;
        if (!createSetupEntry()) {
            s.sendMessage("§cFailed to create setup. Check internet.");
            isSetupMode = false;
            setupCode = null;
            return;
        }
        s.sendMessage("");
        s.sendMessage("§6§l╔══════════════════════════════╗");
        s.sendMessage("§6§l║    §e§lABEXDELIVERY SETUP§6§l    ║");
        s.sendMessage("§6§l╠══════════════════════════════╣");
        s.sendMessage("§6§l║  §fCode: §a§l" + setupCode + "  §6§l");
        s.sendMessage("§6§l╠══════════════════════════════╣");
        s.sendMessage("§6§l║  §71. Open Control Room      §6§l║");
        s.sendMessage("§6§l║  §72. Click 'Connect Plugin' §6§l║");
        s.sendMessage("§6§l║  §73. Enter this code        §6§l║");
        s.sendMessage("§6§l╚══════════════════════════════╝");
        s.sendMessage("");
        s.sendMessage("§7Waiting... §8(expires in 10 min)");
        pollSetup();
    }

    private void pollSetup() {
        if (!isSetupMode || setupCode == null) return;
        if (setupPollCount++ > 200) {
            isSetupMode = false;
            deleteSetupEntry();
            Bukkit.broadcastMessage("§c[AbexDelivery] Setup timed out.");
            setupCode = null;
            return;
        }
        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
            if (!isSetupMode || setupCode == null) return;
            try {
                String res = fetchSetupEntry();
                if (res == null) { pollSetup(); return; }
                String status = jsonValue(res, "status");
                if ("connected".equals(status)) {
                    String newEmail = jsonValue(res, "pluginEmail");
                    String newPassword = jsonValue(res, "pluginPassword");
                    String newStoreId = jsonValue(res, "storeId");
                    String newOwnerUID = jsonValue(res, "ownerUID");
                    if (newEmail != null && newPassword != null && newStoreId != null && newOwnerUID != null) {
                        email = newEmail;
                        password = newPassword;
                        storeId = newStoreId;
                        ownerUID = newOwnerUID;
                        saveData();
                        deleteSetupEntry();
                        Bukkit.broadcastMessage("§a§l[AbexDelivery] §r§aConnected to: §e" + storeId);
                        Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
                            if (signIn()) {
                                isSetupMode = false;
                                setupCode = null;
                                startRTDBStream();
                                Bukkit.broadcastMessage("§a§l[AbexDelivery] §r§aLogin successful! Plugin is live. ⚡");
                            } else {
                                Bukkit.getScheduler().runTaskLaterAsynchronously(this, () -> {
                                    if (signIn()) {
                                        isSetupMode = false;
                                        setupCode = null;
                                        startRTDBStream();
                                        Bukkit.broadcastMessage("§a§l[AbexDelivery] §r§aLogin successful! Plugin is live. ⚡");
                                    } else {
                                        Bukkit.broadcastMessage("§c[AbexDelivery] Login failed. Run /abex reset then /abex setup again.");
                                        isSetupMode = false;
                                        setupCode = null;
                                    }
                                }, 20L * 20);
                            }
                        }, 20L * 10);
                        return;
                    }
                }
            } catch (Exception ignored) {}
            pollSetup();
        }, 60L);
    }

    private void handleReset(CommandSender s) {
        email = null; password = null; storeId = null; ownerUID = null;
        idToken = null; refreshToken = null; tokenExpiry = 0;
        isSetupMode = false;
        processedIds.clear();
        stopRTDBStream();
        if (setupCode != null) { deleteSetupEntry(); setupCode = null; }
        File dataFile = new File(getDataFolder(), "data.yml");
        if (dataFile.exists()) dataFile.delete();
        s.sendMessage("§aReset complete. Run §e/abex setup §ato reconnect.");
    }

    private void showStatus(CommandSender s) {
        if (email == null) {
            s.sendMessage("§6Status: §cNot connected");
            return;
        }
        s.sendMessage("§6§l═══ AbexDelivery ═══");
        s.sendMessage("§7Store: §f" + storeId);
        s.sendMessage("§7Email: §f" + email);
        if (idToken != null && System.currentTimeMillis() < tokenExpiry) {
            s.sendMessage("§7Auth: §a§lCONNECTED ✓");
        } else {
            s.sendMessage("§7Auth: §eLogged out (will retry)");
        }
        s.sendMessage("§7Stream: " + (streaming ? "§a§lLIVE ⚡" : "§cOffline"));
    }

    // ═══════════════════════════════════════════════
    // AUTH
    // ═══════════════════════════════════════════════
    private boolean signIn() {
        try {
            URL url = new URL("https://identitytoolkit.googleapis.com/v1/accounts:signInWithPassword?key=" + API_KEY);
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            String body = "{\"email\":\"" + esc(email) + "\",\"password\":\"" + esc(password) + "\",\"returnSecureToken\":true}";
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            int code = c.getResponseCode();
            if (code != 200) {
                String err = "";
                try { err = readAll(c.getErrorStream()); } catch (Exception ignored) {}
                getLogger().warning("Login HTTP " + code + ": " + err);
                return false;
            }
            String res = readAll(c.getInputStream());
            idToken = jsonValue(res, "idToken");
            refreshToken = jsonValue(res, "refreshToken");
            String expiresIn = jsonValue(res, "expiresIn");
            long secs = 3600;
            try { secs = Long.parseLong(expiresIn); } catch (Exception ignored) {}
            tokenExpiry = System.currentTimeMillis() + (secs - 60) * 1000L;
            return idToken != null;
        } catch (Exception e) {
            getLogger().warning("Login exception: " + e.getMessage());
            return false;
        }
    }

    private boolean refreshTokenIfNeeded() {
        if (idToken != null && System.currentTimeMillis() < tokenExpiry) return true;
        if (refreshToken == null) return signIn();
        try {
            URL url = new URL("https://securetoken.googleapis.com/v1/token?key=" + API_KEY);
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            String body = "grant_type=refresh_token&refresh_token=" + refreshToken;
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            if (c.getResponseCode() != 200) return signIn();
            String res = readAll(c.getInputStream());
            idToken = jsonValue(res, "id_token");
            refreshToken = jsonValue(res, "refresh_token");
            tokenExpiry = System.currentTimeMillis() + 55 * 60 * 1000L;
            return idToken != null;
        } catch (Exception e) { return signIn(); }
    }

    // ═══════════════════════════════════════════════
    // SETUP ENTRY (Firestore REST)
    // ═══════════════════════════════════════════════
    private boolean createSetupEntry() {
        try {
            String url = "https://firestore.googleapis.com/v1/projects/" + PROJECT_ID
                    + "/databases/(default)/documents/plugin-setup?documentId=" + setupCode;
            String body = "{\"fields\":{"
                    + "\"status\":{\"stringValue\":\"waiting\"},"
                    + "\"createdAt\":{\"integerValue\":\"" + System.currentTimeMillis() + "\"}"
                    + "}}";
            URL u = new URL(url);
            HttpURLConnection c = (HttpURLConnection) u.openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
            return c.getResponseCode() == 200;
        } catch (Exception e) { return false; }
    }

    private String fetchSetupEntry() {
        try {
            URL url = new URL("https://firestore.googleapis.com/v1/projects/" + PROJECT_ID
                    + "/databases/(default)/documents/plugin-setup/" + setupCode);
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("GET");
            if (c.getResponseCode() != 200) return null;
            return readAll(c.getInputStream());
        } catch (Exception e) { return null; }
    }

    private void deleteSetupEntry() {
        try {
            URL url = new URL("https://firestore.googleapis.com/v1/projects/" + PROJECT_ID
                    + "/databases/(default)/documents/plugin-setup/" + setupCode);
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setRequestMethod("DELETE");
            c.getResponseCode();
        } catch (Exception ignored) {}
    }

    // ═══════════════════════════════════════════════
    // DATA PERSISTENCE
    // ═══════════════════════════════════════════════
    private void loadData() {
        File dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) return;
        try {
            Properties props = new Properties();
            try (FileInputStream in = new FileInputStream(dataFile)) { props.load(in); }
            email = props.getProperty("email");
            password = props.getProperty("password");
            storeId = props.getProperty("store-id");
            ownerUID = props.getProperty("owner-uid");
        } catch (Exception e) { getLogger().warning("Failed to load data.yml"); }
    }

    private void saveData() {
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            File dataFile = new File(getDataFolder(), "data.yml");
            Properties props = new Properties();
            props.setProperty("email", email);
            props.setProperty("password", password);
            props.setProperty("store-id", storeId);
            props.setProperty("owner-uid", ownerUID);
            try (FileOutputStream out = new FileOutputStream(dataFile)) {
                props.store(out, "AbexDelivery Connection Data - DO NOT SHARE");
            }
        } catch (Exception e) { getLogger().warning("Failed to save data.yml"); }
    }

    // ═══════════════════════════════════════════════
    // JSON HELPERS
    // ═══════════════════════════════════════════════
    private String randomCode(int len) {
        String chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
        StringBuilder sb = new StringBuilder();
        Random r = new Random();
        for (int i = 0; i < len; i++) sb.append(chars.charAt(r.nextInt(chars.length())));
        return sb.toString();
    }

    private String jsonValue(String j, String k) {
        Matcher m1 = Pattern.compile("\"" + Pattern.quote(k) + "\"\\s*:\\s*\\{\\s*\"stringValue\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(j);
        if (m1.find()) return m1.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
        Matcher m2 = Pattern.compile("\"" + Pattern.quote(k) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(j);
        return m2.find() ? m2.group(1).replace("\\\"", "\"").replace("\\\\", "\\") : null;
    }

    private String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }

    private String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    @Override
    public void onDisable() {
        stopRTDBStream();
        idToken = null; refreshToken = null;
    }
}
