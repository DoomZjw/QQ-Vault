package com.qqvault.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/** Save an archived image into the public gallery (Pictures/QQVault) via MediaStore. */
final class MediaSaver {
    static String mimeOf(String name) {
        String l = name == null ? "" : name.toLowerCase();
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".gif")) return "image/gif";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".bmp")) return "image/bmp";
        return "image/jpeg";
    }

    static String saveImage(Context ctx, File src, String displayName) throws Exception {
        if (src == null || !src.isFile()) throw new RuntimeException("图片文件不存在");
        if (displayName == null || displayName.isEmpty()) displayName = src.getName();
        String mime = mimeOf(displayName);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, displayName);
            cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/QQVault");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            ContentResolver cr = ctx.getContentResolver();
            Uri uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new RuntimeException("无法写入相册");
            try (InputStream in = new FileInputStream(src); OutputStream out = cr.openOutputStream(uri)) {
                byte[] b = new byte[32768]; int n;
                while ((n = in.read(b)) > 0) out.write(b, 0, n);
            } catch (Exception e) {
                try { cr.delete(uri, null, null); } catch (Exception ignored) {}
                throw e;
            }
            cv.clear(); cv.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, cv, null, null);
            return "已保存到相册 / Pictures/QQVault/" + displayName;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "QQVault");
        if (!dir.exists()) dir.mkdirs();
        File dst = new File(dir, displayName);
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] b = new byte[32768]; int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
        }
        MediaScannerConnection.scanFile(ctx, new String[]{dst.getAbsolutePath()}, new String[]{mime}, null);
        return "已保存到 " + dst.getAbsolutePath();
    }
}
