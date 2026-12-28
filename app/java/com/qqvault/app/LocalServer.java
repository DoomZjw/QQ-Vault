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

    private static void sendHeaders(OutputStream os, int code, String ctype, long contentLen, String extraHeaders) throws Exception {
        String status = code == 200 ? "OK" : code == 206 ? "Partial Content" : code == 204 ? "No Content" : code == 302 ? "Found" : code == 304 ? "Not Modified" : code == 403 ? "Forbidden" : code == 404 ? "Not Found" : code == 416 ? "Range Not Satisfiable" : code == 400 ? "Bad Request" : code == 500 ? "Internal Server Error" : "OK";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n");
        if (ctype != null) sb.append("Content-Type: ").append(ctype).append("\r\n");
        if (contentLen >= 0) sb.append("Content-Length: ").append(contentLen).append("\r\n");
        if (extraHeaders == null || !extraHeaders.contains("Cache-Control:")) sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n");
        if (extraHeaders != null) sb.append(extraHeaders);
        sb.append("\r\n");
        os.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }
    private static void send(OutputStream os, int code, String ctype, byte[] body, String extraHeaders) throws Exception {
        sendHeaders(os, code, ctype, body.length, extraHeaders);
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
            if ("/api/debug-clear".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    SyncEngine.deleteTree(new File(SyncEngine.vault(ctx), "debug"));
                    o.put("ok", true);
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/cleanup-inferred".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (SyncEngine.TASK_RUNNING.get()) {
                        o.put("ok", false); o.put("error", "已有任务正在进行，请稍候");
                    } else {
                        boolean started = SyncEngine.startCleanupTask(ctx);
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "已有任务正在进行，请稍候");
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/reverse-cache".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (SyncEngine.TASK_RUNNING.get()) {
                        o.put("ok", false); o.put("error", "已有任务正在进行，请稍候");
                    } else {
                        boolean started = SyncEngine.startReverseFillTask(ctx);
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "已有任务正在进行，请稍候");
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/dedup-qq-cache".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (SyncEngine.TASK_RUNNING.get()) {
                        o.put("ok", false); o.put("error", "已有任务正在进行，请稍候");
                    } else {
                        boolean started = SyncEngine.startDedupQqCacheTask(ctx);
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "已有任务正在进行，请稍候");
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/discover-groups".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (SyncEngine.DISCOVER_RUNNING.get()) {
                        o.put("ok", true); o.put("started", false); o.put("running", true);
                    } else if (SyncEngine.RUNNING.get()) {
                        o.put("ok", false); o.put("error", "正在同步中，请稍候");
                    } else {
                        boolean started = SyncEngine.startDiscover(ctx);
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "正在同步中，请稍候");
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/discover-status".equals(path)) {
                try { json(out, 200, SyncEngine.getDiscoverStatus().toString()); }
                catch (Exception e) { json(out, 200, "{\"running\":false,\"error\":\"status error\"}"); }
                return;
            }
            if ("/api/task-status".equals(path)) {
                try { json(out, 200, SyncEngine.getTaskStatus().toString()); }
                catch (Exception e) { json(out, 200, "{\"running\":false,\"error\":\"status error\"}"); }
                return;
            }
            if ("/api/stats".equals(path)) {
                JSONObject o = new JSONObject();
                try { o = SyncEngine.vaultStats(ctx); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/ignored-media".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    JSONObject cur = SyncEngine.ensureSettings(ctx);
                    org.json.JSONArray ig = cur.optJSONArray("ignoredMedia");
                    if (ig == null) ig = new org.json.JSONArray();
                    if ("POST".equalsIgnoreCase(method)) {
                        JSONObject data = new JSONObject(new String(body, StandardCharsets.UTF_8));
                        String act = data.optString("action", "");
                        org.json.JSONArray next = new org.json.JSONArray();
                        if ("clear".equals(act)) {
                            cur.put("ignoredMedia", next);
                        } else if ("remove".equals(act)) {
                            String md5 = data.optString("md5", "");
                            for (int i = 0; i < ig.length(); i++) {
                                String v = ig.optString(i, "");
                                if (!v.isEmpty() && !v.equals(md5)) next.put(v);
                            }
                            cur.put("ignoredMedia", next);
                        } else {
                            next = ig;
                        }
                        SyncEngine.writeText(SyncEngine.settingsFile(ctx), cur.toString());
                        o.put("ok", true); o.put("items", next);
                    } else {
                        o.put("ok", true); o.put("items", ig);
                    }
                } catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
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
            if ("/api/app-info".equals(path)) {
                try { json(out, 200, AppUpdater.appInfo(ctx).toString()); }
                catch (Exception e) { json(out, 200, "{\"ok\":false}"); }
                return;
            }
            if ("/api/check-update".equals(path)) {
                JSONObject o = new JSONObject();
                try { o = AppUpdater.checkLatest(ctx); }
                catch (Exception e) { o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage()); }
                json(out, 200, o.toString()); return;
            }
            if ("/api/download-update".equals(path)) {
                JSONObject o = new JSONObject();
                try {
                    if (AppUpdater.DL_RUNNING.get()) {
                        o.put("ok", true); o.put("started", false); o.put("running", true);
                    } else {
                        JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
                        boolean started = AppUpdater.startDownload(ctx, req.optString("url", ""));
                        o.put("ok", started); o.put("started", started);
                        if (!started) o.put("error", "下载地址不受支持或正在下载中");
                    }
                } catch (Exception e) {
                    o.put("ok", false); o.put("error", e.getMessage() == null ? e.toString() : e.getMessage());
                }
                json(out, 200, o.toString()); return;
            }
            if ("/api/update-status".equals(path)) {
                try { json(out, 200, AppUpdater.getDownloadStatus().toString()); }
                catch (Exception e) { json(out, 200, "{\"running\":false,\"error\":\"status error\"}"); }
                return;
            }

            if (path.startsWith("/vault/")) {
                String rel = path.substring("/vault/".length());
                File vault = SyncEngine.vault(ctx);
                File f = new File(vault, rel);
                String root = vault.getCanonicalPath();
                String fp = f.getCanonicalPath();
                if (!fp.startsWith(root + File.separator)) { send(out, 403, "text/plain", "forbidden".getBytes(), null); return; }
                // Transparent shared media pool fallback: /vault/profiles/<uin>/media/<name> -> /vault/media/<name>
                if (!f.isFile() && rel.startsWith("profiles/")) {
                    int mi = rel.indexOf("/media/");
                    if (mi > "profiles/".length()) {
                        String mname = rel.substring(mi + "/media/".length());
                        if (!mname.isEmpty() && !mname.contains("/") && !mname.contains("..")) {
                            File shared = new File(SyncEngine.sharedMediaDir(ctx), mname);
                            if (shared.isFile() && shared.getCanonicalPath().startsWith(root + File.separator)) {
                                f = shared;
                            }
                        }
                    }
                }
                if (!f.isFile()) { send(out, 404, "text/plain", "not found".getBytes(), null); return; }
                boolean cacheable = rel.contains("/media/") || rel.startsWith("media/") || rel.contains("/avatars/");
                sendFile(out, f, headers, method, cacheable); return;
            }

            // static web
            String rel = path.startsWith("/") ? path.substring(1) : path;
            if (rel.isEmpty()) rel = "index.html";
            // dev override: filesDir/web
            File webDir = new File(ctx.getFilesDir(), "web");
            File override = new File(webDir, rel);
            if (override.isFile() && override.getCanonicalPath().startsWith(webDir.getCanonicalPath())) {
                sendFile(out, override, headers, method, false); return;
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

    private static void sendFile(OutputStream out, File f, Map<String, String> headers, String method, boolean cacheable) throws Exception {
        long len = f.length();
        String ctype = mime(f.getName());
        String etag = "\"" + len + "-" + f.lastModified() + "\"";
        String cacheHdr = cacheable ? "Cache-Control: private, max-age=0, must-revalidate\r\nETag: " + etag + "\r\n" : "Cache-Control: no-store\r\n";
        if (cacheable) {
            String inm = headers.get("if-none-match");
            if (etag.equals(inm)) {
                sendHeaders(out, 304, null, 0, cacheHdr);
                out.flush();
                return;
            }
        }
        String range = headers.get("range");
        long start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=") && len > 0) {
            String spec = range.substring(6).trim();
            int comma = spec.indexOf(',');
            if (comma >= 0) spec = spec.substring(0, comma).trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                try {
                    String s1 = spec.substring(0, dash).trim();
                    String s2 = spec.substring(dash + 1).trim();
                    if (s1.isEmpty() && !s2.isEmpty()) {
                        long suf = Long.parseLong(s2);
                        start = Math.max(0, len - suf);
                        end = len - 1;
                    } else {
                        start = Long.parseLong(s1);
                        end = s2.isEmpty() ? len - 1 : Math.min(len - 1, Long.parseLong(s2));
                    }
                    if (start < 0 || start >= len || end < start) {
                        sendHeaders(out, 416, "text/plain", 0, "Content-Range: bytes */" + len + "\r\n");
                        out.flush();
                        return;
                    }
                    partial = true;
                } catch (Exception ignored) { start = 0; end = len - 1; partial = false; }
            }
        }
        long sendLen = len == 0 ? 0 : (end - start + 1);
        StringBuilder extra = new StringBuilder(cacheHdr);
        extra.append("Accept-Ranges: bytes\r\n");
        if (partial) extra.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(len).append("\r\n");
        sendHeaders(out, partial ? 206 : 200, ctype, sendLen, extra.toString());
        if ("HEAD".equalsIgnoreCase(method) || sendLen == 0) { out.flush(); return; }
        try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "r")) {
            if (start > 0) raf.seek(start);
            byte[] buf = new byte[32768];
            long rem = sendLen;
            while (rem > 0) {
                int toRead = (int) Math.min(buf.length, rem);
                int n = raf.read(buf, 0, toRead);
                if (n <= 0) break;
                out.write(buf, 0, n);
                rem -= n;
            }
        }
        out.flush();
    }
}
