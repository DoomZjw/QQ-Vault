package com.qqvault.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import java.io.File;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** Export a privacy-conscious diagnostic zip: environment, storage/memory, vault summary, and sync/task/client logs (no chat messages or DB keys). */
final class DebugReport {
    private static final Pattern UID_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");

    static void write(Context ctx, OutputStream os) throws Exception {
        write(ctx, os, null);
    }

    static void write(Context ctx, OutputStream os, SyncEngine.ProgressCb cb) throws Exception {
        if (cb != null) cb.onProgress("正在收集环境与归档统计…", 0, 8, 0);
        ZipOutputStream z = new ZipOutputStream(os);
        StringBuilder info = new StringBuilder();
        info.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        info.append("package=").append(ctx.getPackageName()).append("\n");
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            info.append("appVersion=").append(pi.versionName).append(" (").append(pi.versionCode).append(")\n");
        } catch (Exception e) { info.append("appVersion=unknown\n"); }
        info.append("android=").append(Build.VERSION.RELEASE).append(" sdk=").append(Build.VERSION.SDK_INT)
            .append(" device=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL)
            .append(" abi=").append(Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "unknown").append("\n");
        try {
            PackageInfo qq = ctx.getPackageManager().getPackageInfo("com.tencent.mobileqq", 0);
            info.append("qqVersion=").append(qq.versionName).append(" (").append(qq.versionCode).append(")\n");
        } catch (Exception e) { info.append("qqVersion=unknown\n"); }

        // Storage & JVM heap memory
        File filesDir = ctx.getFilesDir();
        long usable = filesDir.getUsableSpace();
        long total = filesDir.getTotalSpace();
        info.append("storage.usable=").append(usable).append(" (").append(fmtSize(usable)).append(")\n");
        info.append("storage.total=").append(total).append(" (").append(fmtSize(total)).append(")\n");
        Runtime rt = Runtime.getRuntime();
        long heapUsed = rt.totalMemory() - rt.freeMemory();
        info.append("heap.used=").append(heapUsed).append(" (").append(fmtSize(heapUsed))
            .append(") heap.total=").append(fmtSize(rt.totalMemory()))
            .append(" heap.max=").append(fmtSize(rt.maxMemory())).append("\n");

        // Live engine & temp directory state
        info.append("engine.syncing=").append(SyncEngine.RUNNING.get())
            .append(" discover=").append(SyncEngine.DISCOVER_RUNNING.get())
            .append(" task=").append(SyncEngine.TASK_RUNNING.get())
            .append(" phase=").append(SyncEngine.phase)
            .append(" lastError=").append(SyncEngine.lastError).append("\n");
        File plainCache = new File(filesDir, "sync_plain_cache");
        File importTmp = new File(filesDir, "import_tmp");
        info.append("tmp.plainCache=").append(plainCache.exists() ? fmtSize(SyncEngine.dirBytes(plainCache)) : "none")
            .append(" tmp.importTmp=").append(importTmp.exists() ? fmtSize(SyncEngine.dirBytes(importTmp)) : "none").append("\n");

        info.append("paths.QQ_DB=").append(SyncEngine.QQ_DB).append("\n");
        info.append("paths.QQ_UID=").append(SyncEngine.QQ_UID).append("\n");
        info.append("paths.QQ_MEDIA=").append(SyncEngine.QQ_MEDIA).append("\n");

        File vault = SyncEngine.vault(ctx);
        File settings = SyncEngine.settingsFile(ctx);
        info.append("settings=").append(settings.isFile() ? redact(new String(SqlCipherDecrypt.readAll(settings), StandardCharsets.UTF_8)) : "").append("\n");

        File sharedMedia = SyncEngine.sharedMediaDir(ctx);
        if (sharedMedia.isDirectory()) {
            File[] sm = sharedMedia.listFiles();
            int smCnt = 0; long smBytes = 0;
            int rawCnt = 0, imgCnt = 0, thumbCnt = 0, vidCnt = 0;
            if (sm != null) for (File m : sm) {
                if (!m.isFile()) continue;
                String mn = m.getName();
                if (mn.endsWith(".q") || mn.endsWith(".tmp")) continue;
                smCnt++; smBytes += m.length();
                if (mn.endsWith(".mp4") || mn.endsWith(".mov") || mn.endsWith(".webm")) vidCnt++;
                else {
                    String q = ArchiveZip.sidecarValue(m);
                    if ("raw".equals(q)) rawCnt++;
                    else if ("thumb".equals(q)) thumbCnt++;
                    else imgCnt++;
                }
            }
            info.append("sharedMedia files=").append(smCnt)
                .append(" bytes=").append(smBytes).append(" (").append(fmtSize(smBytes)).append(")")
                .append(" [raw=").append(rawCnt).append(" img=").append(imgCnt).append(" thumb=").append(thumbCnt).append(" vid=").append(vidCnt).append("]\n");
        }

        File[] profiles = new File(vault, "profiles").listFiles();
        if (profiles != null) for (File p : profiles) {
            if (!p.isDirectory()) continue;
            File[] groups = new File(p, "groups").listFiles();
            File[] media = new File(p, "media").listFiles();
            int mediaCount = 0; long mediaBytes = 0;
            int rawCnt = 0, imgCnt = 0, thumbCnt = 0, vidCnt = 0;
            if (media != null) for (File m : media) {
                if (!m.isFile()) continue;
                String mn = m.getName();
                if (mn.endsWith(".q") || mn.endsWith(".tmp")) continue;
                mediaCount++; mediaBytes += m.length();
                if (mn.endsWith(".mp4") || mn.endsWith(".mov") || mn.endsWith(".webm")) vidCnt++;
                else {
                    String q = ArchiveZip.sidecarValue(m);
                    if ("raw".equals(q)) rawCnt++;
                    else if ("thumb".equals(q)) thumbCnt++;
                    else imgCnt++;
                }
            }
            long avBytes = SyncEngine.dirBytes(new File(p, "avatars"));
            long jsonBytes = SyncEngine.dirBytes(new File(p, "groups"));
            info.append("profile=").append(p.getName())
                .append(" groups=").append(groups == null ? 0 : groups.length)
                .append(" mediaFiles=").append(mediaCount)
                .append(" mediaBytes=").append(mediaBytes).append(" (").append(fmtSize(mediaBytes)).append(")")
                .append(" [raw=").append(rawCnt).append(" img=").append(imgCnt).append(" thumb=").append(thumbCnt).append(" vid=").append(vidCnt).append("]")
                .append(" avatarBytes=").append(fmtSize(avBytes))
                .append(" jsonBytes=").append(fmtSize(jsonBytes)).append("\n");
            JSONObject idx = SyncEngine.readJson(new File(p, "index.json"));
            JSONArray ga = idx == null ? null : idx.optJSONArray("groups");
            if (ga != null) for (int i = 0; i < ga.length(); i++) {
                JSONObject g = ga.optJSONObject(i); if (g == null) continue;
                String gid = g.optString("id", "");
                File gf = new File(p, "groups/" + gid + ".json");
                info.append("  chat id=").append(gid)
                    .append(" type=").append(g.optString("chatType", "group"))
                    .append(" msgs=").append(g.optInt("messageCount", 0))
                    .append(" imgs=").append(g.optInt("images", 0))
                    .append(" members=").append(g.optInt("memberCount", 0))
                    .append(" json=").append(fmtSize(gf.isFile() ? gf.length() : 0)).append("\n");
            }
        }

        long bytes = 0;
        bytes += put(z, "debug-info.txt", redact(info.toString()));
        if (cb != null) cb.onProgress("正在打包配置与日志…", 1, 8, bytes);
        bytes += addRedactedText(z, "settings.json", settings);
        if (cb != null) cb.onProgress("正在打包配置与日志…", 2, 8, bytes);
        bytes += addRedactedText(z, "profiles.json", SyncEngine.profilesFile(ctx));
        if (cb != null) cb.onProgress("正在打包同步日志…", 3, 8, bytes);
        bytes += addRedactedText(z, "last-sync.log", new File(vault, "last-sync.log"));
        if (cb != null) cb.onProgress("正在打包同步历史…", 4, 8, bytes);
        bytes += addRedactedText(z, "sync-history.log", new File(vault, "debug/sync-history.log"));
        if (cb != null) cb.onProgress("正在打包任务历史…", 5, 8, bytes);
        bytes += addRedactedText(z, "task-history.log", new File(vault, "debug/task-history.log"));
        if (cb != null) cb.onProgress("正在打包前端与崩溃日志…", 6, 8, bytes);
        bytes += addRedactedText(z, "client-errors.log", new File(vault, "debug/client-errors.log"));
        bytes += addRedactedText(z, "crash.log", new File(vault, "debug/crash.log"));
        if (cb != null) cb.onProgress("正在打包内存日志快照…", 7, 8, bytes);
        List<String> memSnap;
        synchronized (SyncEngine.LOG) { memSnap = new java.util.ArrayList<>(SyncEngine.LOG); }
        if (!memSnap.isEmpty()) {
            StringBuilder msb = new StringBuilder();
            for (String line : memSnap) msb.append(line).append('\n');
            bytes += put(z, "sync-memory.log", redact(msb.toString()));
        }
        z.finish();
        z.flush();
        if (cb != null) cb.onProgress("调试日志打包完成", 8, 8, bytes);
    }

    static String redact(String s) {
        if (s == null || s.isEmpty()) return "";
        return UID_RE.matcher(s).replaceAll("u_***");
    }

    private static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.2f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    private static long put(ZipOutputStream z, String name, String text) throws Exception {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        z.putNextEntry(new ZipEntry(name));
        z.write(b);
        z.closeEntry();
        return b.length;
    }

    private static long addRedactedText(ZipOutputStream z, String name, File src) throws Exception {
        if (src == null || !src.isFile()) return 0;
        String text = new String(SqlCipherDecrypt.readAll(src), StandardCharsets.UTF_8);
        return put(z, name, redact(text));
    }
}
