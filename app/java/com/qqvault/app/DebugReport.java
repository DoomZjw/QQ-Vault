package com.qqvault.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Export a privacy-conscious diagnostic zip: environment, settings and sync/client logs (no chat messages or DB keys). */
final class DebugReport {
    static void write(Context ctx, OutputStream os) throws Exception {
        ZipOutputStream z = new ZipOutputStream(os);
        StringBuilder info = new StringBuilder();
        info.append("time=").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append("\n");
        info.append("package=").append(ctx.getPackageName()).append("\n");
        try {
            PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            info.append("appVersion=").append(pi.versionName).append(" (").append(pi.versionCode).append(")\n");
        } catch (Exception e) { info.append("appVersion=unknown\n"); }
        info.append("android=").append(Build.VERSION.RELEASE).append(" sdk=").append(Build.VERSION.SDK_INT)
            .append(" device=").append(Build.MANUFACTURER).append(" ").append(Build.MODEL).append("\n");
        try {
            PackageInfo qq = ctx.getPackageManager().getPackageInfo("com.tencent.mobileqq", 0);
            info.append("qqVersion=").append(qq.versionName).append(" (").append(qq.versionCode).append(")\n");
        } catch (Exception e) { info.append("qqVersion=unknown\n"); }
        info.append("paths.QQ_DB=").append(SyncEngine.QQ_DB).append("\n");
        info.append("paths.QQ_UID=").append(SyncEngine.QQ_UID).append("\n");
        info.append("paths.QQ_MEDIA=").append(SyncEngine.QQ_MEDIA).append("\n");

        File vault = SyncEngine.vault(ctx);
        File settings = SyncEngine.settingsFile(ctx);
        info.append("settings=").append(settings.isFile() ? new String(SqlCipherDecrypt.readAll(settings), StandardCharsets.UTF_8) : "").append("\n");
        File[] profiles = new File(vault, "profiles").listFiles();
        if (profiles != null) for (File p : profiles) {
            if (!p.isDirectory()) continue;
            File[] groups = new File(p, "groups").listFiles();
            File[] media = new File(p, "media").listFiles();
            int mediaCount = 0; long mediaBytes = 0;
            if (media != null) for (File m : media) {
                if (!m.isFile() || m.getName().endsWith(".q")) continue;
                mediaCount++; mediaBytes += m.length();
            }
            info.append("profile=").append(p.getName()).append(" groups=").append(groups == null ? 0 : groups.length)
                .append(" mediaFiles=").append(mediaCount).append(" mediaBytes=").append(mediaBytes).append("\n");
        }
        put(z, "debug-info.txt", info.toString());
        addFile(z, "settings.json", settings);
        addFile(z, "profiles.json", SyncEngine.profilesFile(ctx));
        addFile(z, "last-sync.log", new File(vault, "last-sync.log"));
        addFile(z, "sync-history.log", new File(vault, "debug/sync-history.log"));
        addFile(z, "client-errors.log", new File(vault, "debug/client-errors.log"));
        addFile(z, "crash.log", new File(vault, "debug/crash.log"));
        z.finish();
        z.flush();
    }

    private static void put(ZipOutputStream z, String name, String text) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    private static void addFile(ZipOutputStream z, String name, File src) throws Exception {
        if (src == null || !src.isFile()) return;
        z.putNextEntry(new ZipEntry(name));
        try (FileInputStream in = new FileInputStream(src)) {
            byte[] buf = new byte[32768]; int n;
            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
        }
        z.closeEntry();
    }
}
