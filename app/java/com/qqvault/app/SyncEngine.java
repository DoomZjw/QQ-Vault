package com.qqvault.app;

import android.content.Context;
import android.os.Process;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** Root-based read-only QQ snapshot -> private vault (JSON + media). */
final class SyncEngine {
    static String QQ_DB = "/data/user/0/com.tencent.mobileqq/databases/nt_db";
    static String QQ_UID = "/data/user/0/com.tencent.mobileqq/files/uid";
    static String QQ_MEDIA = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ";

    static final AtomicBoolean RUNNING = new AtomicBoolean(false);
    static volatile String phase = "";
    static volatile String lastError = null;
    static final List<String> LOG = Collections.synchronizedList(new ArrayList<>());
    static volatile long T0 = 0;

    static File vault(Context c) { return new File(c.getFilesDir(), "vault"); }
    static File settingsFile(Context c) { return new File(vault(c), "settings.json"); }
    static File profilesFile(Context c) { return new File(vault(c), "profiles.json"); }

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


    static final class Identity { String uin, uid, ntDirName, ntDirPath; }

    static List<Identity> findAllIdentities(File syncDir) throws Exception {
        File uidDir = new File(syncDir, "uid");
        File dbDir = new File(syncDir, "db");
        List<String[]> cands = new ArrayList<>();
        File[] ufiles = uidDir.listFiles();
        if (ufiles != null) for (File f : ufiles) {
            String n = f.getName();
            int i = n.indexOf("###");
            if (i > 0) cands.add(new String[]{n.substring(0, i), n.substring(i + 3)});
        }
        if (cands.isEmpty()) throw new RuntimeException("没有在 QQ 的 files/uid 里找到账号信息");
        List<String> dirNames = new ArrayList<>();
        File[] dirs = dbDir.listFiles();
        if (dirs != null) for (File d : dirs) if (d.isDirectory() && d.getName().startsWith("nt_qq_")) dirNames.add(d.getName());
        List<Identity> found = new ArrayList<>();
        Set<String> seenUin = new HashSet<>();
        for (String[] c : cands) {
            if (!seenUin.add(c[0])) continue;
            String pathHash = md5hex(md5hex(c[1]) + "nt_kernel");
            String want = "nt_qq_" + pathHash;
            for (String dn : dirNames) if (dn.equals(want)) {
                Identity id = new Identity(); id.uin = c[0]; id.uid = c[1]; id.ntDirName = dn; id.ntDirPath = new File(dbDir, dn).getAbsolutePath();
                found.add(id);
                break;
            }
        }
        if (found.isEmpty() && cands.size() == 1 && dirNames.size() == 1) {
            Identity id = new Identity(); id.uin = cands.get(0)[0]; id.uid = cands.get(0)[1]; id.ntDirName = dirNames.get(0); id.ntDirPath = new File(dbDir, dirNames.get(0)).getAbsolutePath();
            found.add(id);
        }
        if (found.isEmpty()) throw new RuntimeException("找不到与当前 QQ 账号匹配的 nt_msg.db 目录");
        // Sort by most recently active nt_msg.db / wal mtime descending so active account on multi-account phones is always first.
        Collections.sort(found, (a, b) -> Long.compare(identityLastMod(b), identityLastMod(a)));
        return found;
    }

    private static long identityLastMod(Identity id) {
        File dir = new File(id.ntDirPath);
        long t1 = new File(dir, "nt_msg.db").lastModified();
        long t2 = new File(dir, "nt_msg.db-wal").lastModified();
        return Math.max(t1, t2);
    }

    static Identity findIdentity(File syncDir) throws Exception {
        return findAllIdentities(syncDir).get(0);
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

    private static Snap prepare(Context ctx, JSONObject settings) throws Exception {
        File filesDir = ctx.getFilesDir();
        File vault = vault(ctx);
        vault.mkdirs();
        File sync = new File(filesDir, "sync");
        File scripts = new File(filesDir, "scripts");
        scripts.mkdirs();
        deleteTree(sync);
        sync.mkdirs();
        int appUid = Process.myUid();
        phase = "读取 QQ 数据库（root 只读）";
        log("开始同步");
        File sh1 = new File(scripts, "sync_db.sh");
        String s1 = "#!/system/bin/sh\nset -e\n"
                + "OUT=" + shEscape(sync.getAbsolutePath()) + "\n"
                + "rm -rf \"$OUT/db\" \"$OUT/uid\"\nmkdir -p \"$OUT/db\" \"$OUT/uid\"\n"
                + "cp -a " + shEscape(QQ_DB) + "/. \"$OUT/db/\" 2>/dev/null || true\n"
                + "cp -a " + shEscape(QQ_UID) + "/. \"$OUT/uid/\" 2>/dev/null || true\n"
                + "chown -R " + appUid + ":" + appUid + " \"$OUT/db\" \"$OUT/uid\" 2>/dev/null || true\n"
                + "chmod -R u+rwX \"$OUT/db\" \"$OUT/uid\" 2>/dev/null || true\n"
                + "restorecon -R \"$OUT\" 2>/dev/null || true\n"
                + "echo COPY_OK\n";
        writeText(sh1, s1);
        String out = runRoot(sh1.getAbsolutePath(), filesDir);
        log("数据库已复制: " + (out.contains("COPY_OK") ? "OK" : out.trim()));
        if (!out.contains("COPY_OK")) throw new RuntimeException("root 复制失败: " + out.trim());

        Identity id = findIdentity(sync);
        log("账号 " + id.uin + " / " + id.uid + " / " + id.ntDirName);
        File ntDir = new File(id.ntDirPath);
        if (DEBUG_LOG) {
            File[] dbs = ntDir.listFiles();
            if (dbs != null) {
                StringBuilder dlist = new StringBuilder();
                for (File df : dbs) if (df.isFile() && df.getName().endsWith(".db")) {
                    if (dlist.length() > 0) dlist.append(", ");
                    dlist.append(df.getName()).append("(").append(df.length() / 1024).append("K)");
                }
                dlog("DEBUG nt_db 库列表: " + dlist);
            }
        }
        File plainDir = new File(sync, "plain"); plainDir.mkdirs();
        String uidHash = md5hex(id.uid);
        for (String name : new String[]{"nt_msg", "group_info", "profile_info"}) {
            File raw = new File(ntDir, name + ".db");
            if (!raw.exists()) { log("跳过缺失: " + name + ".db"); continue; }
            byte[] rawBytes = SqlCipherDecrypt.readAll(raw);
            String rand = SqlCipherDecrypt.readRand(rawBytes);
            if (rand == null) throw new RuntimeException("无法读取 " + name + ".db 头部随机串");
            String key = md5hex(uidHash + rand);
            File wal = new File(ntDir, name + ".db-wal");
            phase = "解密 " + name + ".db";
            SqlCipherDecrypt.decrypt(raw, wal.exists() ? wal : null, new File(plainDir, name + ".db"), key.getBytes(StandardCharsets.US_ASCII));
            log("解密 " + name + ".db 完成");
        }

        phase = "解析消息与转发";
        QqParser.Result res = QqParser.parse(plainDir, id.uin, id.uid);
        QqParser.resolveNestedForwards(res, vault);
        int nestedTotal = res.nestedInlineResolved + res.nestedResidResolved + res.nestedPreviewResolved;
        log("解析完成: " + res.groups.length() + " 个会话, " + res.media.size() + " 个媒体引用; 本地转发索引 "
                + res.forwardByResid.size() + " 条"
                + (nestedTotal > 0 ? (", 精确还原嵌套 " + nestedTotal + " 条(内嵌:" + res.nestedInlineResolved + " resid:" + res.nestedResidResolved + " 唯一摘要:" + res.nestedPreviewResolved + ")") : ""));
        Snap snap = new Snap();
        snap.filesDir = filesDir; snap.sync = sync; snap.scripts = scripts; snap.plainDir = plainDir; snap.id = id; snap.res = res;
        return snap;
    }

    static JSONObject discoverGroups(Context ctx) throws Exception {
        if (!RUNNING.compareAndSet(false, true)) throw new RuntimeException("正在同步中，请稍候");
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis();
        try {
            JSONObject settings = ensureSettings(ctx);
            DEBUG_LOG = settings.optBoolean("debugLog", false);
            Snap snap = prepare(ctx, settings);
            JSONObject out = new JSONObject();
            out.put("ok", true); out.put("uin", snap.id.uin);
            out.put("groups", snap.res.groups);
            JSONObject sg = settings.optJSONObject("selectedGroups");
            if (sg != null && sg.optJSONArray(snap.id.uin) != null) out.put("selected", sg.optJSONArray(snap.id.uin));
            deleteTree(snap.sync);
            return out;
        } catch (Throwable t) {
            throw new RuntimeException(t.getMessage() == null ? t.toString() : t.getMessage());
        } finally { phase = ""; T0 = 0; RUNNING.set(false); }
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
        Snap snap = prepare(ctx, settings);
        File filesDir = snap.filesDir, sync = snap.sync, scripts = snap.scripts;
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

        // profile dirs
        File profDir = new File(vault, "profiles/" + id.uin);
        File mediaDir = new File(profDir, "media"); mediaDir.mkdirs();
        File avDir = new File(profDir, "avatars"); avDir.mkdirs();
        File groupsDir = new File(profDir, "groups"); groupsDir.mkdirs();

        // media copy script
        phase = "归档媒体";
        File sh2 = new File(scripts, "sync_media.sh");
        File doneFile = new File(sync, "media_done.tsv");
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("V=").append(shEscape(profDir.getAbsolutePath())).append("\n");
        sb.append("DONE=").append(shEscape(doneFile.getAbsolutePath())).append("\n");
        sb.append(": > \"$DONE\"\n");
        sb.append("copy_one() {\n  dest=\"$V/media/$1\"; md5=\"$2\"; shift 2\n  oldq=\"\"; oldrank=0\n");
        sb.append("  if [ -s \"$dest\" ]; then if [ -f \"$dest.q\" ]; then oldq=$(cat \"$dest.q\" 2>/dev/null); case \"$oldq\" in raw|video) oldrank=3;; img) oldrank=2;; thumb) oldrank=1;; *) oldrank=0;; esac; fi; fi\n");
        sb.append("  if [ \"$oldrank\" -ge 3 ]; then echo \"$md5\t$oldq\texists\" >> \"$DONE\"; return; fi\n");
        sb.append("  bestq=\"\"; bestp=\"\"\n  while [ $# -ge 2 ]; do q=\"$1\"; p=\"$2\"; shift 2; case \"$q\" in raw|video) r=3;; img) r=2;; thumb) r=1;; *) r=0;; esac; if [ \"$r\" -gt \"$oldrank\" ] && [ -f \"$p\" ]; then bestq=\"$q\"; bestp=\"$p\"; break; fi; done\n");
        sb.append("  if [ -z \"$bestp\" ]; then if [ -s \"$dest\" ] && [ -n \"$oldq\" ]; then echo \"$md5\t$oldq\texists\" >> \"$DONE\"; fi; return; fi\n");
        sb.append("  if [ -s \"$dest\" ] && [ -z \"$oldq\" ]; then\n    ds=$(stat -c %s \"$dest\" 2>/dev/null || echo 0); bs=$(stat -c %s \"$bestp\" 2>/dev/null || echo 0)\n    if [ \"$ds\" -ge \"$bs\" ] && [ \"$bs\" -gt 0 ]; then echo \"$bestq\" > \"$dest.q\"; echo \"$md5\t$bestq\texists\" >> \"$DONE\"; return; fi\n  fi\n");
        sb.append("  cp -f \"$bestp\" \"$dest.tmp\" && mv -f \"$dest.tmp\" \"$dest\" || return\n");
        sb.append("  chown ").append(appUid).append(":").append(appUid).append(" \"$dest\" 2>/dev/null; chmod 644 \"$dest\"\n");
        sb.append("  echo \"$bestq\" > \"$dest.q\"\n");
        sb.append("  echo \"$md5\t$bestq\t$bestp\" >> \"$DONE\"\n}\n");
        Map<String, String> preQuality = new HashMap<>();
        int skippedBest = 0;
        for (QqParser.MediaRef r : res.media.values()) {
            if (ignoredMedia.contains(r.md5)) continue;
            if (!r.video) {
                String destName = r.md5 + "." + r.ext;
                File destFile = new File(mediaDir, destName);
                String known = destFile.isFile() ? readSidecarQuality(mediaDir, destName) : null;
                if ("raw".equals(known)) { preQuality.put(r.md5, "raw"); skippedBest++; continue; }
                sb.append("copy_one ").append(shEscape(destName)).append(" ").append(shEscape(r.md5));
                for (String[] src : r.sources) appendSourceVariants(sb, src[0], src[1]);
                sb.append("\n");
            } else {
                String destName = r.md5 + ".mp4";
                File destFile = new File(mediaDir, destName);
                String knownV = destFile.isFile() ? readSidecarQuality(mediaDir, destName) : null;
                if (!"video".equals(knownV)) {
                    sb.append("copy_one ").append(shEscape(destName)).append(" ").append(shEscape(r.md5));
                    if (!r.sources.isEmpty()) appendSourceVariants(sb, "video", r.sources.get(0)[1]);
                    sb.append("\n");
                } else skippedBest++;
                String thumbDest = r.md5 + "_thumb.png";
                File thumbFile = new File(mediaDir, thumbDest);
                String knownT = thumbFile.isFile() ? readSidecarQuality(mediaDir, thumbDest) : null;
                if (knownT == null) {
                    sb.append("copy_one ").append(shEscape(thumbDest)).append(" ").append(shEscape(r.md5 + "_thumb"));
                    if (r.sources.size() > 1) appendSourceVariants(sb, "thumb", r.sources.get(1)[1]);
                    sb.append("\n");
                } else skippedBest++;
            }
        }
        dlog("媒体检查: 已有最佳质量跳过 " + skippedBest + " 个，待检查/复制 " + (res.media.size() - skippedBest) + " 个");
        sb.append("restorecon -R \"$V/media\" 2>/dev/null || true\n");
        sb.append("echo MEDIA_DONE\n");
        writeText(sh2, sb.toString());
        phase = "复制媒体文件（可能有原图升级）";
        log("媒体脚本 " + sb.length() + " 字节");
        String out2 = runRoot(sh2.getAbsolutePath(), filesDir);
        for (String ln : out2.split("\n")) { String t = ln.trim(); if (!t.isEmpty() && !"MEDIA_DONE".equals(t)) log("媒体输出: " + t); }
        log("媒体归档: " + (out2.contains("MEDIA_DONE") ? "OK" : out2.trim()));

        // quality map
        Map<String, String> quality = new HashMap<>();
        if (doneFile.exists()) {
            for (String line : new String(SqlCipherDecrypt.readAll(doneFile), StandardCharsets.UTF_8).split("\n")) {
                String[] p = line.split("\t");
                if (p.length >= 2) quality.put(p[0], p[1]);
            }
        }
        for (Map.Entry<String, String> e : preQuality.entrySet()) if (!quality.containsKey(e.getKey())) quality.put(e.getKey(), e.getValue());
        File[] mf = mediaDir.listFiles();
        log("媒体完成表 " + quality.size() + " 条, 媒体目录文件数 " + (mf == null ? 0 : mf.length));
        int qRaw = 0, qImg = 0, qThumb = 0, qOther = 0;
        for (String qv : quality.values()) { if ("raw".equals(qv) || "video".equals(qv)) qRaw++; else if ("img".equals(qv)) qImg++; else if ("thumb".equals(qv)) qThumb++; else qOther++; }
        dlog("DEBUG 媒体质量: raw/video=" + qRaw + ", img=" + qImg + ", thumb=" + qThumb + ", other=" + qOther);

        // avatars (best-effort)
        phase = "头像";
        Set<String> uins = new HashSet<>();
        for (int gi = 0; gi < res.groups.length(); gi++) {
            // members will be read from group files later; collect from parser result below
        }
        // build groups from parser result: we need full group JSONs; QqParser only returns summaries + media.
        // Re-run parse to get full groups is wasteful; instead QqParser.parse stores full groups? Adjust: parse returns groups too.
        // (Result.groups is summaries; full group data is produced in QqParser.parseGroupsJson below.)

        // write groups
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
        // avatars best effort (group avatars & self avatar always check If-Modified-Since so avatar changes sync immediately!)
        try {
            File avatars = new File(profDir, "avatars"); avatars.mkdirs();
            for (String u : uins) download("https://q1.qlogo.cn/g?b=qq&nk=" + u + "&s=640", new File(avatars, u + ".jpg"), false);
            download("https://q1.qlogo.cn/g?b=qq&nk=" + id.uin + "&s=640", new File(avatars, id.uin + ".jpg"), true);
            for (int i = 0; i < outSummaries.length(); i++) {
                JSONObject s = outSummaries.getJSONObject(i);
                String gid = s.getString("id");
                String ctype = s.optString("chatType", "group");
                if ("c2c".equals(ctype)) {
                    String puin = s.optString("peerUin", "");
                    if (!puin.isEmpty()) download("https://q1.qlogo.cn/g?b=qq&nk=" + puin + "&s=640", new File(avatars, puin + ".jpg"), true);
                } else {
                    download("https://p.qlogo.cn/gh/" + gid + "/" + gid + "/640", new File(avatars, "group_" + gid + ".jpg"), true);
                }
            }
        } catch (Exception e) { log("头像下载失败(不影响): " + e.getMessage()); }

        settings.put("lastSyncAt", System.currentTimeMillis() / 1000);
        if (curFp != null && !curFp.isEmpty()) settings.put("lastDbFingerprint", curFp);
        writeText(settingsFile(ctx), settings.toString());
        deleteTree(sync);
        phase = "";
        log("同步完成");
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
                    // Pick the highest-quality copy across all other accounts in one shot
                    File bestOf = null; String bestQ = null; int bestRank = -1;
                    for (Map<String, File> om : others) {
                        File of = om.get(md5);
                        if (of == null) continue;
                        String oq = ArchiveZip.sidecarValue(of);
                        int r = ArchiveZip.qualityRank(oq);
                        if (bestOf == null || r > bestRank) { bestOf = of; bestQ = oq; bestRank = r; }
                    }
                    if (bestOf != null) {
                        File dst = new File(mediaDir, bestOf.getName());
                        ArchiveZip.copyInto(bestOf, dst);
                        if (bestQ != null) ArchiveZip.writeSidecar(dst, bestQ);
                        own.put(md5, dst); cur = dst;
                    }
                }
                if (cur == null) {
                    for (Map<String, File> om : others) {
                        File of = om.get(md5 + "_thumb");
                        if (of != null) { File dst = new File(mediaDir, of.getName()); ArchiveZip.copyInto(of, dst); own.put(md5 + "_thumb", dst); break; }
                    }
                }
                if (cur != null) {
                    // upgrade from another account's archive if its quality marker is higher
                    String curQ = ArchiveZip.sidecarValue(cur);
                    if (curQ == null) curQ = s.optString("quality", "");
                    for (Map<String, File> om : others) {
                        File of = om.get(md5);
                        if (of == null) continue;
                        String oq = ArchiveZip.sidecarValue(of);
                        if (oq == null || ArchiveZip.qualityRank(oq) <= ArchiveZip.qualityRank(curQ)) continue;
                        ArchiveZip.copyInto(of, cur);
                        ArchiveZip.writeSidecar(cur, oq);
                        curQ = oq;
                    }
                    if (curQ != null && !curQ.isEmpty() && ArchiveZip.qualityRank(curQ) > ArchiveZip.qualityRank(s.optString("quality", ""))) {
                        s.put("quality", curQ);
                    }
                    s.put("status", "ok"); s.put("file", "media/" + cur.getName());
                    File th = own.get(md5 + "_thumb");
                    if (th == null) for (Map<String, File> om : others) { File of = om.get(md5 + "_thumb"); if (of != null) { File dst = new File(mediaDir, of.getName()); ArchiveZip.copyInto(of, dst); own.put(md5 + "_thumb", dst); th = dst; break; } }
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
                            if (of != null) {
                                File dst = new File(mediaDir, of.getName());
                                ArchiveZip.copyInto(of, dst);
                                String oq = ArchiveZip.sidecarValue(of);
                                if (oq != null) ArchiveZip.writeSidecar(dst, oq);
                                own.put(md5, dst); cur = dst; break;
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

    static int reverseFillQQ(Context ctx, Map<String, JSONObject> groupMap, String uin, File mediaDir) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("M=/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic\n");
        sb.append("[ -d \"$M\" ] || exit 0\n");
        sb.append("U=$(stat -c %u:%g \"$M\" 2>/dev/null)\n");
        sb.append("add() { dest=\"$M/$1\"; src=\"$2\"; [ -s \"$dest\" ] && return; mkdir -p \"$(dirname \"$dest\")\"; cp -f \"$src\" \"$dest.tmp\" 2>/dev/null && mv -f \"$dest.tmp\" \"$dest\" && { [ -n \"$U\" ] && chown $U \"$dest\" 2>/dev/null; chmod 660 \"$dest\" 2>/dev/null; [ -n \"$3\" ] && touch -d @$3 \"$dest\" 2>/dev/null; echo ADD; } }\n");
        int count = 0;
        for (JSONObject g : groupMap.values()) {
            JSONArray msgs = g.optJSONArray("messages");
            if (msgs == null) continue;
            for (int i = 0; i < msgs.length(); i++) count += reverseSegs(sb, msgs.getJSONObject(i).optJSONArray("segments"), msgs.getJSONObject(i).optLong("ts", 0), mediaDir);
        }
        sb.append("echo RF_DONE\n");
        if (count == 0) return 0;
        File script = new File(ctx.getFilesDir(), "scripts/reverse_cache.sh");
        writeText(script, sb.toString());
        String out = runRoot(script.getAbsolutePath(), ctx.getFilesDir());
        int n = 0; for (String ln : out.split("\n")) if ("ADD".equals(ln.trim())) n++;
        return n;
    }
    static int reverseSegs(StringBuilder sb, JSONArray segs, long ts, File mediaDir) throws Exception {
        if (segs == null) return 0;
        int n = 0;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) && "ok".equals(s.optString("status"))) {
                String md5 = s.optString("md5", ""); String file = s.optString("file", "");
                if (!md5.isEmpty() && !file.isEmpty()) {
                    File src = new File(mediaDir, file.substring(file.lastIndexOf('/') + 1));
                    if (src.exists()) {
                        String quality = s.optString("quality", "");
                        String folder = "thumb".equals(quality) ? "chatthumb" : "img".equals(quality) ? "chatimg" : "chatraw";
                        String fn = CacheName.cacheName(folder, md5.toUpperCase());
                        String sub = fn.length() >= 3 ? fn.substring(fn.length() - 3) : fn;
                        sb.append("add ").append(shEscape(folder + "/" + sub + "/" + fn)).append(" ").append(shEscape(src.getAbsolutePath())).append(" ").append(ts > 0 ? String.valueOf(ts) : "''").append("\n");
                        n++;
                    }
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) { JSONObject it = items.getJSONObject(j); n += reverseSegs(sb, it.optJSONArray("segments"), it.optLong("ts", ts), mediaDir); }
            }
        }
        return n;
    }

    /** On-demand action for the "补回 QQ 缓存" button. */
    static int reverseFillNow(Context ctx) throws Exception {
        File vault = vault(ctx);
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs == null) return 0;
        int total = 0;
        for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            File mediaDir = new File(pd, "media");
            Map<String, JSONObject> map = new LinkedHashMap<>();
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g != null) map.put(gf.getName(), g);
            }
            if (map.isEmpty()) continue;
            total += reverseFillQQ(ctx, map, pd.getName(), mediaDir);
        }
        return total;
    }

    /** Run cross-account filling over every archived group (used after importing an archive). */
    static int crossSyncAfterImport(Context ctx) throws Exception {
        JSONObject settings = ensureSettings(ctx);
        if (!settings.optBoolean("experimentalCrossSync", true)) return 0;
        Set<String> ignored = new HashSet<>();
        JSONArray iga = settings.optJSONArray("ignoredMedia");
        if (iga != null) for (int i = 0; i < iga.length(); i++) ignored.add(iga.optString(i));
        File vault = vault(ctx);
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs == null) return 0;
        int n = 0;
        for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            String uin = pd.getName();
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            File mediaDir = new File(pd, "media");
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

    static int removeAllInferred(Context ctx) throws Exception {
        File vault = vault(ctx);
        File[] pdirs = new File(vault, "profiles").listFiles();
        if (pdirs == null) return 0;
        int removedEntries = 0;
        for (File pd : pdirs) {
            if (!pd.isDirectory()) continue;
            File[] gfs = new File(pd, "groups").listFiles();
            if (gfs == null) continue;
            Set<String> removedFiles = new HashSet<>();
            final int[] entries = new int[]{0};
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                boolean changed = false;
                if (msgs != null) for (int i = 0; i < msgs.length(); i++) {
                    if (stripInferredFromSegs(msgs.getJSONObject(i).optJSONArray("segments"), removedFiles, entries)) changed = true;
                }
                if (changed) writeText(gf, g.toString());
            }
            Set<String> keep = new HashSet<>();
            for (File gf : gfs) {
                if (!gf.getName().endsWith(".json")) continue;
                JSONObject g = readJson(gf);
                if (g == null) continue;
                JSONArray msgs = g.optJSONArray("messages");
                if (msgs != null) for (int i = 0; i < msgs.length(); i++) collectReferencedFiles(msgs.getJSONObject(i).optJSONArray("segments"), keep);
            }
            File mediaDir = new File(pd, "media");
            File[] mfs = mediaDir.listFiles();
            if (mfs != null) for (File f : mfs) {
                String n = f.getName();
                if (n.endsWith(".q")) {
                    String base = n.substring(0, n.length() - 2);
                    if (!keep.contains(base)) f.delete();
                    continue;
                }
                if (!keep.contains(n)) {
                    f.delete();
                    new File(mediaDir, n + ".q").delete();
                }
            }
            removedEntries += entries[0];
        }
        return removedEntries;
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
        long totalBytes = 0;
        int totalMedia = 0;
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
