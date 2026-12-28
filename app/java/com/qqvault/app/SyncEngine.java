package com.qqvault.app;

import android.content.Context;
import android.os.Process;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Root-based read-only QQ snapshot -> private vault (JSON + media). */
final class SyncEngine {
    static String QQ_DATA = "/data/user/0/com.tencent.mobileqq";
    static String QQ_DB = "/data/user/0/com.tencent.mobileqq/databases/nt_db";
    static String QQ_UID = "/data/user/0/com.tencent.mobileqq/files/uid";
    static String QQ_MEDIA = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ";
    private static final Pattern UID_TOKEN_RE = Pattern.compile("u_[A-Za-z0-9_-]{18,32}");
    private static final Pattern BEACON_PAIR_RE = Pattern.compile("\"home_uin\"\\s*:\\s*\"([0-9]{5,12})\"[^\\}]{0,120}\"uid\"\\s*:\\s*\"(u_[A-Za-z0-9_-]{18,32})\"");
    private static final Pattern UIN_UID_HASH_RE = Pattern.compile("([0-9]{5,12})###(u_[A-Za-z0-9_-]{18,32})");

    static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    static volatile String phase = "";
    static volatile String lastError = null;
    static final List<String> LOG = Collections.synchronizedList(new ArrayList<>());
    static volatile long T0 = 0;

    static final AtomicBoolean DISCOVER_RUNNING = new AtomicBoolean(false);
    static volatile JSONObject discoverResult = null;
    static volatile String discoverError = null;
    private static volatile String cachedPlainKey = "";
    private static volatile long cachedPlainAt = 0;
    private static volatile Identity cachedIdentity = null;

    // Unified background task progress for zip export / HTML export / zip import / debug zip export
    static final AtomicBoolean TASK_RUNNING = new AtomicBoolean(false);
    static volatile String taskKind = "";
    static volatile String taskTitle = "";
    static volatile String taskPhase = "";
    static volatile int taskDone = 0;
    static volatile int taskTotal = 0;
    static volatile long taskBytes = 0;
    static volatile String taskError = null;
    static volatile String taskSummary = "";
    static volatile long taskT0 = 0;

    interface ProgressCb {
        void onProgress(String phase, int done, int total, long bytes);
    }

    static void beginTask(String kind, String title, String phaseText) {
        taskKind = kind; taskTitle = title; taskPhase = phaseText;
        taskDone = 0; taskTotal = 0; taskBytes = 0;
        taskError = null; taskSummary = ""; taskT0 = System.currentTimeMillis();
        TASK_RUNNING.set(true);
    }

    static void updateTask(String phaseText, int done, int total, long bytes) {
        if (phaseText != null) taskPhase = phaseText;
        taskDone = done; taskTotal = total; taskBytes = bytes;
    }

    static void endTask(Context ctx, String summary, String error) {
        long ms = taskT0 > 0 ? (System.currentTimeMillis() - taskT0) : 0;
        taskSummary = summary == null ? "" : summary;
        taskError = error;
        taskPhase = error != null ? "失败" : "完成";
        TASK_RUNNING.set(false);
        try {
            if (debugEnabled(ctx)) {
                String ts = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new java.util.Date());
                String line = ts + " kind=" + taskKind + " ms=" + ms + " done=" + taskDone + "/" + taskTotal
                        + " bytes=" + taskBytes + " summary=" + taskSummary + " error=" + (error == null ? "null" : error) + "\n";
                appendDebugLog(ctx, "debug/task-history.log", line);
            }
        } catch (Exception ignored) {}
    }

    static JSONObject getTaskStatus() throws Exception {
        JSONObject o = new JSONObject();
        o.put("running", TASK_RUNNING.get());
        o.put("kind", taskKind == null ? "" : taskKind);
        o.put("title", taskTitle == null ? "" : taskTitle);
        o.put("phase", taskPhase == null ? "" : taskPhase);
        o.put("done", taskDone);
        o.put("total", taskTotal);
        o.put("bytes", taskBytes);
        o.put("summary", taskSummary == null ? "" : taskSummary);
        o.put("error", taskError == null ? JSONObject.NULL : taskError);
        return o;
    }

    static File vault(Context c) { return new File(c.getFilesDir(), "vault"); }
    static File sharedMediaDir(Context c) { return new File(vault(c), "media"); }
    static File settingsFile(Context c) { return new File(vault(c), "settings.json"); }
    static File profilesFile(Context c) { return new File(vault(c), "profiles.json"); }

    /** Resolve a media file checking shared vault/media/ first, then legacy profiles/<uin>/media/. */
    static File resolveMediaFile(Context ctx, String uin, String relOrName) {
        if (relOrName == null || relOrName.isEmpty()) return null;
        String name = relOrName.startsWith("media/") ? relOrName.substring("media/".length()) : relOrName;
        if (name.contains("/") || name.contains("..")) {
            return uin == null || uin.isEmpty() ? null : new File(new File(vault(ctx), "profiles/" + uin), relOrName);
        }
        File shared = new File(sharedMediaDir(ctx), name);
        if (shared.isFile()) return shared;
        if (uin != null && !uin.isEmpty()) {
            File legacy = new File(vault(ctx), "profiles/" + uin + "/media/" + name);
            if (legacy.isFile()) return legacy;
        }
        return shared;
    }

    static File findMediaFileAny(Context ctx, String uin, String md5) {
        File f = findMediaFile(sharedMediaDir(ctx), md5);
        if (f != null) return f;
        if (uin != null && !uin.isEmpty()) {
            return findMediaFile(new File(vault(ctx), "profiles/" + uin + "/media"), md5);
        }
        return null;
    }

    /**
     * Move/consolidate a legacy per-profile media file into shared vault/media/ without duplicating.
     * Keeps highest quality (raw/video > img > thumb), then larger size on equal rank, then tie-breaker.
     * Returns bytes freed by deleting a duplicate (0 if moved cleanly as the sole copy).
     */
    static long promoteMediaToShared(File src, File sharedDir, String incomingQ, boolean preferIncomingOnTie) throws Exception {
        if (src == null || !src.isFile()) return 0;
        sharedDir.mkdirs();
        String name = src.getName();
        File srcQ = new File(src.getParentFile(), name + ".q");
        if (incomingQ == null || incomingQ.isEmpty()) incomingQ = ArchiveZip.sidecarValue(src);
        File dst = new File(sharedDir, name);
        if (src.getCanonicalPath().equals(dst.getCanonicalPath())) return 0;
        if (!dst.exists()) {
            if (!src.renameTo(dst)) {
                ArchiveZip.copyInto(src, dst);
                src.delete();
            }
            File dstQ = new File(sharedDir, name + ".q");
            if (srcQ.isFile()) {
                if (!srcQ.renameTo(dstQ)) { ArchiveZip.copyInto(srcQ, dstQ); srcQ.delete(); }
            } else if (incomingQ != null && !incomingQ.isEmpty()) {
                ArchiveZip.writeSidecar(dst, incomingQ);
            }
            return 0;
        }
        String dstQVal = ArchiveZip.sidecarValue(dst);
        int inR = ArchiveZip.qualityRank(incomingQ);
        int dstR = ArchiveZip.qualityRank(dstQVal);
        boolean takeIncoming = (inR > dstR) || (inR == dstR && src.length() > dst.length())
                || (inR == dstR && src.length() == dst.length() && preferIncomingOnTie);
        long freed;
        if (takeIncoming) {
            freed = dst.length();
            dst.delete();
            if (!src.renameTo(dst)) {
                ArchiveZip.copyInto(src, dst);
                src.delete();
            }
            if (incomingQ != null && !incomingQ.isEmpty()) ArchiveZip.writeSidecar(dst, incomingQ);
            else if (srcQ.isFile()) { File dq = new File(sharedDir, name + ".q"); dq.delete(); srcQ.renameTo(dq); }
            srcQ.delete();
        } else {
            freed = src.length();
            src.delete();
            srcQ.delete();
        }
        return freed;
    }

    /** Promote all legacy files in a profile's media/ dir into shared vault/media/ via fast O(1) renameTo. */
    static long migrateProfileMediaToShared(File legacyMediaDir, File sharedDir, boolean preferIncomingOnTie) {
        if (legacyMediaDir == null || !legacyMediaDir.isDirectory()) return 0;
        File[] fs = legacyMediaDir.listFiles();
        if (fs == null || fs.length == 0) return 0;
        long freed = 0;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.endsWith(".q") || n.endsWith(".tmp")) continue;
            try { freed += promoteMediaToShared(f, sharedDir, ArchiveZip.sidecarValue(f), preferIncomingOnTie); }
            catch (Exception ignored) {}
        }
        // Clean leftover orphan .q/.tmp in legacy dir
        File[] rem = legacyMediaDir.listFiles();
        if (rem != null) for (File f : rem) {
            String n = f.getName();
            if (n.endsWith(".q") || n.endsWith(".tmp")) f.delete();
        }
        return freed;
    }

    static void log(String s) {
        long el = T0 > 0 ? System.currentTimeMillis() - T0 : 0;
        LOG.add("[" + el + "ms] " + s);
        if (LOG.size() > 400) LOG.remove(0);
    }

    static boolean DEBUG_LOG = false;
    static void dlog(String s) { if (DEBUG_LOG) log(s); }

    static String readSidecarQuality(File mediaDir, String destName) {
        File qf = new File(mediaDir, destName + ".q");
        if (!qf.isFile()) return null;
        try {
            String q = new String(SqlCipherDecrypt.readAll(qf), StandardCharsets.UTF_8).trim();
            return q.isEmpty() ? null : q;
        } catch (Exception e) { return null; }
    }

    static String readText(File f) { try { return new String(SqlCipherDecrypt.readAll(f), StandardCharsets.UTF_8); } catch (Exception e) { return null; } }
    static void writeText(File f, String s) throws Exception {
        File p = f.getParentFile(); if (p != null) p.mkdirs();
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream fo = new FileOutputStream(tmp)) { fo.write(s.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(f)) { try (FileOutputStream fo2 = new FileOutputStream(f)) { fo2.write(s.getBytes(StandardCharsets.UTF_8)); } tmp.delete(); }
    }
    static JSONObject readJson(File f) { String s = readText(f); if (s == null) return null; try { return new JSONObject(s); } catch (Exception e) { return null; } }

    static String md5hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(); for (byte b : d) sb.append(String.format("%02x", b & 0xff));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }

    static String exec(String[] cmd, File workDir) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (workDir != null) pb.directory(workDir);
        pb.redirectErrorStream(true);
        java.lang.Process p = pb.start();
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (InputStream in = p.getInputStream()) {
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
        }
        int code = p.waitFor();
        String out = new String(bo.toByteArray(), StandardCharsets.UTF_8);
        if (code != 0) throw new RuntimeException("命令失败(" + code + "): " + (out.length() > 500 ? out.substring(0, 500) : out));
        return out;
    }

    static String shEscape(String s) { return "'" + s.replace("'", "'\\''") + "'"; }

    /** Append a path and its /sdcard <-> /data/media/0 variant (app mount namespaces may hide /sdcard/Android/data). */
    static void appendPathVariants(StringBuilder sb, String path) {
        sb.append(" ").append(shEscape(path));
        String alt = null;
        String pre = "/data/media/0/Android/data/";
        String sd = "/sdcard/Android/data/";
        if (path.startsWith(pre)) alt = sd + path.substring(pre.length());
        else if (path.startsWith(sd)) alt = pre + path.substring(sd.length());
        if (alt != null) sb.append(" ").append(shEscape(alt));
    }

    /** Append quality|path specs (plus /sdcard <-> /data/media/0 variants) for ordered source selection. */
    static void appendSourceVariants(StringBuilder sb, String quality, String path) {
        sb.append(" ").append(shEscape(quality)).append(" ").append(shEscape(path));
        String alt = null;
        String pre = "/data/media/0/Android/data/";
        String sd = "/sdcard/Android/data/";
        if (path.startsWith(pre)) alt = sd + path.substring(pre.length());
        else if (path.startsWith(sd)) alt = pre + path.substring(sd.length());
        if (alt != null) sb.append(" ").append(shEscape(quality)).append(" ").append(shEscape(alt));
    }

    static String fmtSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024L * 1024) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }

    static String ntDirForUid(String uid) {
        return "nt_qq_" + md5hex(md5hex(uid) + "nt_kernel");
    }

    static java.lang.Process startRootCmd(String cmd) throws Exception {
        String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
        Exception last = null;
        for (String c : cands) {
            try { return new ProcessBuilder(c, "-c", cmd).redirectErrorStream(false).start(); }
            catch (java.io.IOException e) { last = e; }
        }
        throw new RuntimeException("找不到 su（请在 root 管理器里授权）: " + last);
    }

    /** Zero-copy streaming decrypt from a root-owned QQ database straight into plainOut (no encrypted DB copy on disk). */
    static void rootDecryptDb(final String label, String remoteDb, String remoteWal, long dbSize, long walSize,
                              File plainOut, File tmpWal, final String uidHash) throws Exception {
        java.lang.Process p = startRootCmd("cat -- " + shEscape(remoteDb));
        SqlCipherDecrypt.Keys keys;
        ByteArrayOutputStream eb = new ByteArrayOutputStream();
        Thread errDrainer = new Thread(() -> {
            try (InputStream ein = p.getErrorStream()) {
                byte[] b = new byte[1024]; int n;
                while ((n = ein.read(b)) > 0 && eb.size() < 4096) eb.write(b, 0, n);
            } catch (Exception ignored) {}
        }, "qqv-err");
        errDrainer.setDaemon(true);
        errDrainer.start();
        try (InputStream in = p.getInputStream()) {
            SqlCipherDecrypt.ProgressListener pl = dbSize > 32L * 1024 * 1024 ? done -> {
                int pct = (int) Math.min(99, (done * 100L) / Math.max(1L, dbSize));
                phase = "流式解密 " + label + " (" + fmtSize(done) + " / " + fmtSize(dbSize) + " · " + pct + "%)";
            } : null;
            keys = SqlCipherDecrypt.decryptStream(in, plainOut, rand -> md5hex(uidHash + rand).getBytes(StandardCharsets.US_ASCII), pl);
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
        int code = p.waitFor();
        try { errDrainer.join(500); } catch (Exception ignored) {}
        if (code != 0) {
            String err = new String(eb.toByteArray(), StandardCharsets.UTF_8).trim();
            if (!err.isEmpty()) throw new RuntimeException("读取库失败(" + code + "): " + err);
        }
        if (keys.zeroPages > 0 || keys.lockBypassPages > 0) {
            log(label + " 解密特殊页: zero=" + keys.zeroPages + ", lockBypass=" + keys.lockBypassPages
                    + (keys.notes.length() > 0 ? (" (" + keys.notes.toString().trim() + ")") : ""));
        }
        if (walSize > 32 && remoteWal != null && !remoteWal.isEmpty()) {
            long usable = plainOut.getParentFile() != null ? plainOut.getParentFile().getUsableSpace() : 0;
            if (walSize <= 128L * 1024 * 1024 && usable > walSize + 32L * 1024 * 1024) {
                java.lang.Process wp = startRootCmd("cat -- " + shEscape(remoteWal));
                try (InputStream win = wp.getInputStream(); FileOutputStream wout = new FileOutputStream(tmpWal)) {
                    byte[] b = new byte[32768]; int n;
                    while ((n = win.read(b)) > 0) wout.write(b, 0, n);
                } finally {
                    try { wp.destroy(); } catch (Exception ignored) {}
                }
                wp.waitFor();
                try {
                    SqlCipherDecrypt.applyWal(tmpWal, plainOut, keys);
                    if (keys.walFramesApplied > 0) log(label + " 已合入 WAL " + keys.walFramesApplied + " 帧 (" + fmtSize(walSize) + ")");
                } finally { tmpWal.delete(); }
            } else {
                log(label + " 跳过过大或空间不足的 WAL: " + fmtSize(walSize) + " (可用 " + fmtSize(usable) + ")");
            }
        }
    }

    /** Run a shell script as root; tries common su locations if the first is missing. */
    static String runRoot(String scriptPath, File workDir) {
        String cmd = "sh " + shEscape(scriptPath);
        String[] cands = {"su", "/system/bin/su", "/system/xbin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su"};
        Exception last = null;
        for (String c : cands) {
            try {
                return exec(new String[]{c, "-c", cmd}, workDir);
            } catch (java.io.IOException e) {
                last = e;
            } catch (Exception e) {
                throw new RuntimeException(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }
        throw new RuntimeException("找不到 su（请在 root 管理器里授权）: " + last);
    }


    static final class Identity {
        String uin = "", uid = "", ntDirName = "", ntDirPath = "", source = "";
        long lastMod = 0;
        final Map<String, Long> dbSizes = new HashMap<String, Long>();
    }

    private static void scanFileForUids(File f, Set<String> targetDirs, Map<String, Identity> matchedByDir, String sourceTag) {
        if (f == null || !f.isFile() || f.length() == 0 || f.length() > 32L * 1024 * 1024) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[256 * 1024];
            String tail = "";
            int n;
            Map<String, String> uinByUid = new HashMap<String, String>();
            while ((n = in.read(buf)) > 0) {
                String chunk = tail + new String(buf, 0, n, StandardCharsets.ISO_8859_1);
                Matcher pm = BEACON_PAIR_RE.matcher(chunk);
                while (pm.find()) uinByUid.put(pm.group(2), pm.group(1));
                Matcher hm = UIN_UID_HASH_RE.matcher(chunk);
                while (hm.find()) uinByUid.put(hm.group(2), hm.group(1));
                Matcher um = UID_TOKEN_RE.matcher(chunk);
                while (um.find()) {
                    String uid = um.group();
                    String dn = ntDirForUid(uid);
                    if (targetDirs.contains(dn)) {
                        Identity cur = matchedByDir.get(dn);
                        if (cur == null) {
                            cur = new Identity();
                            cur.uid = uid; cur.ntDirName = dn; cur.ntDirPath = QQ_DB + "/" + dn; cur.source = sourceTag;
                            matchedByDir.put(dn, cur);
                        }
                        if (cur.uin.isEmpty() && uinByUid.containsKey(uid)) cur.uin = uinByUid.get(uid);
                    }
                }
                tail = chunk.length() > 256 ? chunk.substring(chunk.length() - 256) : chunk;
            }
            for (Identity id : matchedByDir.values()) {
                if (id.uin.isEmpty() && uinByUid.containsKey(id.uid)) id.uin = uinByUid.get(id.uid);
            }
        } catch (Exception ignored) {}
    }

    /** Multi-source UID discovery + DB metadata probe (0 MB copied before decryption). */
    static List<Identity> probeIdentities(Context ctx, File scripts, File uidMeta) throws Exception {
        int appUid = Process.myUid();
        File sh = new File(scripts, "probe_id.sh");
        String s = "#!/system/bin/sh\n"
                + "DB=" + shEscape(QQ_DB) + "\n"
                + "UID_DIR=" + shEscape(QQ_UID) + "\n"
                + "META=" + shEscape(uidMeta.getAbsolutePath()) + "\n"
                + "rm -rf \"$META\"; mkdir -p \"$META\"\n"
                + "if [ ! -d \"$DB\" ]; then echo PROBE_NO_DB; exit 0; fi\n"
                + "for d in \"$DB\"/nt_qq_*; do\n"
                + "  [ -d \"$d\" ] || continue\n"
                + "  dn=$(basename \"$d\")\n"
                + "  t1=$(stat -c '%Y' \"$d/nt_msg.db\" 2>/dev/null || echo 0)\n"
                + "  t2=$(stat -c '%Y' \"$d/nt_msg.db-wal\" 2>/dev/null || echo 0)\n"
                + "  tm=$t1; [ \"$t2\" -gt \"$tm\" ] 2>/dev/null && tm=$t2\n"
                + "  echo \"NTDIR|$dn|$tm\"\n"
                + "  for fn in nt_msg.db nt_msg.db-wal group_info.db group_info.db-wal profile_info.db profile_info.db-wal; do\n"
                + "    if [ -f \"$d/$fn\" ]; then\n"
                + "      sz=$(stat -c '%s' \"$d/$fn\" 2>/dev/null || echo 0)\n"
                + "      echo \"DBSIZE|$dn|$fn|$sz\"\n"
                + "    fi\n"
                + "  done\n"
                + "  for gf in \"$d\"/gpro*u_*.db; do\n"
                + "    [ -f \"$gf\" ] && echo \"GPRO|$dn|$(basename \"$gf\")\"\n"
                + "  done\n"
                + "done\n"
                + "if [ -d \"$UID_DIR\" ]; then\n"
                + "  ls -1A \"$UID_DIR\" 2>/dev/null | while IFS= read -r f; do echo \"UIDFILE|$f\"; done\n"
                + "fi\n"
                + "echo PROBE_OK\n";
        writeText(sh, s);
        String out = runRoot(sh.getAbsolutePath(), ctx.getFilesDir());
        if (out.contains("PROBE_NO_DB")) throw new RuntimeException("找不到 QQ 数据库目录（未安装 QQ 或未授权 root）");
        if (!out.contains("PROBE_OK")) throw new RuntimeException("读取 QQ 账号信息失败: " + out.trim());

        Map<String, Long> dirMtime = new LinkedHashMap<String, Long>();
        Map<String, Map<String, Long>> dirSizes = new HashMap<String, Map<String, Long>>();
        List<String> uidFiles = new ArrayList<String>();
        List<String[]> gproFiles = new ArrayList<String[]>();
        for (String line : out.split("\n")) {
            if (line.startsWith("NTDIR|")) {
                String[] p = line.split("\\|");
                if (p.length >= 3) {
                    long tm = 0; try { tm = Long.parseLong(p[2].trim()); } catch (Exception ignored) {}
                    dirMtime.put(p[1], tm);
                }
            } else if (line.startsWith("DBSIZE|")) {
                String[] p = line.split("\\|");
                if (p.length >= 4) {
                    long sz = 0; try { sz = Long.parseLong(p[3].trim()); } catch (Exception ignored) {}
                    Map<String, Long> sm = dirSizes.get(p[1]);
                    if (sm == null) { sm = new HashMap<String, Long>(); dirSizes.put(p[1], sm); }
                    sm.put(p[2], sz);
                }
            } else if (line.startsWith("UIDFILE|")) {
                String f = line.substring(8).trim();
                if (!f.isEmpty()) uidFiles.add(f);
            } else if (line.startsWith("GPRO|")) {
                String[] p = line.split("\\|");
                if (p.length >= 3) gproFiles.add(new String[]{p[1], p[2]});
            }
        }
        if (dirMtime.isEmpty()) throw new RuntimeException("没有在 QQ 的 nt_db 里找到账号数据库目录");
        log("探测到 " + dirMtime.size() + " 个账号目录，files/uid " + uidFiles.size() + " 项");

        Map<String, Identity> matchedByDir = new LinkedHashMap<String, Identity>();
        for (String n : uidFiles) {
            int i = n.indexOf("###");
            if (i <= 0) continue;
            String uin = n.substring(0, i), uid = n.substring(i + 3);
            String want = ntDirForUid(uid);
            if (dirMtime.containsKey(want)) {
                Identity id = new Identity();
                id.uin = uin; id.uid = uid; id.ntDirName = want; id.ntDirPath = QQ_DB + "/" + want; id.source = "files/uid";
                matchedByDir.put(want, id);
            }
        }
        for (String[] gf : gproFiles) {
            String dn = gf[0], fn = gf[1];
            Matcher m = UID_TOKEN_RE.matcher(fn);
            while (m.find()) {
                String uid = m.group();
                if (ntDirForUid(uid).equals(dn) && !matchedByDir.containsKey(dn)) {
                    Identity id = new Identity();
                    id.uid = uid; id.ntDirName = dn; id.ntDirPath = QQ_DB + "/" + dn; id.source = "gpro-db";
                    matchedByDir.put(dn, id);
                }
            }
        }
        if (matchedByDir.size() < dirMtime.size()) {
            File shFb = new File(scripts, "probe_fallback.sh");
            String fb = "#!/system/bin/sh\n"
                    + "QD=" + shEscape(QQ_DATA) + "\n"
                    + "META=" + shEscape(uidMeta.getAbsolutePath()) + "\n"
                    + "mkdir -p \"$META\"\n"
                    + "for f in \"$QD/databases/beacon_db_com.tencent.mobileqq\" \"$QD/shared_prefs/common_mmkv_configurations.xml\" \"$QD/files/mmkv/common_mmkv_configurations\" \"$QD/files/mmkv/qq_account_mmkv\" \"$QD/files/mmkv/nt_kernel_mmkv\"; do\n"
                    + "  [ -f \"$f\" ] && cp -f \"$f\" \"$META/\" 2>/dev/null || true\n"
                    + "done\n"
                    + "chown -R " + appUid + ":" + appUid + " \"$META\" 2>/dev/null || true\n"
                    + "chmod -R u+rwX \"$META\" 2>/dev/null || true\n"
                    + "echo FB_OK\n";
            writeText(shFb, fb);
            try { runRoot(shFb.getAbsolutePath(), ctx.getFilesDir()); } catch (Exception ignored) {}
            File[] mfs = uidMeta.listFiles();
            if (mfs != null) for (File mf : mfs) scanFileForUids(mf, dirMtime.keySet(), matchedByDir, "fallback:" + mf.getName());
        }

        List<Identity> found = new ArrayList<Identity>(matchedByDir.values());
        for (Identity id : found) {
            Long tm = dirMtime.get(id.ntDirName);
            id.lastMod = tm == null ? 0L : tm;
            Map<String, Long> sm = dirSizes.get(id.ntDirName);
            if (sm != null) id.dbSizes.putAll(sm);
        }
        if (found.isEmpty()) throw new RuntimeException("没有在 QQ 数据目录里找到可匹配的账号 UID");
        Collections.sort(found, (a, b) -> Long.compare(b.lastMod, a.lastMod));
        return found;
    }

    static void run(Context ctx) { run(ctx, false); }

    static void run(Context ctx, boolean autoMode) {
        if (!RUNNING.compareAndSet(false, true)) return;
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis();
        try {
            syncInternal(ctx, autoMode);
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage() == null ? t : t.getMessage());
            log("失败: " + lastError);
            if (DEBUG_LOG) {
                java.io.StringWriter sw = new java.io.StringWriter();
                t.printStackTrace(new java.io.PrintWriter(sw));
                log("DEBUG 堆栈: " + sw.toString().replace("\n", " | "));
            }
        } finally {
            phase = "";
            // persist last sync log for troubleshooting
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("time=").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()))
                  .append(" error=").append(lastError == null ? "null" : lastError).append("\n");
                synchronized (LOG) { for (String l : LOG) sb.append(l).append("\n"); }
                String logText = sb.toString();
                writeText(new File(vault(ctx), "last-sync.log"), logText);
                if (DEBUG_LOG) appendDebugLog(ctx, "debug/sync-history.log", "\n===== " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()) + " =====\n" + logText);
            } catch (Exception ignored) {}
            RUNNING.set(false);
        }
    }

    static final class Snap {
        File filesDir, sync, scripts, plainDir;
        Identity id;
        QqParser.Result res;
    }

    static JSONObject ensureSettings(Context ctx) throws Exception {
        JSONObject settings = readJson(settingsFile(ctx));
        if (settings == null) {
            settings = new JSONObject();
            settings.put("theme", "qq"); settings.put("view", "chat");
            settings.put("autoSync", false); settings.put("autoSyncIntervalMin", 30);
            settings.put("syncRetractions", false);
            settings.put("experimentalCrossSync", true);
            settings.put("inferNestedImages", false);
            settings.put("inferNestedRangeHours", 0);
            settings.put("debugLog", false);
            writeText(settingsFile(ctx), settings.toString());
        }
        return settings;
    }

    static JSONObject ensureProfiles(Context ctx) throws Exception {
        JSONObject profiles = readJson(profilesFile(ctx));
        if (profiles == null) { profiles = new JSONObject(); profiles.put("schema", 1); profiles.put("active", ""); profiles.put("profiles", new JSONArray()); writeText(profilesFile(ctx), profiles.toString()); }
        return profiles;
    }

    static File plainCacheDir(Context ctx) { return new File(ctx.getFilesDir(), "sync_plain_cache"); }

    static void clearPlainCache(Context ctx) {
        cachedPlainKey = "";
        cachedPlainAt = 0;
        cachedIdentity = null;
        deleteTree(plainCacheDir(ctx));
    }

    private static Snap prepare(Context ctx, JSONObject settings, boolean summaryOnly) throws Exception {
        File filesDir = ctx.getFilesDir();
        File vault = vault(ctx);
        vault.mkdirs();
        File sync = new File(filesDir, "sync");
        File scripts = new File(filesDir, "scripts");
        scripts.mkdirs();
        deleteTree(sync);
        sync.mkdirs();
        File uidMeta = new File(sync, "uid_meta");
        File walTmpDir = new File(sync, "wal_tmp");
        walTmpDir.mkdirs();

        phase = "识别 QQ 账号与数据库";
        long usable = filesDir.getUsableSpace();
        log((summaryOnly ? "开始读取会话列表" : "开始同步") + "（可用空间 " + fmtSize(usable) + "）");
        List<Identity> allIds = probeIdentities(ctx, scripts, uidMeta);
        deleteTree(uidMeta);
        Identity id = allIds.get(0);
        long szMsg = id.dbSizes.containsKey("nt_msg.db") ? id.dbSizes.get("nt_msg.db") : 0L;
        long szGrp = id.dbSizes.containsKey("group_info.db") ? id.dbSizes.get("group_info.db") : 0L;
        long szPro = id.dbSizes.containsKey("profile_info.db") ? id.dbSizes.get("profile_info.db") : 0L;
        long needDbBytes = szMsg + szGrp + szPro;
        String cacheKey = id.ntDirName + "|" + id.lastMod + "|" + szMsg + "|" + szGrp + "|" + szPro;
        log("账号 " + (id.uin.isEmpty() ? id.ntDirName : id.uin) + " / " + id.ntDirName
                + "，核心库 " + fmtSize(needDbBytes) + " (nt_msg=" + fmtSize(szMsg) + ", group=" + fmtSize(szGrp) + ", profile=" + fmtSize(szPro) + ")");

        // Determine selected groups BEFORE parsing so unselected chats are skipped for huge speed & RAM savings!
        Set<String> selectedGroups = null;
        if (!summaryOnly && !id.uin.isEmpty()) {
            JSONObject selObj = settings.optJSONObject("selectedGroups");
            if (selObj != null) {
                JSONArray sa = selObj.optJSONArray(id.uin);
                if (sa != null && sa.length() > 0) {
                    selectedGroups = new HashSet<String>();
                    for (int i = 0; i < sa.length(); i++) selectedGroups.add(sa.optString(i));
                }
            }
        }

        // Reuse freshly decrypted plain DB from discoverGroups (valid for 8 min if DB unchanged) to avoid decrypting 4 GB twice!
        File cacheDir = plainCacheDir(ctx);
        boolean reuseCache = !summaryOnly
                && cacheKey.equals(cachedPlainKey)
                && (System.currentTimeMillis() - cachedPlainAt) < 8L * 60L * 1000L
                && new File(cacheDir, "nt_msg.db").isFile();
        File plainDir = summaryOnly ? cacheDir : (reuseCache ? cacheDir : new File(sync, "plain"));

        QqParser.Result res;
        boolean keepCache = false;
        try {
            if (reuseCache) {
                log("复用刚解密的本地库缓存，跳过重复解密");
            } else {
                if (summaryOnly) clearPlainCache(ctx);
                plainDir.mkdirs();
                long curUsable = filesDir.getUsableSpace();
                if (needDbBytes > 0 && curUsable < needDbBytes + 64L * 1024 * 1024) {
                    throw new RuntimeException("设备剩余空间不足以解密聊天库（可用 " + fmtSize(curUsable) + "，需要约 " + fmtSize(needDbBytes + 64L * 1024 * 1024) + "），请先清理手机空间后再同步。");
                }
                String uidHash = md5hex(id.uid);
                for (String name : new String[]{"nt_msg", "group_info", "profile_info"}) {
                    long dsz = id.dbSizes.containsKey(name + ".db") ? id.dbSizes.get(name + ".db") : 0L;
                    long wsz = id.dbSizes.containsKey(name + ".db-wal") ? id.dbSizes.get(name + ".db-wal") : 0L;
                    if (dsz <= 0) { log("跳过缺失: " + name + ".db"); continue; }
                    phase = "流式解密 " + name + ".db";
                    rootDecryptDb(name + ".db", id.ntDirPath + "/" + name + ".db", id.ntDirPath + "/" + name + ".db-wal",
                            dsz, wsz, new File(plainDir, name + ".db"), new File(walTmpDir, name + ".db-wal"), uidHash);
                }
                log("数据库流式解密完成");
            }

            phase = summaryOnly ? "读取会话列表" : "解析消息与转发";
            res = QqParser.parse(plainDir, id.uin, id.uid, selectedGroups, summaryOnly);
            if (id.uin.isEmpty() && res.profile != null) {
                String recovered = res.profile.optString("uin", "");
                if (!recovered.isEmpty()) id.uin = recovered;
            }
            if (!summaryOnly) {
                QqParser.resolveNestedForwards(res, vault);
                int nestedTotal = res.nestedInlineResolved + res.nestedResidResolved + res.nestedPreviewResolved;
                log("解析完成: " + res.groups.length() + " 个会话, " + res.media.size() + " 个媒体引用; 本地转发索引 "
                        + res.forwardByResid.size() + " 条"
                        + (nestedTotal > 0 ? (", 精确还原嵌套 " + nestedTotal + " 条(内嵌:" + res.nestedInlineResolved + " resid:" + res.nestedResidResolved + " 唯一摘要:" + res.nestedPreviewResolved + ")") : ""));
            } else {
                log("发现 " + res.groups.length() + " 个会话");
                cachedPlainKey = cacheKey;
                cachedPlainAt = System.currentTimeMillis();
                cachedIdentity = id;
                keepCache = true;
            }
        } finally {
            deleteTree(walTmpDir);
            if (!keepCache) {
                if (plainDir.equals(cacheDir)) clearPlainCache(ctx);
                else deleteTree(plainDir);
            }
        }

        Snap snap = new Snap();
        snap.filesDir = filesDir; snap.sync = sync; snap.scripts = scripts; snap.plainDir = plainDir; snap.id = id; snap.res = res;
        return snap;
    }

    static boolean startDiscover(Context ctx) {
        if (!RUNNING.compareAndSet(false, true)) return false;
        DISCOVER_RUNNING.set(true);
        discoverResult = null;
        discoverError = null;
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis();
        final Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            File syncDir = new File(app.getFilesDir(), "sync");
            try {
                JSONObject settings = ensureSettings(app);
                DEBUG_LOG = settings.optBoolean("debugLog", false);
                Snap snap = prepare(app, settings, true);
                JSONObject out = new JSONObject();
                out.put("ok", true); out.put("uin", snap.id.uin);
                out.put("groups", snap.res.groups);
                JSONObject sg = settings.optJSONObject("selectedGroups");
                if (sg != null && sg.optJSONArray(snap.id.uin) != null) out.put("selected", sg.optJSONArray(snap.id.uin));
                discoverResult = out;
            } catch (Throwable e) {
                discoverError = e.getMessage() == null ? e.toString() : e.getMessage();
                lastError = discoverError;
                log("读取会话列表失败: " + discoverError);
            } finally {
                deleteTree(syncDir);
                phase = "";
                DISCOVER_RUNNING.set(false);
                RUNNING.set(false);
            }
        }, "qqv-discover");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static JSONObject getDiscoverStatus() throws Exception {
        JSONObject o = new JSONObject();
        boolean running = DISCOVER_RUNNING.get();
        o.put("running", running);
        o.put("phase", phase == null ? "" : phase);
        o.put("log", new JSONArray(LOG));
        o.put("error", discoverError == null ? JSONObject.NULL : discoverError);
        if (!running && discoverResult != null) o.put("result", discoverResult);
        return o;
    }

    static JSONObject discoverGroups(Context ctx) throws Exception {
        if (!RUNNING.compareAndSet(false, true)) throw new RuntimeException("正在同步中，请稍候");
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis();
        File syncDir = new File(ctx.getFilesDir(), "sync");
        try {
            JSONObject settings = ensureSettings(ctx);
            DEBUG_LOG = settings.optBoolean("debugLog", false);
            Snap snap = prepare(ctx, settings, true);
            JSONObject out = new JSONObject();
            out.put("ok", true); out.put("uin", snap.id.uin);
            out.put("groups", snap.res.groups);
            JSONObject sg = settings.optJSONObject("selectedGroups");
            if (sg != null && sg.optJSONArray(snap.id.uin) != null) out.put("selected", sg.optJSONArray(snap.id.uin));
            return out;
        } catch (Throwable t) {
            throw new RuntimeException(t.getMessage() == null ? t.toString() : t.getMessage());
        } finally {
            deleteTree(syncDir);
            phase = ""; T0 = 0; RUNNING.set(false);
        }
    }

    private static String computeDbFingerprint(Context ctx, JSONObject settings) {
        try {
            File scripts = new File(ctx.getFilesDir(), "scripts");
            scripts.mkdirs();
            File sh = new File(scripts, "db_stat.sh");
            String script = "#!/system/bin/sh\n"
                    + "DB=" + shEscape(QQ_DB) + "\n"
                    + "for f in \"$DB\"/nt_qq_*/nt_msg.db \"$DB\"/nt_qq_*/nt_msg.db-wal \"$DB\"/nt_qq_*/group_info.db \"$DB\"/nt_qq_*/group_info.db-wal \"$DB\"/nt_qq_*/profile_info.db \"$DB\"/nt_qq_*/profile_info.db-wal; do\n"
                    + "  [ -f \"$f\" ] && stat -c '%n|%s|%Y' \"$f\" 2>/dev/null\n"
                    + "done | sort\n"
                    + "echo FP_OK\n";
            writeText(sh, script);
            String out = runRoot(sh.getAbsolutePath(), ctx.getFilesDir());
            if (!out.contains("FP_OK")) return null;
            StringBuilder sb = new StringBuilder(out);
            sb.append("|sel=").append(settings.opt("selectedGroups"));
            sb.append("|ret=").append(settings.optBoolean("syncRetractions", false));
            sb.append("|inf=").append(settings.optBoolean("inferNestedImages", false));
            sb.append("|rng=").append(settings.optInt("inferNestedRangeHours", 0));
            sb.append("|ign=").append(settings.opt("ignoredMedia"));
            return md5hex(sb.toString());
        } catch (Exception e) { return null; }
    }

    private static void syncInternal(Context ctx, boolean autoMode) throws Exception {
        File vault = vault(ctx);
        JSONObject settings = ensureSettings(ctx);
        DEBUG_LOG = settings.optBoolean("debugLog", false);
        dlog("DEBUG 平台: " + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL + ", Android " + android.os.Build.VERSION.RELEASE + " (SDK " + android.os.Build.VERSION.SDK_INT + ")");
        dlog("DEBUG 设置: " + settings.toString());

        String curFp = computeDbFingerprint(ctx, settings);
        String prevFp = settings.optString("lastDbFingerprint", "");
        if (autoMode && curFp != null && !curFp.isEmpty() && curFp.equals(prevFp)) {
            log("定时增量检测：QQ 数据库无变化，跳过本次后台同步");
            phase = "";
            return;
        }
        JSONObject profiles = ensureProfiles(ctx);
        Snap snap = prepare(ctx, settings, false);
        File filesDir = snap.filesDir, sync = snap.sync, scripts = snap.scripts;
        try {
        Identity id = snap.id;
        QqParser.Result res = snap.res;
        int appUid = Process.myUid();

        Set<String> selectedGroups = null;
        JSONObject selObj = settings.optJSONObject("selectedGroups");
        if (selObj != null) {
            JSONArray sa = selObj.optJSONArray(id.uin);
            if (sa != null && sa.length() > 0) { selectedGroups = new HashSet<>(); for (int i = 0; i < sa.length(); i++) selectedGroups.add(sa.optString(i)); }
        }
        Set<String> ignoredMedia = new HashSet<>();
        JSONArray iga = settings.optJSONArray("ignoredMedia");
        if (iga != null) for (int i = 0; i < iga.length(); i++) ignoredMedia.add(iga.optString(i));
        log("已选群: " + (selectedGroups == null ? "全部" : selectedGroups.toString()) + ", 忽略媒体: " + ignoredMedia.size());

        // profile dirs + unified shared media pool (vault/media/ — zero duplication across accounts!)
        File profDir = new File(vault, "profiles/" + id.uin);
        File mediaDir = sharedMediaDir(ctx); mediaDir.mkdirs();
        File legacyMediaDir = new File(profDir, "media");
        migrateProfileMediaToShared(legacyMediaDir, mediaDir, true);
        File avDir = new File(profDir, "avatars"); avDir.mkdirs();
        File groupsDir = new File(profDir, "groups"); groupsDir.mkdirs();

        // Fast media copy script: single-probe $M root, 1 cp fork per file, single batch chown/chmod at end, live progress stream!
        phase = "准备归档媒体…";
        long tMedia0 = System.currentTimeMillis();
        File sh2 = new File(scripts, "sync_media.sh");
        StringBuilder sb = new StringBuilder(65536);
        sb.append("#!/system/bin/sh\n");
        sb.append("MD=").append(shEscape(mediaDir.getAbsolutePath())).append("\n");
        sb.append("M=").append(shEscape(QQ_MEDIA)).append("\n");
        sb.append("[ -d \"$M\" ] || M='/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ'\n");
        sb.append("copy_one() {\n");
        sb.append("  dest=\"$MD/$1\"; md5=\"$2\"; oldrank=\"$3\"; oldq=\"$4\"; shift 4\n");
        sb.append("  bestq=\"\"; bestp=\"\"\n");
        sb.append("  while [ $# -ge 2 ]; do\n");
        sb.append("    q=\"$1\"; p=\"$2\"; shift 2\n");
        sb.append("    case \"$q\" in raw|video) r=3;; img) r=2;; thumb) r=1;; *) r=0;; esac\n");
        sb.append("    if [ \"$r\" -gt \"$oldrank\" ] && [ -f \"$p\" ]; then bestq=\"$q\"; bestp=\"$p\"; break; fi\n");
        sb.append("  done\n");
        sb.append("  if [ -z \"$bestp\" ]; then\n");
        sb.append("    if [ -n \"$oldq\" ]; then printf 'EX\\t%s\\t%s\\n' \"$md5\" \"$oldq\"; else printf 'MISS\\t%s\\n' \"$md5\"; fi\n");
        sb.append("    return\n");
        sb.append("  fi\n");
        sb.append("  if cp -f -- \"$bestp\" \"$dest\" 2>/dev/null; then\n");
        sb.append("    printf '%s' \"$bestq\" > \"$dest.q\"\n");
        sb.append("    printf 'CP\\t%s\\t%s\\n' \"$md5\" \"$bestq\"\n");
        sb.append("  else\n");
        sb.append("    printf 'MISS\\t%s\\n' \"$md5\"\n");
        sb.append("  fi\n");
        sb.append("}\n");

        Map<String, String> preQuality = new HashMap<>();
        int skippedBest = 0, jobCount = 0;
        String mediaPrefix = QQ_MEDIA + "/";
        for (QqParser.MediaRef r : res.media.values()) {
            if (ignoredMedia.contains(r.md5)) continue;
            if (!r.video) {
                String destName = r.md5 + "." + r.ext;
                File destFile = new File(mediaDir, destName);
                String known = destFile.isFile() && destFile.length() > 0 ? readSidecarQuality(mediaDir, destName) : null;
                if ("raw".equals(known)) { preQuality.put(r.md5, "raw"); skippedBest++; continue; }
                int oldrank = "img".equals(known) ? 2 : ("thumb".equals(known) ? 1 : 0);
                sb.append("copy_one ").append(shEscape(destName)).append(' ').append(shEscape(r.md5)).append(' ').append(oldrank).append(' ').append(shEscape(known == null ? "" : known));
                for (String[] src : r.sources) {
                    String sp = src[1];
                    sb.append(' ').append(src[0]).append(' ');
                    if (sp.startsWith(mediaPrefix)) sb.append("\"$M/").append(sp.substring(mediaPrefix.length()).replace("\"", "\\\"")).append('"');
                    else sb.append(shEscape(sp));
                }
                sb.append('\n');
                jobCount++;
            } else {
                String destName = r.md5 + ".mp4";
                File destFile = new File(mediaDir, destName);
                String knownV = destFile.isFile() && destFile.length() > 0 ? readSidecarQuality(mediaDir, destName) : null;
                if (!"video".equals(knownV)) {
                    sb.append("copy_one ").append(shEscape(destName)).append(' ').append(shEscape(r.md5)).append(" 0 ''");
                    if (!r.sources.isEmpty()) {
                        String sp = r.sources.get(0)[1];
                        sb.append(" video ");
                        if (sp.startsWith(mediaPrefix)) sb.append("\"$M/").append(sp.substring(mediaPrefix.length()).replace("\"", "\\\"")).append('"');
                        else sb.append(shEscape(sp));
                    }
                    sb.append('\n');
                    jobCount++;
                } else { preQuality.put(r.md5, "video"); skippedBest++; }
                String thumbDest = r.md5 + "_thumb.png";
                File thumbFile = new File(mediaDir, thumbDest);
                String knownT = thumbFile.isFile() && thumbFile.length() > 0 ? readSidecarQuality(mediaDir, thumbDest) : null;
                if (knownT == null) {
                    sb.append("copy_one ").append(shEscape(thumbDest)).append(' ').append(shEscape(r.md5 + "_thumb")).append(" 0 ''");
                    if (r.sources.size() > 1) {
                        String sp = r.sources.get(1)[1];
                        sb.append(" thumb ");
                        if (sp.startsWith(mediaPrefix)) sb.append("\"$M/").append(sp.substring(mediaPrefix.length()).replace("\"", "\\\"")).append('"');
                        else sb.append(shEscape(sp));
                    }
                    sb.append('\n');
                    jobCount++;
                } else { preQuality.put(r.md5 + "_thumb", knownT); skippedBest++; }
            }
        }
        sb.append("chown -R ").append(appUid).append(':').append(appUid).append(" \"$MD\" 2>/dev/null || true\n");
        sb.append("chmod -R u+rwX,go+rX \"$MD\" 2>/dev/null || true\n");
        sb.append("restorecon -R \"$MD\" 2>/dev/null || true\n");
        sb.append("echo MEDIA_DONE\n");
        writeText(sh2, sb.toString());

        Map<String, String> quality = new HashMap<>(preQuality);
        int mediaCopied = 0, mediaKept = 0, mediaMissed = 0, mediaProc = 0;
        boolean sawMediaDone = false;
        if (jobCount > 0) {
            phase = "归档媒体 (0 / " + jobCount + ")";
            log("开始媒体归档: 跳过已有最佳 " + skippedBest + " 项，待检查 " + jobCount + " 项 (脚本 " + fmtSize(sb.length()) + ")");
            java.lang.Process mp = startRootCmd("sh " + shEscape(sh2.getAbsolutePath()));
            try (BufferedReader br = new BufferedReader(new InputStreamReader(mp.getInputStream(), StandardCharsets.UTF_8), 32768)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.equals("MEDIA_DONE")) { sawMediaDone = true; continue; }
                    if (line.startsWith("CP\t")) {
                        String[] p = line.split("\t");
                        if (p.length >= 3) quality.put(p[1], p[2]);
                        mediaCopied++; mediaProc++;
                    } else if (line.startsWith("EX\t")) {
                        String[] p = line.split("\t");
                        if (p.length >= 3) quality.put(p[1], p[2]);
                        mediaKept++; mediaProc++;
                    } else if (line.startsWith("MISS\t")) {
                        mediaMissed++; mediaProc++;
                    }
                    if ((mediaProc & 31) == 0 || mediaProc == jobCount) {
                        phase = "归档媒体 (" + mediaProc + " / " + jobCount + " · 新存 " + mediaCopied + ")";
                    }
                }
            } finally {
                try { mp.destroy(); } catch (Exception ignored) {}
            }
            mp.waitFor();
        } else {
            sawMediaDone = true;
            log("所有媒体均已是最佳画质，跳过复制 (" + skippedBest + " 项)");
        }
        long tMediaMs = System.currentTimeMillis() - tMedia0;
        int qRaw = 0, qImg = 0, qThumb = 0;
        for (String qv : quality.values()) { if ("raw".equals(qv) || "video".equals(qv)) qRaw++; else if ("img".equals(qv)) qImg++; else if ("thumb".equals(qv)) qThumb++; }
        log("媒体归档" + (sawMediaDone ? "完成" : "异常结束") + " (" + tMediaMs + "ms): 新复制 " + mediaCopied
                + ", 沿用 " + (mediaKept + skippedBest) + ", QQ未缓存 " + mediaMissed
                + " | 画质 raw/video=" + qRaw + ", img=" + qImg + ", thumb=" + qThumb);

        // write groups
        long tWrite0 = System.currentTimeMillis();
        Set<String> uins = new HashSet<>();
        phase = "写入归档";
        JSONArray summaries = res.groups;
        Map<String, JSONObject> groupMap = new LinkedHashMap<>();
        List<CacheFile> chatImgCache = null;
        Set<String> refChatImg = null;
        Set<String> usedInferredCache = new HashSet<>();
        // QqParser keeps full groups in res.fullGroups
        for (int i = 0; i < res.fullGroups.length(); i++) {
            JSONObject g = res.fullGroups.getJSONObject(i);
            String gid = g.getString("id");
            if (selectedGroups != null && !selectedGroups.contains(gid)) continue;
            groupMap.put(gid, g);
            JSONArray mems = g.getJSONArray("members");
            for (int j = 0; j < mems.length(); j++) { String u = mems.getJSONObject(j).optString("uin", ""); if (!u.isEmpty()) uins.add(u); }
            // merge with old archive
            File oldFile = new File(groupsDir, gid + ".json");
            JSONObject old = readJson(oldFile);
            if (old != null) {
                Map<String, JSONObject> newById = new LinkedHashMap<>();
                JSONArray nm = g.getJSONArray("messages");
                for (int k = 0; k < nm.length(); k++) { JSONObject mm = nm.getJSONObject(k); newById.put(mm.getString("id"), mm); }
                JSONArray merged = new JSONArray();
                Set<String> seen = new HashSet<>();
                JSONArray om = old.optJSONArray("messages");
                boolean retract = settings.optBoolean("syncRetractions", false);
                if (om != null) for (int k = 0; k < om.length(); k++) {
                    JSONObject mm = om.getJSONObject(k); String mid = mm.getString("id");
                    if (newById.containsKey(mid)) {
                        JSONObject nu = newById.get(mid);
                        JSONArray nseg = nu.optJSONArray("segments");
                        JSONArray oseg = mm.optJSONArray("segments");
                        boolean newEmpty = nseg == null || nseg.length() == 0;
                        boolean oldHad = oseg != null && oseg.length() > 0;
                        if (newEmpty && oldHad) {
                            // QQ cleared the message content (tombstone): keep old content, optionally mark recalled.
                            if (retract) mm.put("recalled", true);
                            merged.put(mm);
                        } else {
                            if (retract) nu.remove("recalled");
                            mergeInferred(oseg, nseg);
                            merged.put(nu);
                        }
                        seen.add(mid);
                    } else {
                        if (retract && !mm.optBoolean("cross", false)) mm.put("recalled", true);
                        merged.put(mm);
                    }
                }
                for (int k = 0; k < nm.length(); k++) { JSONObject mm = nm.getJSONObject(k); if (!seen.contains(mm.getString("id"))) merged.put(mm); }
                g.put("messages", merged);
                if (g.optString("name", "").isEmpty()) g.put("name", old.optString("name", gid));
            }
            // apply media results
            QqParser.applyMedia(g.getJSONArray("messages"), mediaDir, quality);
            if (settings.optBoolean("experimentalCrossSync", true)) {
                try { crossSync(ctx, id.uin, g, mediaDir, ignoredMedia); } catch (Exception e) { log("交叉同步失败(不影响): " + e.getMessage()); }
            }
            markIgnored(g.getJSONArray("messages"), ignoredMedia);
            /* 旧版按缓存修改时间猜测嵌套转发图片的逻辑已停用（已由 QqParser 全局 resid / 唯一摘要精确关联替代）
            if (settings.optBoolean("inferNestedImages", false)) {
                try {
                    List<NestedTarget> targets = collectNestedTargets(g);
                    if (!targets.isEmpty()) {
                        if (chatImgCache == null) {
                            chatImgCache = listChatImgCache(ctx, appUid, filesDir);
                            refChatImg = referencedChatImgNames(ctx, res, snap.plainDir);
                        }
                        int rangeH = Math.max(0, Math.min(72, settings.optInt("inferNestedRangeHours", 0)));
                        phase = "补嵌套转发图片（时间范围 ±" + rangeH + " 小时）";
                        inferNestedImages(ctx, targets, g, mediaDir, appUid, filesDir, chatImgCache, refChatImg, usedInferredCache, ignoredMedia, rangeH * 3600L);
                        phase = "写入归档";
                    }
                } catch (Exception e) { log("嵌套图片推断失败(不影响): " + e.getMessage()); }
            }
            */
            // sort messages by ts, seq, id
            JSONArray sorted = sortMessages(g.getJSONArray("messages"));
            g.put("messages", sorted);
            writeText(new File(groupsDir, gid + ".json"), g.toString());
        }

        // remove old groups not in new parse? keep them. Build index from union.
        JSONObject oldIndex = readJson(new File(profDir, "index.json"));
        JSONArray outSummaries = new JSONArray();
        Set<String> doneG = new HashSet<>();
        for (int i = 0; i < summaries.length(); i++) {
            JSONObject s = summaries.getJSONObject(i); String gid = s.getString("id");
            if (selectedGroups != null && !selectedGroups.contains(gid)) continue;
            JSONObject g = groupMap.get(gid);
            if (g != null) {
                s.put("name", g.optString("name", s.optString("name")));
                JSONArray gm = g.getJSONArray("messages");
                long lts = 0; int imgc = 0;
                for (int k = 0; k < gm.length(); k++) {
                    JSONObject mm = gm.getJSONObject(k);
                    lts = Math.max(lts, mm.optLong("ts", 0));
                    imgc += countImages(mm.optJSONArray("segments"));
                }
                s.put("messageCount", gm.length()); s.put("images", imgc); s.put("lastTs", lts);
                s.put("memberCount", g.optJSONArray("members") == null ? 0 : g.getJSONArray("members").length());
            }
            outSummaries.put(s); doneG.add(gid);
        }
        if (oldIndex != null) {
            JSONArray og = oldIndex.optJSONArray("groups");
            if (og != null) for (int i = 0; i < og.length(); i++) { JSONObject s = og.getJSONObject(i); String oid = s.optString("id"); if (!doneG.contains(oid) && (selectedGroups == null || selectedGroups.contains(oid))) outSummaries.put(s); }
        }
        JSONObject index = new JSONObject();
        index.put("schema", 1); index.put("uin", id.uin); index.put("uid", id.uid);
        index.put("nickname", res.profile.optString("nickname", "")); index.put("avatar", "avatars/" + id.uin + ".jpg");
        index.put("syncedAt", System.currentTimeMillis() / 1000);
        index.put("groups", outSummaries);
        writeText(new File(profDir, "index.json"), index.toString());

        // profiles.json
        boolean found = false;
        JSONArray pa = profiles.optJSONArray("profiles");
        if (pa == null) { pa = new JSONArray(); profiles.put("profiles", pa); }
        for (int i = 0; i < pa.length(); i++) {
            JSONObject p = pa.getJSONObject(i);
            if (id.uin.equals(p.optString("uin"))) { p.put("nickname", index.optString("nickname")); p.put("uid", id.uid); p.put("avatar", "avatars/" + id.uin + ".jpg"); found = true; }
        }
        if (!found) {
            JSONObject p = new JSONObject(); p.put("uin", id.uin); p.put("uid", id.uid);
            p.put("nickname", index.optString("nickname")); p.put("avatar", "avatars/" + id.uin + ".jpg");
            pa.put(p);
        }
        if (profiles.optString("active", "").isEmpty()) profiles.put("active", id.uin);
        writeText(profilesFile(ctx), profiles.toString());

        // also collect forward-only senders so their avatars can be cached
        for (int i = 0; i < res.fullGroups.length(); i++) {
            try { collectSenders(res.fullGroups.getJSONObject(i).getJSONArray("messages"), uins); } catch (Exception ignored) {}
        }
        log("写入归档 JSON 完成 (" + (System.currentTimeMillis() - tWrite0) + "ms)");

        // 8-thread parallel avatar download with live progress (replaces slow sequential loop!)
        long tAv0 = System.currentTimeMillis();
        try {
            File avatars = new File(profDir, "avatars"); avatars.mkdirs();
            List<Object[]> avJobs = new ArrayList<>(); // {url, File, Boolean refresh}
            Set<String> seenAv = new HashSet<>();
            for (String u : uins) {
                if (u == null || u.isEmpty() || !seenAv.add("u:" + u)) continue;
                File df = new File(avatars, u + ".jpg");
                if (df.isFile() && df.length() > 0) continue;
                avJobs.add(new Object[]{"https://q1.qlogo.cn/g?b=qq&nk=" + u + "&s=640", df, Boolean.FALSE});
            }
            avJobs.add(new Object[]{"https://q1.qlogo.cn/g?b=qq&nk=" + id.uin + "&s=640", new File(avatars, id.uin + ".jpg"), Boolean.TRUE});
            for (int i = 0; i < outSummaries.length(); i++) {
                JSONObject s = outSummaries.getJSONObject(i);
                String gid = s.getString("id");
                String ctype = s.optString("chatType", "group");
                if ("c2c".equals(ctype)) {
                    String puin = s.optString("peerUin", "");
                    if (!puin.isEmpty()) avJobs.add(new Object[]{"https://q1.qlogo.cn/g?b=qq&nk=" + puin + "&s=640", new File(avatars, puin + ".jpg"), Boolean.TRUE});
                } else {
                    avJobs.add(new Object[]{"https://p.qlogo.cn/gh/" + gid + "/" + gid + "/640", new File(avatars, "group_" + gid + ".jpg"), Boolean.TRUE});
                }
            }
            final int avTotal = avJobs.size();
            final AtomicInteger avDone = new AtomicInteger(0);
            phase = "下载头像 (0 / " + avTotal + ")";
            ExecutorService avPool = Executors.newFixedThreadPool(Math.min(8, Math.max(2, avTotal)));
            List<Future<?>> futs = new ArrayList<>(avTotal);
            for (final Object[] job : avJobs) {
                futs.add(avPool.submit(() -> {
                    download((String) job[0], (File) job[1], Boolean.TRUE.equals(job[2]));
                    int d = avDone.incrementAndGet();
                    if ((d & 7) == 0 || d == avTotal) phase = "下载头像 (" + d + " / " + avTotal + ")";
                }));
            }
            for (Future<?> f : futs) { try { f.get(); } catch (Exception ignored) {} }
            avPool.shutdownNow();
            log("头像同步完成: " + avTotal + " 项 (" + (System.currentTimeMillis() - tAv0) + "ms)");
        } catch (Exception e) { log("头像下载失败(不影响): " + e.getMessage()); }

        settings.put("lastSyncAt", System.currentTimeMillis() / 1000);
        if (curFp != null && !curFp.isEmpty()) settings.put("lastDbFingerprint", curFp);
        writeText(settingsFile(ctx), settings.toString());
        phase = "";
        log("同步完成");
        } finally {
            deleteTree(sync);
        }
    }


    static void markIgnored(JSONArray messages, Set<String> ignored) throws Exception {
        if (ignored == null || ignored.isEmpty()) return;
        for (int i = 0; i < messages.length(); i++) {
            markIgnoredSegs(messages.getJSONObject(i).optJSONArray("segments"), ignored);
        }
    }
    static void markIgnoredSegs(JSONArray segs, Set<String> ignored) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) || "video".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty() && ignored.contains(md5)) {
                    s.remove("file"); s.remove("thumb");
                    s.put("status", "deleted"); s.put("permanent", true);
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) markIgnoredSegs(items.getJSONObject(j).optJSONArray("segments"), ignored);
            }
        }
    }

    static File findMediaFile(File dir, String md5) {
        File[] fs = dir.listFiles();
        if (fs == null) return null;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.endsWith(".q") || n.endsWith(".tmp")) continue;
            if (n.equals(md5) || n.startsWith(md5 + ".")) return f;
        }
        return null;
    }

    static void collectByMd5(JSONArray segs, Map<String, JSONObject> map) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) || "video".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty() && !"missing".equals(s.optString("status"))) map.putIfAbsent(md5, s);
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) collectByMd5(items.getJSONObject(j).optJSONArray("segments"), map);
            }
        }
    }
    static void fillFromOther(JSONArray segs, Map<String, JSONObject> byMd5) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) || "video".equals(k)) {
                String md5 = s.optString("md5", "");
                JSONObject o = byMd5.get(md5);
                if (o != null) {
                    if (s.optString("file", "").isEmpty() && o.has("file")) s.put("file", o.optString("file"));
                    if (s.optString("thumb", "").isEmpty() && o.has("thumb")) s.put("thumb", o.optString("thumb"));
                    if ("missing".equals(s.optString("status"))) s.put("status", o.optString("status", "missing"));
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) fillFromOther(items.getJSONObject(j).optJSONArray("segments"), byMd5);
            }
        }
    }

    static Map<String, File> indexMedia(File dir) {
        Map<String, File> m = new HashMap<>();
        File[] fs = dir.listFiles();
        if (fs != null) for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.endsWith(".q") || n.endsWith(".tmp")) continue;
            int dot = n.indexOf('.');
            String base = dot > 0 ? n.substring(0, dot) : n;
            m.put(base, f);
        }
        return m;
    }

    static void ensureFiles(JSONArray segs, File mediaDir, Map<String, File> own, List<Map<String, File>> others, Set<String> ignored) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) || "video".equals(k)) {
                String md5 = s.optString("md5", "");
                if (md5.isEmpty()) continue;
                if (ignored != null && ignored.contains(md5)) { s.remove("file"); s.remove("thumb"); s.put("status", "deleted"); s.put("permanent", true); continue; }
                if ("deleted".equals(s.optString("status"))) continue;
                File cur = own.get(md5);
                if (cur == null) {
                    // Promote the highest-quality legacy copy across other accounts into shared mediaDir (O(1) rename, zero duplication!)
                    File bestOf = null; String bestQ = null; int bestRank = -1;
                    for (Map<String, File> om : others) {
                        File of = om.get(md5);
                        if (of == null || !of.isFile()) continue;
                        String oq = ArchiveZip.sidecarValue(of);
                        int r = ArchiveZip.qualityRank(oq);
                        if (bestOf == null || r > bestRank) { bestOf = of; bestQ = oq; bestRank = r; }
                    }
                    if (bestOf != null) {
                        promoteMediaToShared(bestOf, mediaDir, bestQ, true);
                        File dst = new File(mediaDir, bestOf.getName());
                        if (dst.isFile()) { own.put(md5, dst); cur = dst; }
                    }
                }
                if (cur == null) {
                    for (Map<String, File> om : others) {
                        File of = om.get(md5 + "_thumb");
                        if (of != null && of.isFile()) {
                            promoteMediaToShared(of, mediaDir, "thumb", true);
                            File dst = new File(mediaDir, of.getName());
                            if (dst.isFile()) { own.put(md5 + "_thumb", dst); break; }
                        }
                    }
                }
                if (cur != null) {
                    // upgrade from another account's legacy archive if its quality marker is higher (promote, no copy dup)
                    String curQ = ArchiveZip.sidecarValue(cur);
                    if (curQ == null) curQ = s.optString("quality", "");
                    for (Map<String, File> om : others) {
                        File of = om.get(md5);
                        if (of == null || !of.isFile()) continue;
                        String oq = ArchiveZip.sidecarValue(of);
                        if (oq == null || ArchiveZip.qualityRank(oq) <= ArchiveZip.qualityRank(curQ)) continue;
                        promoteMediaToShared(of, mediaDir, oq, true);
                        curQ = oq;
                    }
                    if (curQ != null && !curQ.isEmpty() && ArchiveZip.qualityRank(curQ) > ArchiveZip.qualityRank(s.optString("quality", ""))) {
                        s.put("quality", curQ);
                    }
                    s.put("status", "ok"); s.put("file", "media/" + cur.getName());
                    File th = own.get(md5 + "_thumb");
                    if (th == null) for (Map<String, File> om : others) {
                        File of = om.get(md5 + "_thumb");
                        if (of != null && of.isFile()) {
                            promoteMediaToShared(of, mediaDir, "thumb", true);
                            File dst = new File(mediaDir, of.getName());
                            if (dst.isFile()) { own.put(md5 + "_thumb", dst); th = dst; break; }
                        }
                    }
                    if (th != null) s.put("thumb", "media/" + th.getName());
                } else if (!"deleted".equals(s.optString("status"))) {
                    s.remove("file"); s.remove("thumb"); s.put("status", "missing");
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) ensureFiles(items.getJSONObject(j).optJSONArray("segments"), mediaDir, own, others, ignored);
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.getJSONObject(j);
                    if ("deleted".equals(in.optString("status"))) continue;
                    String md5 = in.optString("md5", "");
                    if (md5.isEmpty()) continue;
                    if (ignored != null && ignored.contains(md5)) { in.remove("file"); in.put("status", "deleted"); in.put("permanent", true); continue; }
                    File cur = own.get(md5);
                    if (cur == null) {
                        for (Map<String, File> om : others) {
                            File of = om.get(md5);
                            if (of != null && of.isFile()) {
                                promoteMediaToShared(of, mediaDir, ArchiveZip.sidecarValue(of), true);
                                File dst = new File(mediaDir, of.getName());
                                if (dst.isFile()) { own.put(md5, dst); cur = dst; break; }
                            }
                        }
                    }
                    if (cur != null) { in.put("status", "ok"); in.put("file", "media/" + cur.getName()); }
                    else if (!"deleted".equals(in.optString("status"))) { in.remove("file"); in.put("status", "missing"); }
                }
            }
        }
    }

    /** Cross-device/cross-account deduplication key: group server seq is global across phones; fallback to local id. */
    static String msgMergeKey(JSONObject m, boolean isC2c) {
        if (!isC2c) {
            long seq = m.optLong("seq", 0);
            if (seq > 0) return "seq:" + seq;
        }
        return "id:" + m.optString("id", "");
    }

    static void crossSync(Context ctx, String myUin, JSONObject g, File mediaDir, Set<String> ignored) throws Exception {
        File vault = vault(ctx);
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs == null) return;
        String gid = g.getString("id");
        boolean isC2c = "c2c".equals(g.optString("chatType", "group"));
        if (isC2c) return; // Private chats are scoped to each account; cross-account merge applies to groups
        List<JSONObject> otherGroups = new ArrayList<>();
        List<Map<String, File>> otherIndexes = new ArrayList<>();
        for (File pd : pdirs) {
            if (!pd.isDirectory() || myUin.equals(pd.getName())) continue;
            JSONObject og = readJson(new File(pd, "groups/" + gid + ".json"));
            if (og == null) continue;
            otherGroups.add(og);
            otherIndexes.add(indexMedia(new File(pd, "media")));
        }
        if (otherGroups.isEmpty()) return;
        JSONArray msgs = g.getJSONArray("messages");
        Map<String, JSONObject> byKey = new LinkedHashMap<>();
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.getJSONObject(i);
            byKey.put(msgMergeKey(m, false), m);
        }
        int added = 0;
        for (JSONObject og : otherGroups) {
            JSONArray omS = og.optJSONArray("members");
            JSONArray myS = g.optJSONArray("members");
            if (omS != null && myS != null) {
                Set<String> have = new HashSet<>();
                for (int i = 0; i < myS.length(); i++) have.add(myS.getJSONObject(i).optString("uin", ""));
                for (int i = 0; i < omS.length(); i++) { JSONObject m = omS.getJSONObject(i); String u = m.optString("uin", ""); if (!u.isEmpty() && !have.contains(u)) { myS.put(m); have.add(u); } }
            }
            JSONArray om = og.optJSONArray("messages");
            if (om != null) for (int i = 0; i < om.length(); i++) {
                JSONObject m = om.getJSONObject(i);
                String key = msgMergeKey(m, false);
                if ("id:".equals(key)) continue;
                JSONObject cur = byKey.get(key);
                if (cur == null) {
                    JSONObject clone = new JSONObject(m.toString());
                    clone.put("cross", true);
                    JSONObject sd = clone.optJSONObject("sender");
                    String suin = sd == null ? "" : sd.optString("uin", "");
                    clone.put("self", !myUin.isEmpty() && myUin.equals(suin));
                    msgs.put(clone); byKey.put(key, clone); added++;
                } else {
                    JSONArray cseg = cur.optJSONArray("segments");
                    JSONArray oseg = m.optJSONArray("segments");
                    if ((cseg == null || cseg.length() == 0) && oseg != null && oseg.length() > 0) {
                        cur.put("segments", new JSONArray(oseg.toString()));
                    } else {
                        Map<String, JSONObject> byMd5 = new HashMap<>();
                        collectByMd5(oseg, byMd5);
                        fillFromOther(cseg, byMd5);
                    }
                    if (!cur.has("reactions") && m.has("reactions")) {
                        JSONArray rx = m.optJSONArray("reactions");
                        if (rx != null && rx.length() > 0) cur.put("reactions", new JSONArray(rx.toString()));
                    }
                }
            }
        }
        Map<String, File> own = indexMedia(mediaDir);
        for (int i = 0; i < msgs.length(); i++) ensureFiles(msgs.getJSONObject(i).optJSONArray("segments"), mediaDir, own, otherIndexes, ignored);
        if (added > 0) log("交叉同步: 从其他账号补充 " + added + " 条消息");
    }

    static final class ReverseItem {
        String md5;
        File file;
        String quality;
        long ts;
    }

    private static String cacheRel(String folder, String md5Case) {
        String fn = CacheName.cacheName(folder, md5Case);
        String sub = fn.length() >= 3 ? fn.substring(fn.length() - 3) : fn;
        return folder + "/" + sub + "/" + fn;
    }

    private static void collectReverseItems(Context ctx, String uin, JSONArray segs, long ts, Map<String, ReverseItem> out) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            if ("image".equals(k) && "ok".equals(s.optString("status"))) {
                String md5 = s.optString("md5", ""); String file = s.optString("file", "");
                if (!md5.isEmpty() && !file.isEmpty()) {
                    File src = resolveMediaFile(ctx, uin, file);
                    if (src != null && src.isFile() && src.length() > 0) {
                        String q = s.optString("quality", "");
                        if (q.isEmpty()) { String sc = ArchiveZip.sidecarValue(src); if (sc != null) q = sc; }
                        if (q.isEmpty()) q = "img";
                        String lowMd5 = md5.toLowerCase(Locale.US);
                        ReverseItem cur = out.get(lowMd5);
                        if (cur == null || ArchiveZip.qualityRank(q) > ArchiveZip.qualityRank(cur.quality)
                                || (ArchiveZip.qualityRank(q) == ArchiveZip.qualityRank(cur.quality) && src.length() > cur.file.length())) {
                            ReverseItem ni = new ReverseItem();
                            ni.md5 = lowMd5; ni.file = src; ni.quality = q; ni.ts = ts;
                            out.put(lowMd5, ni);
                        }
                    }
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) collectReverseItems(ctx, uin, it.optJSONArray("segments"), it.optLong("ts", ts), out);
                }
            }
        }
    }

    /** Fast single-shot scan of NTQQ nt_data/Pic Ori MD5s (returns empty set if this QQ uses chatpic only). */
    private static Set<String> scanNtDataOriMd5s(Context ctx) {
        Set<String> set = new HashSet<>();
        try {
            File scripts = new File(ctx.getFilesDir(), "scripts"); scripts.mkdirs();
            File sh = new File(scripts, "scan_nt_ori.sh");
            String script = "#!/system/bin/sh\n"
                    + "M=" + shEscape(QQ_MEDIA) + "\n"
                    + "[ -d \"$M\" ] || M='/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ'\n"
                    + "for d in \"$M\"/nt_qq_*/nt_data/Pic/*/Ori \"$M\"/*/nt_data/Pic/*/Ori; do\n"
                    + "  [ -d \"$d\" ] && ls -1 \"$d\" 2>/dev/null\n"
                    + "done\n";
            writeText(sh, script);
            String out = runRoot(sh.getAbsolutePath(), ctx.getFilesDir());
            Pattern md5Re = Pattern.compile("([0-9a-fA-F]{32})");
            for (String ln : out.split("\n")) {
                Matcher m = md5Re.matcher(ln);
                if (m.find()) set.add(m.group(1).toLowerCase(Locale.US));
            }
        } catch (Exception ignored) {}
        return set;
    }

    /** Async "补回 QQ 缓存" task with live progress & full lowercase/uppercase/nt_data dedup check. */
    static boolean startReverseFillTask(Context ctx) {
        if (TASK_RUNNING.get()) return false;
        final Context app = ctx.getApplicationContext();
        beginTask("reverse", "补回 QQ 缓存", "正在扫描本地归档媒体…");
        Thread t = new Thread(() -> {
            try {
                String summary = reverseFillWithProgress(app, SyncEngine::updateTask);
                endTask(app, summary, null);
            } catch (Throwable e) {
                String err = e.getMessage() == null ? e.toString() : e.getMessage();
                endTask(app, "", "补回缓存失败: " + err);
            }
        }, "qqv-reverse");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static String reverseFillWithProgress(Context ctx, ProgressCb cb) throws Exception {
        File vault = vault(ctx);
        File[] pdirs = new File(vault, "profiles").listFiles();
        Map<String, ReverseItem> items = new LinkedHashMap<>();
        if (pdirs != null) for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            String uin = pd.getName();
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                if (msgs == null) continue;
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m != null) collectReverseItems(ctx, uin, m.optJSONArray("segments"), m.optLong("ts", 0), items);
                }
            }
        }
        int total = items.size();
        if (total == 0) {
            if (cb != null) cb.onProgress("没有可补回的图片", 0, 0, 0);
            return "没有可补回的归档图片";
        }
        if (cb != null) cb.onProgress("正在检查 QQ 原有缓存索引…", 0, total, 0);
        Set<String> ntOriMd5s = scanNtDataOriMd5s(ctx);

        StringBuilder sb = new StringBuilder(Math.max(8192, total * 220));
        sb.append("#!/system/bin/sh\n");
        sb.append("M='/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic'\n");
        sb.append("[ -d \"$M\" ] || M='/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic'\n");
        sb.append("[ -d \"$M\" ] || { echo 'NO_CHATPIC'; exit 0; }\n");
        sb.append("U=$(stat -c %u:%g \"$M\" 2>/dev/null)\n");
        sb.append("DONE=0; ADD=0; SKIP=0; BYTES=0\n");
        sb.append("add_one() {\n");
        sb.append("  q=\"$1\"; dest=\"$2\"; src=\"$3\"; ts=\"$4\"; rL=\"$5\"; rU=\"$6\"; iL=\"$7\"; iU=\"$8\"; tL=\"$9\"; shift 9; tU=\"$1\"\n");
        sb.append("  DONE=$((DONE + 1))\n");
        sb.append("  exists=0\n");
        sb.append("  case \"$q\" in\n");
        sb.append("    raw) [ -s \"$M/$rL\" ] || [ -s \"$M/$rU\" ] && exists=1 ;;\n");
        sb.append("    img) [ -s \"$M/$rL\" ] || [ -s \"$M/$rU\" ] || [ -s \"$M/$iL\" ] || [ -s \"$M/$iU\" ] && exists=1 ;;\n");
        sb.append("    *)   [ -s \"$M/$rL\" ] || [ -s \"$M/$rU\" ] || [ -s \"$M/$iL\" ] || [ -s \"$M/$iU\" ] || [ -s \"$M/$tL\" ] || [ -s \"$M/$tU\" ] && exists=1 ;;\n");
        sb.append("  esac\n");
        sb.append("  if [ \"$exists\" = \"1\" ]; then\n");
        sb.append("    SKIP=$((SKIP + 1))\n");
        sb.append("  else\n");
        sb.append("    full=\"$M/$dest\"\n");
        sb.append("    mkdir -p \"$(dirname \"$full\")\"\n");
        sb.append("    if cp -f -- \"$src\" \"$full.tmp\" 2>/dev/null && mv -f -- \"$full.tmp\" \"$full\"; then\n");
        sb.append("      [ -n \"$U\" ] && chown $U \"$full\" 2>/dev/null\n");
        sb.append("      chmod 660 \"$full\" 2>/dev/null\n");
        sb.append("      [ -n \"$ts\" ] && touch -d @$ts \"$full\" 2>/dev/null\n");
        sb.append("      sz=$(stat -c %s \"$full\" 2>/dev/null || echo 0)\n");
        sb.append("      ADD=$((ADD + 1)); BYTES=$((BYTES + sz))\n");
        sb.append("    fi\n");
        sb.append("  fi\n");
        sb.append("  if [ $((DONE % 20)) -eq 0 ]; then printf 'P|%d|%d|%d|%d\\n' \"$DONE\" \"$ADD\" \"$SKIP\" \"$BYTES\"; fi\n");
        sb.append("}\n");

        int preSkipped = 0;
        int queued = 0;
        for (ReverseItem it : items.values()) {
            if (ntOriMd5s.contains(it.md5)) { preSkipped++; continue; }
            String up = it.md5.toUpperCase(Locale.US);
            String low = it.md5;
            String q = "thumb".equals(it.quality) ? "thumb" : ("raw".equals(it.quality) ? "raw" : "img");
            String folder = "thumb".equals(q) ? "chatthumb" : ("raw".equals(q) ? "chatraw" : "chatimg");
            String rL = cacheRel("chatraw", low), rU = cacheRel("chatraw", up);
            String iL = cacheRel("chatimg", low), iU = cacheRel("chatimg", up);
            String tL = cacheRel("chatthumb", low), tU = cacheRel("chatthumb", up);
            String dest = cacheRel(folder, up);
            sb.append("add_one ").append(q).append(' ')
              .append(shEscape(dest)).append(' ')
              .append(shEscape(it.file.getAbsolutePath())).append(' ')
              .append(it.ts > 0 ? String.valueOf(it.ts) : "''").append(' ')
              .append(shEscape(rL)).append(' ').append(shEscape(rU)).append(' ')
              .append(shEscape(iL)).append(' ').append(shEscape(iU)).append(' ')
              .append(shEscape(tL)).append(' ').append(shEscape(tU)).append('\n');
            queued++;
        }
        sb.append("printf 'RF_DONE|%d|%d|%d|%d\\n' \"$DONE\" \"$ADD\" \"$SKIP\" \"$BYTES\"\n");

        if (queued == 0) {
            if (cb != null) cb.onProgress("QQ 缓存已完整，无需补回", total, total, 0);
            return "QQ 已有全部 " + preSkipped + " 张原图，无需补回";
        }

        File scripts = new File(ctx.getFilesDir(), "scripts"); scripts.mkdirs();
        File script = new File(scripts, "reverse_cache.sh");
        writeText(script, sb.toString());
        if (cb != null) cb.onProgress("正在检查并补回缺失缓存…", preSkipped, total, 0);

        int added = 0, skipped = preSkipped;
        long bytes = 0;
        boolean noChatpic = false;
        java.lang.Process p = startRootCmd("sh " + shEscape(script.getAbsolutePath()));
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 16384)) {
            String line;
            while ((line = br.readLine()) != null) {
                if ("NO_CHATPIC".equals(line.trim())) { noChatpic = true; continue; }
                if (line.startsWith("P|") || line.startsWith("RF_DONE|")) {
                    String[] parts = line.split("\\|");
                    if (parts.length >= 5) {
                        int d = 0;
                        try { d = Integer.parseInt(parts[1]); } catch (Exception ignored) {}
                        try { added = Integer.parseInt(parts[2]); } catch (Exception ignored) {}
                        try { skipped = preSkipped + Integer.parseInt(parts[3]); } catch (Exception ignored) {}
                        try { bytes = Long.parseLong(parts[4]); } catch (Exception ignored) {}
                        if (cb != null) cb.onProgress("正在补回缺失缓存（新增 " + added + " · 跳过已有 " + skipped + "）", preSkipped + d, total, bytes);
                    }
                }
            }
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
        p.waitFor();
        if (noChatpic) throw new RuntimeException("找不到 QQ 的 chatpic 目录");
        return "补回完成：新增 " + added + " 个缺失缓存（跳过 QQ 已有 " + skipped + " 个）" + (bytes > 0 ? "，写入 " + fmtSize(bytes) : "");
    }

    /** Async precision cleanup for duplicate uppercase reverse-filled QQ chatpic files (preserves all restored unique images!). */
    static boolean startDedupQqCacheTask(Context ctx) {
        if (TASK_RUNNING.get()) return false;
        final Context app = ctx.getApplicationContext();
        beginTask("dedup_qq", "精准清理 QQ 重复反补缓存", "正在收集归档图片指纹…");
        Thread t = new Thread(() -> {
            try {
                String summary = dedupQqCacheWithProgress(app, SyncEngine::updateTask);
                endTask(app, summary, null);
            } catch (Throwable e) {
                String err = e.getMessage() == null ? e.toString() : e.getMessage();
                endTask(app, "", "清理重复反补缓存失败: " + err);
            }
        }, "qqv-dedup-qq");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static void collectAllImageMd5s(JSONArray segs, Set<String> out) {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            if ("image".equals(k)) {
                String m = s.optString("md5", "");
                if (m.length() == 32) out.add(m.toLowerCase(Locale.US));
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) collectAllImageMd5s(it.optJSONArray("segments"), out);
                }
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.optJSONObject(j);
                    if (in != null) {
                        String m = in.optString("md5", "");
                        if (m.length() == 32) out.add(m.toLowerCase(Locale.US));
                    }
                }
            }
        }
    }

    private static void collectDirMd5s(File dir, Set<String> out) {
        if (dir == null || !dir.isDirectory()) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (!f.isFile()) continue;
            String n = f.getName();
            if (n.endsWith(".q") || n.endsWith(".tmp")) continue;
            int dot = n.indexOf('.');
            String base = dot > 0 ? n.substring(0, dot) : n;
            if (base.length() == 32 && base.matches("[0-9a-fA-F]{32}")) out.add(base.toLowerCase(Locale.US));
        }
    }

    static String dedupQqCacheWithProgress(Context ctx, ProgressCb cb) throws Exception {
        File vault = vault(ctx);
        Set<String> md5s = new LinkedHashSet<>();
        collectDirMd5s(sharedMediaDir(ctx), md5s);
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs != null) for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            collectDirMd5s(new File(pd, "media"), md5s);
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs != null) for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                if (msgs != null) for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.optJSONObject(i);
                    if (m != null) collectAllImageMd5s(m.optJSONArray("segments"), md5s);
                }
            }
        }
        int total = md5s.size();
        if (total == 0) {
            if (cb != null) cb.onProgress("归档中无图片记录", 0, 0, 0);
            return "归档中暂无图片指纹可核对";
        }
        if (cb != null) cb.onProgress("正在扫描 QQ 原图目录…", 0, total, 0);
        Set<String> ntOriMd5s = scanNtDataOriMd5s(ctx);

        StringBuilder sb = new StringBuilder(Math.max(8192, total * 200));
        sb.append("#!/system/bin/sh\n");
        sb.append("M='/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic'\n");
        sb.append("[ -d \"$M\" ] || M='/sdcard/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic'\n");
        sb.append("[ -d \"$M\" ] || { echo 'NO_CHATPIC'; exit 0; }\n");
        sb.append("DONE=0; REM=0; FREED=0\n");
        sb.append("rm_one() {\n");
        sb.append("  p=\"$M/$1\"\n");
        sb.append("  if [ -f \"$p\" ]; then\n");
        sb.append("    sz=$(stat -c %s \"$p\" 2>/dev/null || echo 0)\n");
        sb.append("    if rm -f -- \"$p\" 2>/dev/null; then REM=$((REM + 1)); FREED=$((FREED + sz)); fi\n");
        sb.append("  fi\n");
        sb.append("}\n");
        sb.append("dedup_one() {\n");
        sb.append("  ori=\"$1\"; rL=\"$2\"; rU=\"$3\"; iL=\"$4\"; iU=\"$5\"; tL=\"$6\"; tU=\"$7\"\n");
        sb.append("  DONE=$((DONE + 1))\n");
        sb.append("  if [ \"$ori\" = \"1\" ]; then\n");
        sb.append("    rm_one \"$rU\"; rm_one \"$iU\"; rm_one \"$tU\"\n");
        sb.append("  else\n");
        sb.append("    [ -s \"$M/$rL\" ] && [ -f \"$M/$rU\" ] && rm_one \"$rU\"\n");
        sb.append("    [ -s \"$M/$iL\" ] && [ -f \"$M/$iU\" ] && rm_one \"$iU\"\n");
        sb.append("    [ -s \"$M/$tL\" ] && [ -f \"$M/$tU\" ] && rm_one \"$tU\"\n");
        sb.append("    if [ -s \"$M/$rU\" ] && [ -s \"$M/$iL\" ]; then\n");
        sb.append("      s1=$(stat -c %s \"$M/$rU\" 2>/dev/null || echo 0)\n");
        sb.append("      s2=$(stat -c %s \"$M/$iL\" 2>/dev/null || echo 0)\n");
        sb.append("      [ \"$s1\" -le \"$s2\" ] && rm_one \"$rU\"\n");
        sb.append("    fi\n");
        sb.append("    if [ -s \"$M/$rU\" ] && [ -s \"$M/$iU\" ]; then\n");
        sb.append("      s1=$(stat -c %s \"$M/$rU\" 2>/dev/null || echo 0)\n");
        sb.append("      s2=$(stat -c %s \"$M/$iU\" 2>/dev/null || echo 0)\n");
        sb.append("      if [ \"$s1\" -le \"$s2\" ]; then rm_one \"$rU\"; else rm_one \"$iU\"; fi\n");
        sb.append("    fi\n");
        sb.append("    if [ -s \"$M/$rL\" ] || [ -s \"$M/$rU\" ]; then\n");
        sb.append("      [ -f \"$M/$iU\" ] && rm_one \"$iU\"\n");
        sb.append("    fi\n");
        sb.append("    if [ -s \"$M/$rL\" ] || [ -s \"$M/$rU\" ] || [ -s \"$M/$iL\" ] || [ -s \"$M/$iU\" ]; then\n");
        sb.append("      [ -f \"$M/$tU\" ] && rm_one \"$tU\"\n");
        sb.append("    fi\n");
        sb.append("  fi\n");
        sb.append("  if [ $((DONE % 32)) -eq 0 ]; then printf 'P|%d|%d|%d\\n' \"$DONE\" \"$REM\" \"$FREED\"; fi\n");
        sb.append("}\n");

        for (String low : md5s) {
            String up = low.toUpperCase(Locale.US);
            String ori = ntOriMd5s.contains(low) ? "1" : "0";
            sb.append("dedup_one ").append(ori).append(' ')
              .append(shEscape(cacheRel("chatraw", low))).append(' ').append(shEscape(cacheRel("chatraw", up))).append(' ')
              .append(shEscape(cacheRel("chatimg", low))).append(' ').append(shEscape(cacheRel("chatimg", up))).append(' ')
              .append(shEscape(cacheRel("chatthumb", low))).append(' ').append(shEscape(cacheRel("chatthumb", up))).append('\n');
        }
        sb.append("printf 'DEDUP_DONE|%d|%d|%d\\n' \"$DONE\" \"$REM\" \"$FREED\"\n");

        File scripts = new File(ctx.getFilesDir(), "scripts"); scripts.mkdirs();
        File script = new File(scripts, "dedup_qq_cache.sh");
        writeText(script, sb.toString());
        if (cb != null) cb.onProgress("正在核对并清理 QQ 重复反补缓存…", 0, total, 0);

        int removed = 0;
        long freed = 0;
        boolean noChatpic = false;
        java.lang.Process p = startRootCmd("sh " + shEscape(script.getAbsolutePath()));
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 16384)) {
            String line;
            while ((line = br.readLine()) != null) {
                if ("NO_CHATPIC".equals(line.trim())) { noChatpic = true; continue; }
                if (line.startsWith("P|") || line.startsWith("DEDUP_DONE|")) {
                    String[] parts = line.split("\\|");
                    if (parts.length >= 4) {
                        int d = 0;
                        try { d = Integer.parseInt(parts[1]); } catch (Exception ignored) {}
                        try { removed = Integer.parseInt(parts[2]); } catch (Exception ignored) {}
                        try { freed = Long.parseLong(parts[3]); } catch (Exception ignored) {}
                        if (cb != null) cb.onProgress("正在清理重复反补缓存（已删 " + removed + " 个）", d, total, freed);
                    }
                }
            }
        } finally {
            try { p.destroy(); } catch (Exception ignored) {}
        }
        p.waitFor();
        if (noChatpic) throw new RuntimeException("找不到 QQ 的 chatpic 目录");
        if (removed == 0) return "未发现重复的反补缓存文件";
        return "精准清理完成：删除 " + removed + " 个重复反补缓存，为 QQ 释放 " + fmtSize(freed);
    }

    /** Run cross-account filling over every archived group (used after importing an archive). */
    static int crossSyncAfterImport(Context ctx) throws Exception {
        JSONObject settings = ensureSettings(ctx);
        if (!settings.optBoolean("experimentalCrossSync", true)) return 0;
        Set<String> ignored = new HashSet<>();
        JSONArray iga = settings.optJSONArray("ignoredMedia");
        if (iga != null) for (int i = 0; i < iga.length(); i++) ignored.add(iga.optString(i));
        File vault = vault(ctx);
        File mediaDir = sharedMediaDir(ctx); mediaDir.mkdirs();
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs == null) return 0;
        int n = 0;
        for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            String uin = pd.getName();
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            File idxF = new File(pd, "index.json");
            JSONObject idx = readJson(idxF);
            boolean idxChanged = false;
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                String gid = g.optString("id", gf.getName().substring(0, gf.getName().length() - 5));
                crossSync(ctx, uin, g, mediaDir, ignored);
                JSONArray msgs = g.optJSONArray("messages");
                g.put("messages", sortMessages(msgs));
                writeText(gf, g.toString());
                n++;
                if (idx != null) {
                    JSONArray gl = idx.optJSONArray("groups");
                    if (gl != null) for (int i = 0; i < gl.length(); i++) {
                        JSONObject sum = gl.getJSONObject(i);
                        if (gid.equals(sum.optString("id"))) {
                            JSONArray mm = g.optJSONArray("messages");
                            int im = 0; long last = 0;
                            if (mm != null) for (int j = 0; j < mm.length(); j++) {
                                JSONObject m = mm.getJSONObject(j);
                                last = Math.max(last, m.optLong("ts", 0));
                                im += countImages(m.optJSONArray("segments"));
                            }
                            sum.put("messageCount", mm == null ? 0 : mm.length());
                            sum.put("images", im);
                            sum.put("lastTs", last);
                            JSONArray mems = g.optJSONArray("members");
                            sum.put("memberCount", mems == null ? 0 : mems.length());
                            idxChanged = true;
                            break;
                        }
                    }
                }
            }
            if (idx != null && idxChanged) writeText(idxF, idx.toString());
        }
        return n;
    }

    static boolean debugEnabled(Context ctx) {
        try { JSONObject s = readJson(settingsFile(ctx)); return s != null && s.optBoolean("debugLog", false); } catch (Exception e) { return false; }
    }

    static void appendDebugLog(Context ctx, String relPath, String text) throws Exception {
        File f = new File(vault(ctx), relPath);
        File p = f.getParentFile(); if (p != null) p.mkdirs();
        String old = f.isFile() ? new String(SqlCipherDecrypt.readAll(f), StandardCharsets.UTF_8) : "";
        String all = old + text;
        if (all.length() > 300000) all = all.substring(all.length() - 300000);
        writeText(f, all);
    }

    static final class CacheFile { long mtime; long size; String path; String name; }
    static final class NestedTarget { JSONObject seg; long ts; long topTs; }

    static List<NestedTarget> collectNestedTargets(JSONObject g) throws Exception {
        List<NestedTarget> out = new ArrayList<>();
        JSONArray msgs = g.optJSONArray("messages");
        if (msgs == null) return out;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.getJSONObject(i);
            long ts = m.optLong("ts", 0);
            findNested(m.optJSONArray("segments"), ts, ts, out, false);
        }
        return out;
    }

    static void findNested(JSONArray segs, long itemTs, long topTs, List<NestedTarget> out, boolean inside) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            if (!"forward".equals(s.optString("k"))) continue;
            JSONArray items = s.optJSONArray("items");
            if (items == null || items.length() == 0) {
                if (inside) { NestedTarget t = new NestedTarget(); t.seg = s; t.ts = itemTs; t.topTs = topTs; out.add(t); }
            } else {
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.getJSONObject(j);
                    findNested(it.optJSONArray("segments"), it.optLong("ts", itemTs), topTs, out, true);
                }
            }
        }
    }

    static List<CacheFile> listChatImgCache(Context ctx, int appUid, File filesDir) throws Exception {
        List<CacheFile> out = new ArrayList<>();
        File script = new File(filesDir, "scripts/list_chatimg.sh");
        String sh = "#!/system/bin/sh\n"
                + "M=/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic/chatimg\n"
                + "[ -d \"$M\" ] || { echo LIST_EMPTY; exit 0; }\n"
                + "find \"$M\" -type f -exec stat -c '%Y|%s|%n' {} + 2>/dev/null\n"
                + "echo LIST_DONE\n";
        writeText(script, sh);
        String outS = runRoot(script.getAbsolutePath(), filesDir);
        for (String line : outS.split("\n")) {
            line = line.trim();
            int a = line.indexOf('|'); int b = line.indexOf('|', a + 1);
            if (a <= 0 || b <= a) continue;
            try {
                CacheFile cf = new CacheFile();
                cf.mtime = Long.parseLong(line.substring(0, a));
                cf.size = Long.parseLong(line.substring(a + 1, b));
                cf.path = line.substring(b + 1);
                cf.name = cf.path.substring(cf.path.lastIndexOf('/') + 1);
                out.add(cf);
            } catch (Exception ignored2) {}
        }
        return out;
    }

    static Set<String> referencedChatImgNames(Context ctx, QqParser.Result res, File plainDir) throws Exception {
        Set<String> names = new HashSet<>();
        for (QqParser.MediaRef r : res.media.values()) {
            if (!r.video && r.md5 != null && !r.md5.isEmpty()) names.add(CacheName.cacheName("chatimg", r.md5.toUpperCase()));
        }
        try {
            for (String md5 : QqParser.collectAllReferencedImageMd5s(plainDir)) names.add(CacheName.cacheName("chatimg", md5.toUpperCase()));
        } catch (Exception ignored) {}
        File[] pdirs = new File(vault(ctx), "profiles").listFiles();
        if (pdirs != null) for (File pd : pdirs) {
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                if (msgs == null) continue;
                for (int i = 0; i < msgs.length(); i++) collectRefNames(msgs.getJSONObject(i).optJSONArray("segments"), names);
            }
        }
        return names;
    }

    static void collectRefNames(JSONArray segs, Set<String> names) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty()) names.add(CacheName.cacheName("chatimg", md5.toUpperCase()));
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) collectRefNames(items.getJSONObject(j).optJSONArray("segments"), names);
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.getJSONObject(j);
                    String sc = in.optString("srcCache", "");
                    if (!sc.isEmpty()) names.add(sc);
                    String md5 = in.optString("md5", "");
                    if (!md5.isEmpty()) names.add(CacheName.cacheName("chatimg", md5.toUpperCase()));
                }
            }
        }
    }

    static void inferNestedImages(Context ctx, List<NestedTarget> targets, JSONObject g, File mediaDir, int appUid, File filesDir, List<CacheFile> cache, Set<String> refNames, Set<String> usedCache, Set<String> ignored, long rangeSec) throws Exception {
        if (targets.isEmpty() || cache.isEmpty()) return;
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("V=").append(shEscape(mediaDir.getAbsolutePath())).append("\n");
        sb.append("cpin() { src=\"$1\"; ti=\"$2\"; tt=\"$3\"; nm=\"$4\"; md5=$(md5sum \"$src\" 2>/dev/null | cut -d' ' -f1); [ -n \"$md5\" ] || return; cp -f \"$src\" \"$V/$md5.infer\" 2>/dev/null && chown ").append(appUid).append(":").append(appUid).append(" \"$V/$md5.infer\" 2>/dev/null; chmod 644 \"$V/$md5.infer\" 2>/dev/null; echo \"INF|$ti|$md5|$tt|$nm\"; }\n");
        int total = 0;
        int available = 0;
        for (CacheFile cf : cache) if (!usedCache.contains(cf.name) && !refNames.contains(cf.name)) available++;
        for (int ti = 0; ti < targets.size(); ti++) {
            NestedTarget t = targets.get(ti);
            if (t.ts <= 0 && t.topTs <= 0) continue;
            for (CacheFile cf : cache) {
                if (usedCache.contains(cf.name) || refNames.contains(cf.name)) continue;
                boolean hit = (t.ts > 0 && Math.abs(cf.mtime - t.ts) <= rangeSec) || (t.topTs > 0 && Math.abs(cf.mtime - t.topTs) <= rangeSec);
                if (!hit) continue;
                usedCache.add(cf.name);
                sb.append("cpin ").append(shEscape(cf.path)).append(" ").append(ti).append(" ").append(cf.mtime).append(" ").append(shEscape(cf.name)).append("\n");
                total++;
            }
        }
        sb.append("echo INFER_DONE\n");
        if (total == 0) { log("嵌套推断: 时间范围 ±" + (rangeSec / 3600) + " 小时，未引用 chatimg 可用 " + available + " 张，未匹配到缓存图"); return; }
        log("嵌套推断: 时间范围 ±" + (rangeSec / 3600) + " 小时，未引用 chatimg 可用 " + available + " 张，候选 " + total + " 张");
        File script = new File(filesDir, "scripts/infer_nested.sh");
        writeText(script, sb.toString());
        String out = runRoot(script.getAbsolutePath(), filesDir);
        for (String line : out.split("\n")) {
            line = line.trim();
            if (!line.startsWith("INF|")) continue;
            String[] p = line.split("\\|", 5);
            if (p.length < 5) continue;
            int ti; long mtime; String md5, name;
            try { ti = Integer.parseInt(p[1]); md5 = p[2]; mtime = Long.parseLong(p[3]); name = p[4]; } catch (Exception e) { continue; }
            if (ti < 0 || ti >= targets.size()) continue;
            File temp = new File(mediaDir, md5 + ".infer");
            if (!temp.exists()) continue;
            String ext = detectImageExt(temp);
            File dst = new File(mediaDir, md5 + "." + ext);
            if (ignored.contains(md5)) { temp.delete(); refNames.add(name); continue; }
            if (!dst.exists()) { if (!temp.renameTo(dst)) { temp.delete(); continue; } } else { temp.delete(); }
            JSONObject inf = new JSONObject();
            inf.put("k", "image"); inf.put("md5", md5); inf.put("name", dst.getName());
            inf.put("status", "ok"); inf.put("file", "media/" + dst.getName());
            inf.put("inferred", true); inf.put("srcCache", name); inf.put("ts", mtime);
            inf.put("caption", "嵌套转发推断 · " + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(new java.util.Date(mtime * 1000)));
            NestedTarget t = targets.get(ti);
            JSONArray arr = t.seg.optJSONArray("inferred");
            if (arr == null) { arr = new JSONArray(); t.seg.put("inferred", arr); }
            boolean dup = false;
            for (int i = 0; i < arr.length(); i++) if (name.equals(arr.getJSONObject(i).optString("srcCache"))) dup = true;
            if (!dup) arr.put(inf);
            refNames.add(name);
            log("嵌套推断(时间范围 ±" + (rangeSec / 3600) + "h): " + t.seg.optString("title", "") + " + " + dst.getName());
        }
    }

    static String detectImageExt(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[12]; int n = in.read(b);
            if (n >= 8 && (b[0] & 0xff) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return "png";
            if (n >= 3 && (b[0] & 0xff) == 0xFF && (b[1] & 0xff) == 0xD8) return "jpg";
            if (n >= 4 && b[0] == 'G' && b[1] == 'I' && b[2] == 'F') return "gif";
            if (n >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F') return "webp";
        } catch (Exception ignored2) {}
        return "jpg";
    }

    /** Detect QQ UINs currently present on this device (files/uid via root + settings.selectedGroups). */
    private static Set<String> detectLocalUins(Context ctx) {
        Set<String> local = new HashSet<>();
        try {
            JSONObject st = readJson(settingsFile(ctx));
            JSONObject sg = st == null ? null : st.optJSONObject("selectedGroups");
            if (sg != null) {
                Iterator<String> it = sg.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    if (k != null && !k.isEmpty()) local.add(k);
                }
            }
        } catch (Exception ignored) {}
        try {
            File scripts = new File(ctx.getFilesDir(), "scripts"); scripts.mkdirs();
            File sh = new File(scripts, "probe_local_uins.sh");
            writeText(sh, "#!/system/bin/sh\n[ -d " + shEscape(QQ_UID) + " ] && ls -1A " + shEscape(QQ_UID) + " 2>/dev/null\n");
            String out = runRoot(sh.getAbsolutePath(), ctx.getFilesDir());
            for (String ln : out.split("\n")) {
                int i = ln.indexOf("###");
                if (i > 0) {
                    String u = ln.substring(0, i).trim();
                    if (u.matches("[0-9]{5,12}")) local.add(u);
                }
            }
        } catch (Exception ignored) {}
        return local;
    }

    /** Async vault cleanup: strip old inferred images, merge & remove duplicate non-local groups, consolidate shared media pool, and remove orphans. */
    static boolean startCleanupTask(Context ctx) {
        if (TASK_RUNNING.get()) return false;
        final Context app = ctx.getApplicationContext();
        beginTask("cleanup", "清理重复归档与残留文件", "正在识别本机账号与归档结构…");
        Thread t = new Thread(() -> {
            try {
                String summary = cleanupVaultWithProgress(app, SyncEngine::updateTask);
                endTask(app, summary, null);
            } catch (Throwable e) {
                String err = e.getMessage() == null ? e.toString() : e.getMessage();
                endTask(app, "", "清理失败: " + err);
            }
        }, "qqv-cleanup");
        t.setDaemon(true);
        t.start();
        return true;
    }

    static String cleanupVaultWithProgress(Context ctx, ProgressCb cb) throws Exception {
        File vault = vault(ctx);
        File sharedDir = sharedMediaDir(ctx); sharedDir.mkdirs();
        File[] rawPdirs = new File(vault, "profiles").listFiles();
        List<File> pdirs = new ArrayList<>();
        if (rawPdirs != null) for (File d : rawPdirs) if (d.isDirectory()) pdirs.add(d);
        if (pdirs.isEmpty()) return "暂无可清理的归档数据";

        if (cb != null) cb.onProgress("正在检测本机 QQ 账号优先级…", 0, 0, 0);
        Set<String> localUins = detectLocalUins(ctx);
        JSONObject profilesJson = readJson(profilesFile(ctx));
        String activeUin = profilesJson == null ? "" : profilesJson.optString("active", "");

        // Precompute message counts & syncedAt per profile for deterministic priority sorting:
        // 1. Local phone QQ accounts first; 2. Active account; 3. More archived messages; 4. Newer syncedAt.
        Map<String, Integer> profMsgCounts = new HashMap<>();
        Map<String, Long> profSyncedAt = new HashMap<>();
        for (File pd : pdirs) {
            String uin = pd.getName();
            JSONObject idx = readJson(new File(pd, "index.json"));
            int mc = 0;
            if (idx != null) {
                profSyncedAt.put(uin, idx.optLong("syncedAt", 0));
                JSONArray gs = idx.optJSONArray("groups");
                if (gs != null) for (int i = 0; i < gs.length(); i++) mc += gs.optJSONObject(i) == null ? 0 : gs.optJSONObject(i).optInt("messageCount", 0);
            }
            profMsgCounts.put(uin, mc);
        }
        Collections.sort(pdirs, (a, b) -> {
            String ua = a.getName(), ub = b.getName();
            boolean la = localUins.contains(ua), lb = localUins.contains(ub);
            if (la != lb) return la ? -1 : 1;
            boolean aa = ua.equals(activeUin), ab = ub.equals(activeUin);
            if (aa != ab) return aa ? -1 : 1;
            int ma = profMsgCounts.getOrDefault(ua, 0), mb = profMsgCounts.getOrDefault(ub, 0);
            if (ma != mb) return Integer.compare(mb, ma);
            return Long.compare(profSyncedAt.getOrDefault(ub, 0L), profSyncedAt.getOrDefault(ua, 0L));
        });

        int removedInferred = 0;
        int mergedDupGroups = 0;
        int removedDupProfiles = 0;
        int dedupMediaFiles = 0;
        int orphanFiles = 0;
        long freedBytes = 0;

        // Phase 1: strip legacy inferred arrays across all profiles
        if (cb != null) cb.onProgress("正在清理旧推断图标记…", 0, pdirs.size(), 0);
        for (int pi = 0; pi < pdirs.size(); pi++) {
            File pd = pdirs.get(pi);
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs != null) for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                Set<String> removedFiles = new HashSet<>();
                final int[] entries = new int[]{0};
                boolean changed = false;
                if (msgs != null) for (int i = 0; i < msgs.length(); i++) {
                    if (stripInferredFromSegs(msgs.getJSONObject(i).optJSONArray("segments"), removedFiles, entries)) changed = true;
                }
                if (changed) writeText(gf, g.toString());
                removedInferred += entries[0];
            }
            if (cb != null) cb.onProgress("正在清理旧推断图标记…", pi + 1, pdirs.size(), 0);
        }

        // Phase 2: consolidate & deduplicate all legacy profiles/*/media/ into shared vault/media/ (highest-priority profile first!)
        List<File> legacyFiles = new ArrayList<>();
        for (File pd : pdirs) {
            File[] mfs = new File(pd, "media").listFiles();
            if (mfs != null) for (File f : mfs) {
                if (f.isFile() && !f.getName().endsWith(".q") && !f.getName().endsWith(".tmp")) legacyFiles.add(f);
            }
        }
        int totalLegacy = legacyFiles.size();
        if (totalLegacy > 0) {
            if (cb != null) cb.onProgress("正在去重并合并共享媒体库…", 0, totalLegacy, 0);
            for (int i = 0; i < totalLegacy; i++) {
                File f = legacyFiles.get(i);
                long freed = promoteMediaToShared(f, sharedDir, ArchiveZip.sidecarValue(f), false);
                if (freed > 0) { dedupMediaFiles++; freedBytes += freed; }
                if (cb != null && ((i + 1) == totalLegacy || ((i + 1) & 31) == 0)) {
                    cb.onProgress("正在去重并合并共享媒体库（已省 " + fmtSize(freedBytes) + "）", i + 1, totalLegacy, freedBytes);
                }
            }
            for (File pd : pdirs) {
                File md = new File(pd, "media");
                File[] rem = md.listFiles();
                if (rem != null) for (File f : rem) {
                    if (f.getName().endsWith(".q") || f.getName().endsWith(".tmp")) f.delete();
                }
            }
        }

        // Phase 3: merge & drop duplicate same-group JSONs belonging to lower-priority non-local imported profiles
        if (cb != null) cb.onProgress("正在合并重复群聊归档…", 0, pdirs.size(), freedBytes);
        JSONObject settings = ensureSettings(ctx);
        Set<String> ignored = new HashSet<>();
        JSONArray iga = settings.optJSONArray("ignoredMedia");
        if (iga != null) for (int i = 0; i < iga.length(); i++) ignored.add(iga.optString(i));

        // Map gid -> canonical highest-priority profile dir
        Map<String, File> canonicalOwner = new LinkedHashMap<>();
        Set<String> removedProfileUins = new HashSet<>();
        for (File pd : pdirs) {
            String uin = pd.getName();
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            List<String> droppedGids = new ArrayList<>();
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                if ("c2c".equals(g.optString("chatType", "group"))) continue;
                String gid = g.optString("id", gf.getName().substring(0, gf.getName().length() - 5));
                File ownerDir = canonicalOwner.get(gid);
                if (ownerDir == null) {
                    canonicalOwner.put(gid, pd);
                    continue;
                }
                // Duplicate group found in a lower-priority profile!
                // If this lower-priority profile is NOT a local QQ account on this phone, merge into ownerDir and drop this duplicate!
                if (!localUins.contains(uin)) {
                    String ownerUin = ownerDir.getName();
                    File ownerGf = new File(ownerDir, "groups/" + gid + ".json");
                    JSONObject ownerG = readJson(ownerGf);
                    if (ownerG != null) {
                        crossSync(ctx, ownerUin, ownerG, sharedDir, ignored);
                        ownerG.put("messages", sortMessages(ownerG.optJSONArray("messages")));
                        writeText(ownerGf, ownerG.toString());
                        // Copy any missing member avatars into owner profile before dropping
                        File srcAv = new File(pd, "avatars"), dstAv = new File(ownerDir, "avatars");
                        dstAv.mkdirs();
                        File[] avs = srcAv.listFiles();
                        if (avs != null) for (File a : avs) {
                            if (!a.isFile()) continue;
                            File da = new File(dstAv, a.getName());
                            if (!da.exists()) { try { ArchiveZip.copyInto(a, da); } catch (Exception ignored2) {} }
                        }
                        // Refresh owner index.json summary for gid
                        File ownerIdxF = new File(ownerDir, "index.json");
                        JSONObject ownerIdx = readJson(ownerIdxF);
                        if (ownerIdx != null) {
                            JSONArray ogs = ownerIdx.optJSONArray("groups");
                            if (ogs != null) for (int k = 0; k < ogs.length(); k++) {
                                JSONObject sum = ogs.optJSONObject(k);
                                if (sum != null && gid.equals(sum.optString("id"))) {
                                    JSONArray mm = ownerG.optJSONArray("messages");
                                    int im = 0; long lts = 0;
                                    if (mm != null) for (int j = 0; j < mm.length(); j++) {
                                        JSONObject m = mm.getJSONObject(j);
                                        lts = Math.max(lts, m.optLong("ts", 0));
                                        im += countImages(m.optJSONArray("segments"));
                                    }
                                    sum.put("messageCount", mm == null ? 0 : mm.length());
                                    sum.put("images", im);
                                    sum.put("lastTs", lts);
                                    JSONArray mems = ownerG.optJSONArray("members");
                                    sum.put("memberCount", mems == null ? 0 : mems.length());
                                    break;
                                }
                            }
                            writeText(ownerIdxF, ownerIdx.toString());
                        }
                        freedBytes += gf.length();
                        gf.delete();
                        droppedGids.add(gid);
                        mergedDupGroups++;
                    }
                }
            }
            if (!droppedGids.isEmpty()) {
                File idxF = new File(pd, "index.json");
                JSONObject idx = readJson(idxF);
                JSONArray remainGroups = new JSONArray();
                if (idx != null && idx.optJSONArray("groups") != null) {
                    JSONArray oldGs = idx.optJSONArray("groups");
                    Set<String> dropSet = new HashSet<>(droppedGids);
                    for (int k = 0; k < oldGs.length(); k++) {
                        JSONObject s = oldGs.optJSONObject(k);
                        if (s != null && !dropSet.contains(s.optString("id"))) remainGroups.put(s);
                    }
                    idx.put("groups", remainGroups);
                    writeText(idxF, idx.toString());
                }
                // Check if this non-local profile has zero groups left
                File[] leftGfs = new File(pd, "groups").listFiles();
                boolean hasAnyGroup = false;
                if (leftGfs != null) for (File lg : leftGfs) if (lg.isFile() && lg.getName().endsWith(".json")) { hasAnyGroup = true; break; }
                if (!hasAnyGroup) {
                    freedBytes += dirBytes(pd);
                    deleteTree(pd);
                    removedProfileUins.add(uin);
                    removedDupProfiles++;
                }
            }
        }

        // Update profiles.json if any empty non-local profile was removed
        if (!removedProfileUins.isEmpty() && profilesJson != null) {
            JSONArray oldPa = profilesJson.optJSONArray("profiles");
            JSONArray newPa = new JSONArray();
            if (oldPa != null) for (int i = 0; i < oldPa.length(); i++) {
                JSONObject p = oldPa.optJSONObject(i);
                if (p != null && !removedProfileUins.contains(p.optString("uin"))) newPa.put(p);
            }
            profilesJson.put("profiles", newPa);
            if (removedProfileUins.contains(profilesJson.optString("active", ""))) {
                String nextActive = newPa.length() > 0 ? newPa.getJSONObject(0).optString("uin", "") : "";
                profilesJson.put("active", nextActive);
            }
            writeText(profilesFile(ctx), profilesJson.toString());
        }

        // Phase 4: remove orphan media files not referenced by any remaining group JSON
        Set<String> keep = new HashSet<>();
        File[] finalPdirs = new File(vault, "profiles").listFiles();
        if (finalPdirs != null) for (File pd : finalPdirs) {
            if (!pd.isDirectory()) continue;
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                if (msgs != null) for (int i = 0; i < msgs.length(); i++) collectReferencedFiles(msgs.getJSONObject(i).optJSONArray("segments"), keep);
            }
        }
        List<File> mediaDirsToPrune = new ArrayList<>();
        mediaDirsToPrune.add(sharedDir);
        if (finalPdirs != null) for (File pd : finalPdirs) if (pd.isDirectory()) mediaDirsToPrune.add(new File(pd, "media"));
        List<File> allMedia = new ArrayList<>();
        for (File md : mediaDirsToPrune) {
            File[] mfs = md.listFiles();
            if (mfs != null) for (File f : mfs) if (f.isFile()) allMedia.add(f);
        }
        int totalPrune = allMedia.size();
        if (cb != null) cb.onProgress("正在清理孤儿媒体文件…", 0, totalPrune, freedBytes);
        for (int i = 0; i < totalPrune; i++) {
            File f = allMedia.get(i);
            String n = f.getName();
            if (n.endsWith(".q")) {
                String base = n.substring(0, n.length() - 2);
                if (!keep.contains(base)) f.delete();
            } else if (!keep.contains(n)) {
                freedBytes += f.length();
                f.delete();
                new File(f.getParentFile(), n + ".q").delete();
                orphanFiles++;
            }
            if (cb != null && ((i + 1) == totalPrune || ((i + 1) & 63) == 0)) {
                cb.onProgress("正在清理孤儿媒体文件…", i + 1, totalPrune, freedBytes);
            }
        }

        List<String> parts = new ArrayList<>();
        if (dedupMediaFiles > 0) parts.add("去重媒体 " + dedupMediaFiles + " 个");
        if (mergedDupGroups > 0) parts.add("合并重复群档 " + mergedDupGroups + " 个" + (removedDupProfiles > 0 ? "（移除空账号 " + removedDupProfiles + " 个）" : ""));
        if (removedInferred > 0) parts.add("旧推断图 " + removedInferred + " 条");
        if (orphanFiles > 0) parts.add("孤儿文件 " + orphanFiles + " 个");
        if (parts.isEmpty()) return "归档已经很干净，没有重复或冗余文件";
        return "清理完成：" + String.join("、", parts) + (freedBytes > 0 ? "，共释放 " + fmtSize(freedBytes) : "");
    }

    static boolean stripInferredFromSegs(JSONArray segs, Set<String> removedFiles, int[] entries) throws Exception {
        boolean changed = false;
        if (segs == null) return false;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            if (!"forward".equals(s.optString("k"))) continue;
            JSONArray inf = s.optJSONArray("inferred");
            if (inf != null) {
                for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.getJSONObject(j);
                    String f = in.optString("file", "");
                    if (!f.isEmpty()) removedFiles.add(f);
                    entries[0]++;
                }
                s.remove("inferred");
                changed = true;
            }
            JSONArray items = s.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) {
                if (stripInferredFromSegs(items.getJSONObject(j).optJSONArray("segments"), removedFiles, entries)) changed = true;
            }
        }
        return changed;
    }

    static void collectReferencedFiles(JSONArray segs, Set<String> keep) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String f = s.optString("file", "");
            if (!f.isEmpty()) keep.add(f.substring(f.lastIndexOf('/') + 1));
            String th = s.optString("thumb", "");
            if (!th.isEmpty()) keep.add(th.substring(th.lastIndexOf('/') + 1));
            JSONArray items = s.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) collectReferencedFiles(items.getJSONObject(j).optJSONArray("segments"), keep);
        }
    }

    /** Preserve inferred nested-image arrays when a forward message is replaced by a fresh parse. */
    static void mergeInferred(JSONArray oldSegs, JSONArray newSegs) throws Exception {
        if (oldSegs == null || newSegs == null) return;
        int n = Math.min(oldSegs.length(), newSegs.length());
        for (int i = 0; i < n; i++) {
            JSONObject os = oldSegs.optJSONObject(i), ns = newSegs.optJSONObject(i);
            if (os == null || ns == null) continue;
            if (!"forward".equals(os.optString("k")) || !"forward".equals(ns.optString("k"))) continue;
            JSONArray oi = os.optJSONArray("inferred");
            if (oi != null && ns.optJSONArray("inferred") == null) ns.put("inferred", oi);
            JSONArray oitems = os.optJSONArray("items"), nitems = ns.optJSONArray("items");
            if (oitems != null && nitems != null) {
                int m = Math.min(oitems.length(), nitems.length());
                for (int j = 0; j < m; j++) mergeInferred(oitems.getJSONObject(j).optJSONArray("segments"), nitems.getJSONObject(j).optJSONArray("segments"));
            }
        }
    }

    static int countImages(JSONArray segs) throws Exception {
        if (segs == null) return 0;
        int n = 0;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject sg = segs.getJSONObject(i);
            if ("image".equals(sg.optString("k"))) n++;
            JSONArray items = sg.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) {
                JSONObject it = items.getJSONObject(j);
                n += countImages(it.optJSONArray("segments"));
            }
        }
        return n;
    }
    static void collectSenders(JSONArray messages, Set<String> out) throws Exception {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject m = messages.getJSONObject(i);
            JSONObject s = m.optJSONObject("sender");
            if (s != null) { String u = s.optString("uin", ""); if (!u.isEmpty() && !u.equals("0")) out.add(u); }
            collectSegSenders(m.optJSONArray("segments"), out);
        }
    }
    static void collectSegSenders(JSONArray segs, Set<String> out) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject sg = segs.getJSONObject(i);
            if ("forward".equals(sg.optString("k"))) {
                JSONArray items = sg.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.getJSONObject(j);
                    JSONObject s = it.optJSONObject("sender");
                    if (s != null) { String u = s.optString("uin", ""); if (!u.isEmpty() && !u.equals("0")) out.add(u); }
                    collectSegSenders(it.optJSONArray("segments"), out);
                }
            }
        }
    }

    static JSONArray sortMessages(JSONArray arr) throws Exception {
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) list.add(arr.getJSONObject(i));
        Collections.sort(list, (a, b) -> {
            long ta = a.optLong("ts", 0), tb = b.optLong("ts", 0);
            if (ta != tb) return Long.compare(ta, tb);
            long sa = a.optLong("seq", 0), sb2 = b.optLong("seq", 0);
            if (sa != sb2) return Long.compare(sa, sb2);
            return a.optString("id").compareTo(b.optString("id"));
        });
        JSONArray out = new JSONArray();
        for (JSONObject o : list) out.put(o);
        return out;
    }

    static void download(String url, File dest, boolean alwaysCheck) {
        // Old broken gh/0/<gid>/640 URL returned a 9297-byte notexist PNG placeholder; always force-replace it.
        boolean likelyOldPlaceholder = dest.exists() && dest.getName().startsWith("group_") && dest.length() == 9297L;
        if (!alwaysCheck && !likelyOldPlaceholder && dest.exists() && dest.length() > 0) {
            long ageMs = System.currentTimeMillis() - dest.lastModified();
            if (ageMs >= 0 && ageMs < 24L * 3600L * 1000L) return;
        }
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(6000); c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 QQVault");
            if (dest.exists() && dest.length() > 0 && !likelyOldPlaceholder) {
                long lm = dest.lastModified();
                if (lm > 0) c.setIfModifiedSince(lm);
            }
            int code = c.getResponseCode();
            if (code == 304) return;
            if (code != 200) return;
            String xinfo = c.getHeaderField("X-Info");
            if (xinfo != null && xinfo.contains("notexist") && dest.exists() && dest.length() > 0 && !likelyOldPlaceholder) return;
            File tmp = new File(dest.getPath() + ".tmp");
            try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp)) {
                byte[] b = new byte[16384]; int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
            }
            if (tmp.length() > 0) {
                dest.delete();
                if (!tmp.renameTo(dest)) { ArchiveZip.copyInto(tmp, dest); tmp.delete(); }
                long serverLm = c.getLastModified();
                if (serverLm > 0) dest.setLastModified(serverLm);
            } else {
                tmp.delete();
            }
        } catch (Exception ignored) {
        } finally { if (c != null) c.disconnect(); }
    }

    static long dirBytes(File dir) {
        if (dir == null || !dir.exists()) return 0;
        if (dir.isFile()) return dir.length();
        long sum = 0;
        File[] ch = dir.listFiles();
        if (ch != null) for (File c : ch) sum += dirBytes(c);
        return sum;
    }

    static JSONObject vaultStats(Context ctx) throws Exception {
        JSONObject out = new JSONObject();
        out.put("ok", true);
        File vault = vault(ctx);
        JSONArray profArr = new JSONArray();
        long sharedMediaBytes = 0;
        int sharedMediaCount = 0;
        File[] smfs = sharedMediaDir(ctx).listFiles();
        if (smfs != null) for (File f : smfs) {
            if (!f.isFile()) continue;
            sharedMediaBytes += f.length();
            if (!f.getName().endsWith(".q") && !f.getName().endsWith(".tmp")) sharedMediaCount++;
        }
        long totalBytes = sharedMediaBytes;
        int totalMedia = sharedMediaCount;
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs != null) for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            long mediaBytes = 0; int mediaCount = 0;
            File[] mfs = new File(pd, "media").listFiles();
            if (mfs != null) for (File f : mfs) {
                if (!f.isFile()) continue;
                mediaBytes += f.length();
                if (!f.getName().endsWith(".q") && !f.getName().endsWith(".tmp")) mediaCount++;
            }
            long avatarBytes = dirBytes(new File(pd, "avatars"));
            long jsonBytes = dirBytes(new File(pd, "groups"));
            File idxF = new File(pd, "index.json");
            if (idxF.isFile()) jsonBytes += idxF.length();
            long pTotal = mediaBytes + avatarBytes + jsonBytes;
            totalBytes += pTotal;
            totalMedia += mediaCount;
            JSONObject po = new JSONObject();
            po.put("uin", pd.getName());
            po.put("mediaCount", mediaCount);
            po.put("mediaBytes", mediaBytes);
            po.put("avatarBytes", avatarBytes);
            po.put("jsonBytes", jsonBytes);
            po.put("totalBytes", pTotal);
            profArr.put(po);
        }
        JSONObject st = readJson(settingsFile(ctx));
        JSONArray ig = st == null ? null : st.optJSONArray("ignoredMedia");
        out.put("totalBytes", totalBytes);
        out.put("totalMedia", totalMedia);
        out.put("sharedMediaBytes", sharedMediaBytes);
        out.put("sharedMediaCount", sharedMediaCount);
        out.put("ignoredCount", ig == null ? 0 : ig.length());
        out.put("profiles", profArr);
        return out;
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }
}
