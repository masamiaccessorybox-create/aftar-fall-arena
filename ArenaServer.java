import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * AFTAR FALL ARENA（新アリーナ）サーバー。
 * 単一ポートで HTTP（画面・画像・REST）と WebSocket（リアルタイム同期）を捌く。
 * 状態はすべてサーバー側（Match）が持ち、100msごとのtickでEN回復と状態配信を行う。
 * 依存ライブラリなし（JDK標準のみ）。
 */
public class ArenaServer {
    static final Map<String, Match> rooms = new ConcurrentHashMap<>();
    static final Map<String, Set<WsClient>> roomClients = new ConcurrentHashMap<>();
    static final Random rnd = new Random();
    static final long ROOM_TTL_MS = 30L * 60 * 1000;
    static final long WAITING_FRESH_MS = 15000;

    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        ScheduledExecutorService tick = Executors.newSingleThreadScheduledExecutor();
        tick.scheduleAtFixedRate(() -> {
            try {
                long now = System.currentTimeMillis();
                rooms.values().removeIf(r -> now - r.lastTouched > ROOM_TTL_MS);
                for (Match r : rooms.values()) {
                    r.tick();
                    r.cpuAct();
                    broadcast(r);
                }
            } catch (Exception ignored) {}
        }, 100, 100, TimeUnit.MILLISECONDS);

        try (ServerSocket server = new ServerSocket(port)) {
            System.out.println("AFTAR FALL ARENA server listening on port " + port);
            while (true) {
                Socket s = server.accept();
                new Thread(() -> handle(s)).start();
            }
        }
    }

    // ---- ルーム管理 ----

    static String newCode() {
        String chars = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
        String c;
        do { StringBuilder sb = new StringBuilder(); for (int i = 0; i < 6; i++) sb.append(chars.charAt(rnd.nextInt(chars.length()))); c = sb.toString(); }
        while (rooms.containsKey(c));
        return c;
    }

    static String newToken() { return UUID.randomUUID().toString().replace("-", ""); }

    static Match.Fighter findFighter(Match r, String token) {
        if (r == null || token == null) return null;
        if (r.p1 != null && token.equals(r.p1.token)) return r.p1;
        if (r.p2 != null && token.equals(r.p2.token)) return r.p2;
        return null;
    }

    static Map<String, Object> createRoom(String name) {
        Match r = new Match(newCode());
        r.p1 = new Match.Fighter(name, newToken());
        rooms.put(r.code, r);
        return Map.of("code", r.code, "token", r.p1.token);
    }

    /** CPU練習モード：CPUが2人目として即参加し、そのまま対戦開始する。 */
    static Map<String, Object> createCpuRoom(String name) {
        Match r = new Match(newCode());
        r.p1 = new Match.Fighter(name, newToken());
        r.p2 = new Match.Fighter("CPU", newToken());
        r.p2.cpu = true;
        r.cpuMatch = true;
        rooms.put(r.code, r);
        r.lastTouched = System.currentTimeMillis();
        r.start();
        return Map.of("code", r.code, "token", r.p1.token);
    }

    static Map<String, Object> joinRoom(String code, String name) {
        Match r = rooms.get(code);
        if (r == null) return Map.of("error", "部屋が見つかりません");
        if (r.p2 != null) return Map.of("error", "満室です");
        r.p2 = new Match.Fighter(name, newToken());
        r.lastTouched = System.currentTimeMillis();
        r.start();
        return Map.of("code", r.code, "token", r.p2.token);
    }

    static Map<String, Object> quickMatch(String name) {
        long now = System.currentTimeMillis();
        for (Match r : rooms.values()) {
            if (r.p2 == null && r.phase.equals("waiting") && now - r.lastTouched <= WAITING_FRESH_MS) {
                return joinRoom(r.code, name);
            }
        }
        return createRoom(name);
    }

    // ---- WebSocket配信 ----

    static void broadcast(Match r) {
        Set<WsClient> set = roomClients.get(r.code);
        if (set == null) return;
        for (WsClient c : set) {
            Match.Fighter f = findFighter(r, c.token);
            if (f != null) c.send(r.stateJson(f));
        }
    }

    static class WsClient {
        final Socket socket; final OutputStream out; final String token;
        volatile boolean open = true;
        WsClient(Socket s, OutputStream o, String t) { socket = s; out = o; token = t; }
        synchronized void send(String text) {
            if (!open) return;
            try { Ws.writeText(out, text); }
            catch (IOException e) { open = false; try { socket.close(); } catch (IOException ignored) {} }
        }
    }

    // ---- 接続処理 ----

    static void handle(Socket socket) {
        try {
            socket.setSoTimeout(0);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String head = readHead(in);
            if (head == null) { socket.close(); return; }
            String[] lines = head.split("\r\n");
            String[] first = lines[0].split(" ");
            String method = first[0];
            String fullPath = first.length > 1 ? first[1] : "/";
            String path = fullPath.split("\\?")[0];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int c = lines[i].indexOf(':');
                if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
            }

            if ("websocket".equalsIgnoreCase(headers.getOrDefault("upgrade", ""))) {
                handleWs(socket, in, out, fullPath, headers);
                return;
            }
            if (method.equals("OPTIONS")) { writeHttp(out, 204, "text/plain", new byte[0]); socket.close(); return; }

            if (method.equals("GET") && (path.equals("/") || path.startsWith("/index.html"))) {
                InputStream res = ArenaServer.class.getResourceAsStream("/index.html");
                if (res == null) writeHttp(out, 500, "text/plain", "index.html missing".getBytes(StandardCharsets.UTF_8));
                else writeHttp(out, 200, "text/html; charset=utf-8", res.readAllBytes());
            } else if (method.equals("GET") && path.startsWith("/img/")) {
                String name = path.substring(5);
                InputStream res = (name.contains("..") || name.contains("/")) ? null
                        : ArenaServer.class.getResourceAsStream("/img/" + name);
                if (res == null) writeHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
                else {
                    String type = name.endsWith(".png") ? "image/png" : name.endsWith(".webp") ? "image/webp" : "application/octet-stream";
                    writeHttpCached(out, type, res.readAllBytes());
                }
            } else if (method.equals("POST") && path.startsWith("/api/")) {
                int len = Integer.parseInt(headers.getOrDefault("content-length", "0"));
                String body = new String(readN(in, len), StandardCharsets.UTF_8);
                writeHttp(out, 200, "application/json; charset=utf-8", api(path, body).getBytes(StandardCharsets.UTF_8));
            } else {
                writeHttp(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            }
            socket.close();
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    static void handleWs(Socket socket, InputStream in, OutputStream out, String fullPath, Map<String, String> headers) throws Exception {
        Map<String, String> q = queryParams(fullPath);
        String code = q.get("code"), token = q.get("token");
        Match room = rooms.get(code);
        Match.Fighter me = findFighter(room, token);
        if (room == null || me == null) { writeHttp(out, 403, "text/plain", "forbidden".getBytes(StandardCharsets.UTF_8)); socket.close(); return; }
        String accept = Ws.acceptKey(headers.get("sec-websocket-key"));
        String resp = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.UTF_8)); out.flush();

        WsClient client = new WsClient(socket, out, token);
        roomClients.computeIfAbsent(code, k -> ConcurrentHashMap.newKeySet()).add(client);
        client.send(room.stateJson(me));
        ScheduledExecutorService pinger = Executors.newSingleThreadScheduledExecutor();
        pinger.scheduleAtFixedRate(() -> { try { Ws.writePing(out); } catch (Exception ignored) {} }, 25, 25, TimeUnit.SECONDS);
        try {
            while (client.open) {
                Ws.Frame f = Ws.readFrame(in);
                if (f == null || f.opcode == 8) break;
                if (f.opcode == 9) { synchronized (out) { Ws.writePong(out, f.payload); } continue; }
                if (f.opcode == 1) {
                    String msg = new String(f.payload, StandardCharsets.UTF_8);
                    String cmd = JsonLite.getString(msg, "cmd");
                    if (cmd != null) {
                        String err = room.command(me, cmd);
                        if (err != null) client.send("{\"type\":\"error\",\"message\":\"" + Match.esc(err) + "\"}");
                        broadcast(room);
                    }
                }
            }
        } catch (Exception ignored) {
        } finally {
            client.open = false;
            pinger.shutdownNow();
            Set<WsClient> set = roomClients.get(code);
            if (set != null) set.remove(client);
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    static Map<String, String> queryParams(String fullPath) {
        Map<String, String> m = new HashMap<>();
        int q = fullPath.indexOf('?');
        if (q < 0) return m;
        for (String pair : fullPath.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) m.put(pair.substring(0, eq), URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    // ---- REST API ----

    static String api(String path, String body) {
        try {
            switch (path) {
                case "/api/room/create": {
                    var r = createRoom(JsonLite.getStringOr(body, "name", "プレイヤー1"));
                    return r.containsKey("error") ? err((String) r.get("error"))
                            : "{\"ok\":true,\"code\":\"" + r.get("code") + "\",\"token\":\"" + r.get("token") + "\"}";
                }
                case "/api/room/join": {
                    var r = joinRoom(JsonLite.getStringOr(body, "code", ""), JsonLite.getStringOr(body, "name", "プレイヤー2"));
                    return r.containsKey("error") ? err((String) r.get("error"))
                            : "{\"ok\":true,\"code\":\"" + r.get("code") + "\",\"token\":\"" + r.get("token") + "\"}";
                }
                case "/api/room/cpu": {
                    var r = createCpuRoom(JsonLite.getStringOr(body, "name", "プレイヤー1"));
                    return "{\"ok\":true,\"code\":\"" + r.get("code") + "\",\"token\":\"" + r.get("token") + "\"}";
                }
                case "/api/room/quick": {
                    var r = quickMatch(JsonLite.getStringOr(body, "name", "プレイヤー"));
                    return "{\"ok\":true,\"code\":\"" + r.get("code") + "\",\"token\":\"" + r.get("token") + "\"}";
                }
                case "/api/room/leave": {
                    Match r = rooms.get(JsonLite.getStringOr(body, "code", ""));
                    Match.Fighter f = findFighter(r, JsonLite.getString(body, "token"));
                    if (r != null && f != null && (r.p2 == null || r.cpuMatch)) rooms.remove(r.code);
                    return "{\"ok\":true}";
                }
                case "/api/room/state": {
                    Match r = rooms.get(JsonLite.getStringOr(body, "code", ""));
                    Match.Fighter f = findFighter(r, JsonLite.getString(body, "token"));
                    if (f == null) return err("セッションが切れました");
                    return "{\"ok\":true,\"state\":" + r.stateJson(f) + "}";
                }
                case "/api/room/command": {
                    Match r = rooms.get(JsonLite.getStringOr(body, "code", ""));
                    Match.Fighter f = findFighter(r, JsonLite.getString(body, "token"));
                    if (f == null) return err("セッションが切れました");
                    String e = r.command(f, JsonLite.getStringOr(body, "cmd", ""));
                    if (e != null) return err(e);
                    broadcast(r);
                    return "{\"ok\":true,\"state\":" + r.stateJson(f) + "}";
                }
                default: return err("unknown endpoint");
            }
        } catch (Exception e) {
            return err("server error");
        }
    }

    static String err(String msg) { return "{\"ok\":false,\"error\":\"" + Match.esc(msg) + "\"}"; }

    // ---- HTTP入出力 ----

    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b, matched = 0;
        while ((b = in.read()) != -1) {
            buf.write(b);
            if ((matched == 0 || matched == 2) && b == '\r') matched++;
            else if ((matched == 1 || matched == 3) && b == '\n') { matched++; if (matched == 4) break; }
            else matched = (b == '\r') ? 1 : 0;
            if (buf.size() > 65536) break;
        }
        return buf.size() == 0 ? null : buf.toString(StandardCharsets.UTF_8);
    }

    static byte[] readN(InputStream in, int n) throws IOException {
        byte[] data = new byte[n];
        int off = 0;
        while (off < n) { int r = in.read(data, off, n - off); if (r == -1) break; off += r; }
        return data;
    }

    static void writeHttp(OutputStream out, int status, String type, byte[] body) throws IOException {
        String text = status == 200 ? "OK" : status == 204 ? "No Content" : status == 403 ? "Forbidden" : status == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + status + " " + text + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    static void writeHttpCached(OutputStream out, String type, byte[] body) throws IOException {
        String head = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: public, max-age=604800\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    // ---- WebSocket最小実装（RFC 6455） ----

    static class Ws {
        static String acceptKey(String key) throws Exception {
            String s = key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
            byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(d);
        }
        static class Frame { int opcode; byte[] payload; }
        static Frame readFrame(InputStream in) throws IOException {
            int b0 = in.read(); if (b0 == -1) return null;
            int b1 = in.read(); if (b1 == -1) return null;
            Frame f = new Frame();
            f.opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) len = (in.read() << 8) | in.read();
            else if (len == 127) { len = 0; for (int i = 0; i < 8; i++) len = (len << 8) | in.read(); }
            byte[] mask = masked ? readN(in, 4) : null;
            f.payload = readN(in, (int) len);
            if (masked) for (int i = 0; i < f.payload.length; i++) f.payload[i] ^= mask[i % 4];
            return f;
        }
        static synchronized void writeText(OutputStream out, String text) throws IOException {
            byte[] p = text.getBytes(StandardCharsets.UTF_8);
            writeFrame(out, 1, p);
        }
        static synchronized void writePing(OutputStream out) throws IOException { writeFrame(out, 9, new byte[0]); }
        static synchronized void writePong(OutputStream out, byte[] p) throws IOException { writeFrame(out, 10, p); }
        static void writeFrame(OutputStream out, int opcode, byte[] p) throws IOException {
            ByteArrayOutputStream h = new ByteArrayOutputStream();
            h.write(0x80 | opcode);
            if (p.length < 126) h.write(p.length);
            else if (p.length < 65536) { h.write(126); h.write((p.length >> 8) & 0xFF); h.write(p.length & 0xFF); }
            else { h.write(127); for (int i = 7; i >= 0; i--) h.write((p.length >> (8 * i)) & 0xFF); }
            out.write(h.toByteArray());
            out.write(p);
            out.flush();
        }
        static byte[] readN(InputStream in, int n) throws IOException {
            byte[] data = new byte[n];
            int off = 0;
            while (off < n) { int r = in.read(data, off, n - off); if (r == -1) break; off += r; }
            return data;
        }
    }

    // ---- 簡易JSON読み取り ----

    static class JsonLite {
        static String getString(String json, String key) {
            if (json == null) return null;
            String pat = "\"" + key + "\"";
            int i = json.indexOf(pat);
            if (i < 0) return null;
            int c = json.indexOf(':', i + pat.length());
            if (c < 0) return null;
            int q1 = json.indexOf('"', c);
            if (q1 < 0) return null;
            StringBuilder sb = new StringBuilder();
            for (int j = q1 + 1; j < json.length(); j++) {
                char ch = json.charAt(j);
                if (ch == '\\' && j + 1 < json.length()) { sb.append(json.charAt(j + 1)); j++; }
                else if (ch == '"') break;
                else sb.append(ch);
            }
            return sb.toString();
        }
        static String getStringOr(String json, String key, String def) {
            String v = getString(json, key);
            return v == null ? def : v;
        }
    }
}
