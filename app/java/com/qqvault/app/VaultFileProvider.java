package com.qqvault.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.util.List;

/** Read-only ContentProvider for handing archived videos to external players (HEVC/H.265) and installing update APKs. */
public final class VaultFileProvider extends ContentProvider {
    static final String AUTHORITY = "com.qqvault.app.fileprovider";

    private File resolveFile(Uri uri) {
        if (uri == null || getContext() == null) return null;
        List<String> segs = uri.getPathSegments();
        if (segs == null || segs.isEmpty()) return null;
        if (segs.size() == 1 && "update.apk".equals(segs.get(0))) {
            return AppUpdater.updateApkFile(getContext());
        }
        // /media/<uin>/<filename> (checks shared vault/media first, then legacy profiles/<uin>/media)
        if (segs.size() == 3 && "media".equals(segs.get(0))) {
            String uin = segs.get(1);
            String name = segs.get(2);
            if (!uin.matches("[A-Za-z0-9_-]{1,64}") || name.contains("/") || name.contains("..") || name.indexOf('\0') >= 0) return null;
            File sharedBase = SyncEngine.sharedMediaDir(getContext());
            File sharedTarget = new File(sharedBase, name);
            try {
                if (sharedTarget.isFile() && sharedTarget.getCanonicalPath().startsWith(sharedBase.getCanonicalPath() + File.separator)) {
                    return sharedTarget;
                }
            } catch (Exception ignored) {}
            File base = new File(SyncEngine.vault(getContext()), "profiles/" + uin + "/media");
            File target = new File(base, name);
            try {
                if (!target.getCanonicalPath().startsWith(base.getCanonicalPath() + File.separator)) return null;
            } catch (Exception e) { return null; }
            return target;
        }
        return null;
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) {
        String p = uri == null ? "" : uri.getPath();
        if (p != null && p.endsWith(".apk")) return "application/vnd.android.package-archive";
        return "video/mp4";
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File f = resolveFile(uri);
        if (f == null || !f.isFile()) throw new FileNotFoundException("file not found");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] proj, String sel, String[] selArgs, String sort) {
        File f = resolveFile(uri);
        String name = f != null ? f.getName() : "file";
        long size = (f != null && f.isFile()) ? f.length() : 0L;
        MatrixCursor mc = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        mc.addRow(new Object[]{name, size});
        return mc;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
