package com.qqvault.app;

import android.content.Context;
import android.content.res.AssetManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Localhost-only HTTP server: web UI assets + vault files + small API. */
final class LocalServer {
    private final Context ctx;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final String token;
    private volatile boolean running = true;

    LocalServer(Context ctx) throws Exception {
        this.ctx = ctx.getApplicationContext();
        this.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        byte[] t = new byte[16]; new SecureRandom().nextBytes(t);
        StringBuilder sb = new StringBuilder(); for (byte b : t) sb.append(String.format("%02x", b & 0xff));
        this.token = sb.toString();
        Thread th = new Thread(this::acceptLoop, "qqv-http"); th.setDaemon(true); th.start();
    }
    String url() { return "http://127.0.0.1:" + server.getLocalPort() + "/?t=" + token; }
    void stop() { running = false; try { server.close(); } catch (Exception e) {} pool.shutdownNow(); }

    private void acceptLoop() {
        while (running) {
            try {
                Socket s = server.accept();
                s.setSoTimeout(15000);
                pool.execute(() -> handle(s));
            } catch (Exception e) { if (!running) break; }
        }
    }

    private static String mime(String name) {
        String l = name.toLowerCase();
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".js")) return "application/javascript; charset=utf-8";
        if (l.endsWith(".json")) return "application/json; charset=utf-8";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".gif")) return "image/gif";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".mp4")) return "video/mp4";
        if (l.endsWith(".ico")) return "image/x-icon";
        return "application/octet-stream";
    }

    private static void send(OutputStream os, int code, String ctype, byte[] body, String extraHeaders) throws Exception {
        ByteArrayOutputStream h = new ByteArrayOutputStream();
        String status = code == 200 ? "OK" : code == 204 ? "No Content" : code == 302 ? "Found" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 400 ? "Bad Request" : code == 500 ? "Internal Server Error" : "OK";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n");
        sb.append("Content-Type: ").append(ctype).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\nConnection: close\r\n");
        if (extraHeaders != null) sb.append(extraHeaders);
        sb.append("\r\n");
        os.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (body.length > 0) os.write(body);
        os.flush();
    }
    private static void json(OutputStream os, int code, String s) throws Exception { send(os, code, "application/json; charset=utf-8", s.getBytes(StandardCharsets.UTF_8), null); }

    private void handle(Socket sock) {
        try (Socket s = sock; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int c; byte[] tail = new byte[4]; int tn = 0; boolean done = false;
            while ((c = in.read()) >= 0) {
                head.write(c);
                tail[tn % 4] = (byte) c; tn++;
                if (tn >= 4) {
                    int i = (tn - 4) % 4;
                    if (tail[i] == '\r' && tail[(i + 1) % 4] == '\n' && tail[(i + 2) % 4] == '\r' && tail[(i + 3) % 4] == '\n') { done = true; break; }
                }
                if (head.size() > 65536) return;
            }
            if (!done) return;
            String hs = head.toString("ISO-8859-1");
            if (!hs.contains("\r\n\r\n")) return;
            String[] lines = hs.split("\r\n");
            if (lines.length == 0) return;
            String[] rl = lines[0].split(" ");
            if (rl.length < 3) return;
            String method = rl[0], target = rl[1];
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int k = lines[i].indexOf(':'); if (k > 0) headers.put(lines[i].substring(0, k).trim().toLowerCase(), lines[i].substring(k + 1).trim());
            }
            int clen = 0; try { clen = Integer.parseInt(headers.getOrDefault("content-length", "0")); } catch (Exception e) {}
            if (clen > 32 * 1024 * 1024) { send(out, 400, "text/plain", "too large".getBytes(), null); return; }
            byte[] body = new byte[clen];
            int rd = 0; while (rd < clen) { int n = in.read(body, rd, clen - rd); if (n <= 0) break; rd += n; }

            String path = target, query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            try { path = URLDecoder.decode(path, "UTF-8"); } catch (Exception ignored) {}

            // auth: initial page sets cookie
            if ("/".equals(path) && query.contains("t=" + token)) {
                send(out, 302, "text/plain", new byte[0], "Set-Cookie: vt=" + token + "; HttpOnly; Path=/; SameSite=Strict\r\nLocation: /\r\n");
                return;
            }
            String cookie = headers.getOrDefault("cookie", "");
            if (!cookie.contains("vt=" + token)) { send(out, 403, "text/plain", "forbidden".getBytes(), null); return; }

            if ("/api/status".equals(path)) {
                JSONObject o = new JSONObject();
                o.put("mode", "app"); o.put("syncing", SyncEngine.RUNNING.get());
                o.put("phase", SyncEngine.phase == null ? "" : SyncEngine.phase);
                o.put("error", SyncEngine.lastError == null ? JSONObject.NULL : SyncEngine.lastError);
                o.put("log", new org.json.JSONArray(SyncEngine.LOG));
                JSONObject st = SyncEngine.readJson(SyncEngine.settingsFile(ctx));
                o.put("lastSyncAt", st == null ? 0 : st.optLong("lastSyncAt", 0));
                json(out, 200, o.toString()); return;
            }
            if ("/api/settings".equals(path)) {
                if ("POST".equalsIgnoreCase(method)) {
                    JSONObject data = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    JSONObject cur = SyncEngine.readJson(SyncEngine.settingsFile(ctx));
                    if (cur == null) cur = new JSONObject();
                    java.util.Iterator<String> it = data.keys();
                    while (it.hasNext()) { String k = it.next(); cur.put(k, data.get(k)); }
                    SyncEngine.writeText(SyncEngine.settingsFile(ctx), cur.toString());
                    try { SyncScheduler.apply(ctx, cur); } catch (Exception ignored) {}
                    json(out, 200, "{\"ok\":true}"); return;
                }
                JSONObject cur = SyncEngine.readJson(SyncEngine.settingsFile(ctx));
                json(out, 200, cur == null ? "{}" : cur.toString()); return;
            }
            if ("/api/sync".equals(path)) {
                if (SyncEngine.RUNNING.get()) { json(out, 200, "{\"started\":false,\"error\":\"正在同步中\"}"); return; }
                Thread t = new Thread(() -> SyncEngine.run(ctx), "qqv-sync"); t.setDaemon(true); t.start();
                json(out, 200, "{\"started\":true}"); return;
            }
            if ("/api/client-log".equals(path)) {
                try {
                    JSONObject st = SyncEngine.readJson(SyncEngine.settingsFile(ctx));
                    if (st != null && st.optBoolean("debugLog", false)) {
                        String msg = new String(body, StandardCharsets.UTF_8);
                        if (msg.length() > 4000) msg = msg.substring(0, 4000);
                        String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
                        SyncEngine.appendDebugLog(ctx, "debug/client-errors.log", ts + " " + msg + "\n");
                    }
                } catch (Exception ignored) {}
                json(out, 200, "{\"ok\":true}"); return;
            }
            if ("/api/cleanup-inferred".equals(path)) {
                JSONObject o = new JSONObject();
                try { int n = SyncEngine.removeAllInferred(ctx); o.put("ok", true); o.put("removed", n); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/reverse-cache".equals(path)) {
                JSONObject o = new JSONObject();
                try { int n = SyncEngine.reverseFillNow(ctx); o.put("ok", true); o.put("added", n); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/discover-groups".equals(path)) {
                JSONObject o = new JSONObject();
                try { o = SyncEngine.discoverGroups(ctx); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/select-groups".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    JSONObject data = new JSONObject(new String(body, StandardCharsets.UTF_8));
                    String uin = data.optString("uin", "");
                    org.json.JSONArray gids = data.optJSONArray("gids");
                    if (uin.isEmpty() || gids == null) { o.put("ok", false); o.put("error", "参数错误"); }
                    else {
                        JSONObject cur = SyncEngine.ensureSettings(ctx);
                        JSONObject sg = cur.optJSONObject("selectedGroups");
                        if (sg == null) { sg = new JSONObject(); cur.put("selectedGroups", sg); }
                        sg.put(uin, gids);
                        SyncEngine.writeText(SyncEngine.settingsFile(ctx), cur.toString());
                        o.put("ok", true);
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }

            if (path.startsWith("/vault/")) {
                String rel = path.substring("/vault/".length());
                File vault = SyncEngine.vault(ctx);
                File f = new File(vault, rel);
                String root = vault.getCanonicalPath();
                String fp = f.getCanonicalPath();
                if (!fp.startsWith(root + File.separator)) { send(out, 403, "text/plain", "forbidden".getBytes(), null); return; }
                if (!f.isFile()) { send(out, 404, "text/plain", "not found".getBytes(), null); return; }
                sendFile(out, f); return;
            }

            // static web
            String rel = path.startsWith("/") ? path.substring(1) : path;
            if (rel.isEmpty()) rel = "index.html";
            // dev override: filesDir/web
            File webDir = new File(ctx.getFilesDir(), "web");
            File override = new File(webDir, rel);
            if (override.isFile() && override.getCanonicalPath().startsWith(webDir.getCanonicalPath())) {
                sendFile(out, override); return;
            }
            try {
                AssetManager am = ctx.getAssets();
                InputStream as = am.open("web/" + rel);
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[16384]; int n;
                while ((n = as.read(buf)) > 0) bo.write(buf, 0, n);
                as.close();
                send(out, 200, mime(rel), bo.toByteArray(), null);
            } catch (Exception e) {
                send(out, 404, "text/plain", "not found".getBytes(), null);
            }
        } catch (Exception e) {
            try { /* ignore */ } catch (Exception ignored) {}
        }
    }

    private static void sendFile(OutputStream out, File f) throws Exception {
        long len = f.length();
        if (len > 200L * 1024 * 1024) { send(out, 400, "text/plain", "too large".getBytes(), null); return; }
        byte[] data = new byte[(int) len];
        try (FileInputStream fi = new FileInputStream(f)) {
            int off = 0, n; while (off < data.length && (n = fi.read(data, off, data.length - off)) > 0) off += n;
        }
        send(out, 200, mime(f.getName()), data, null);
    }
}
