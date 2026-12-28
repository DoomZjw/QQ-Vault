package com.qqvault.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** On-demand GitHub Releases update checker & in-app APK downloader for QQVault. */
final class AppUpdater {
    static final String REPO = "DoomZjw/QQ-Vault";
    static final String REPO_URL = "https://github.com/DoomZjw/QQ-Vault";
    static final String AUTHOR = "DoomZjw";
    static final String AUTHOR_URL = "https://github.com/DoomZjw";
    static final String API_LATEST = "https://api.github.com/repos/DoomZjw/QQ-Vault/releases/latest";

    static final AtomicBoolean DL_RUNNING = new AtomicBoolean(false);
    static volatile long dlDone = 0;
    static volatile long dlTotal = 0;
    static volatile boolean dlReady = false;
    static volatile String dlError = null;
    static volatile String dlPhase = "";

    static File updateApkFile(Context ctx) {
        return new File(ctx.getCacheDir(), "qqvault-update.apk");
    }

    static String currentVersion(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null && pi.versionName != null && !pi.versionName.isEmpty()) return pi.versionName;
        } catch (Exception ignored) {}
        return "1.3.1";
    }

    static int currentVersionCode(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (pi != null) return pi.versionCode;
        } catch (Exception ignored) {}
        return 9;
    }

    static JSONObject appInfo(Context ctx) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", true);
        o.put("version", currentVersion(ctx));
        o.put("versionCode", currentVersionCode(ctx));
        o.put("author", AUTHOR);
        o.put("authorUrl", AUTHOR_URL);
        o.put("repo", REPO);
        o.put("repoUrl", REPO_URL);
        return o;
    }

    static int compareVersions(String a, String b) {
        String sa = a == null ? "" : a.trim().replaceFirst("^[vV]", "");
        String sb = b == null ? "" : b.trim().replaceFirst("^[vV]", "");
        int dashA = sa.indexOf('-'); if (dashA >= 0) sa = sa.substring(0, dashA);
        int dashB = sb.indexOf('-'); if (dashB >= 0) sb = sb.substring(0, dashB);
        String[] pa = sa.split("\\.");
        String[] pb = sb.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int va = 0, vb = 0;
            try { if (i < pa.length && !pa[i].isEmpty()) va = Integer.parseInt(pa[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            try { if (i < pb.length && !pb[i].isEmpty()) vb = Integer.parseInt(pb[i].replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    static JSONObject checkLatest(Context ctx) throws Exception {
        String cur = currentVersion(ctx);
        HttpURLConnection conn = (HttpURLConnection) new URL(API_LATEST).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(10000);
        conn.setReadTimeout(12000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "QQVault-Android/" + cur);
        int code = conn.getResponseCode();
        InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        if (in != null) {
            try (InputStream s = in) {
                byte[] buf = new byte[8192]; int n;
                while ((n = s.read(buf)) > 0) bo.write(buf, 0, n);
            }
        }
        conn.disconnect();
        if (code == 404) throw new RuntimeException("仓库暂未公开或尚无公开版本");
        if (code < 200 || code >= 300) throw new RuntimeException("检查更新失败 (HTTP " + code + ")");

        JSONObject rel = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
        String tag = rel.optString("tag_name", "").trim();
        String latest = tag.replaceFirst("^[vV]", "");
        String htmlUrl = rel.optString("html_url", REPO_URL + "/releases");
        String notes = rel.optString("body", "").trim();
        String assetName = "", downloadUrl = "";
        long assetSize = 0;
        JSONArray assets = rel.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String nm = a.optString("name", "");
                if (nm.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                    assetName = nm;
                    assetSize = a.optLong("size", 0);
                    downloadUrl = a.optString("browser_download_url", "");
                    break;
                }
            }
        }
        JSONObject out = new JSONObject();
        out.put("ok", true);
        out.put("currentVersion", cur);
        out.put("latestVersion", latest.isEmpty() ? cur : latest);
        out.put("tag", tag);
        out.put("hasUpdate", !latest.isEmpty() && compareVersions(latest, cur) > 0);
        out.put("notes", notes);
        out.put("htmlUrl", htmlUrl);
        out.put("assetName", assetName);
        out.put("assetSize", assetSize);
        out.put("downloadUrl", downloadUrl);
        return out;
    }

    private static boolean isAllowedDownloadUrl(String url) {
        if (url == null) return false;
        return url.startsWith("https://github.com/DoomZjw/QQ-Vault/")
                || url.startsWith("https://objects.githubusercontent.com/")
                || url.startsWith("https://release-assets.githubusercontent.com/")
                || url.startsWith("https://github-releases.githubusercontent.com/");
    }

    static JSONObject getDownloadStatus() throws Exception {
        JSONObject o = new JSONObject();
        o.put("running", DL_RUNNING.get());
        o.put("done", dlDone);
        o.put("total", dlTotal);
        o.put("ready", dlReady);
        o.put("phase", dlPhase == null ? "" : dlPhase);
        o.put("error", dlError == null ? JSONObject.NULL : dlError);
        return o;
    }

    static boolean startDownload(Context ctx, final String url) {
        if (!isAllowedDownloadUrl(url)) return false;
        if (!DL_RUNNING.compareAndSet(false, true)) return false;
        final Context app = ctx.getApplicationContext();
        dlDone = 0; dlTotal = 0; dlReady = false; dlError = null; dlPhase = "正在连接下载服务器…";
        Thread t = new Thread(() -> {
            File dst = updateApkFile(app);
            File tmp = new File(dst.getPath() + ".tmp");
            try {
                String curUrl = url;
                HttpURLConnection conn = null;
                for (int hop = 0; hop < 6; hop++) {
                    if (!isAllowedDownloadUrl(curUrl)) throw new RuntimeException("不受信任的下载地址");
                    conn = (HttpURLConnection) new URL(curUrl).openConnection();
                    conn.setInstanceFollowRedirects(false);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(25000);
                    conn.setRequestProperty("User-Agent", "QQVault-Android/" + currentVersion(app));
                    int code = conn.getResponseCode();
                    if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                        String loc = conn.getHeaderField("Location");
                        conn.disconnect();
                        if (loc == null || loc.isEmpty()) throw new RuntimeException("重定向地址为空");
                        curUrl = loc;
                        continue;
                    }
                    if (code < 200 || code >= 300) {
                        conn.disconnect();
                        throw new RuntimeException("下载失败 (HTTP " + code + ")");
                    }
                    break;
                }
                if (conn == null) throw new RuntimeException("无法建立连接");
                long total = conn.getContentLengthLong();
                if (total > 0) dlTotal = total;
                dlPhase = "正在下载安装包…";
                try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        dlDone += n;
                    }
                } finally {
                    conn.disconnect();
                }
                if (tmp.length() < 16 * 1024) throw new RuntimeException("安装包不完整");
                dst.delete();
                if (!tmp.renameTo(dst)) throw new RuntimeException("无法保存安装包");
                dlTotal = dst.length();
                dlDone = dst.length();
                dlReady = true;
                dlPhase = "下载完成";
            } catch (Throwable e) {
                tmp.delete();
                dlError = e.getMessage() == null ? e.toString() : e.getMessage();
                dlPhase = "";
            } finally {
                DL_RUNNING.set(false);
            }
        }, "qqv-dl");
        t.setDaemon(true);
        t.start();
        return true;
    }
}
