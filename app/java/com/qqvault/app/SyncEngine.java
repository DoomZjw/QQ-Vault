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

    static Identity findIdentity(File syncDir) throws Exception {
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
        for (String[] c : cands) {
            String pathHash = md5hex(md5hex(c[1]) + "nt_kernel");
            String want = "nt_qq_" + pathHash;
            for (String dn : dirNames) if (dn.equals(want)) {
                Identity id = new Identity(); id.uin = c[0]; id.uid = c[1]; id.ntDirName = dn; id.ntDirPath = new File(dbDir, dn).getAbsolutePath(); return id;
            }
        }
        if (cands.size() == 1 && dirNames.size() == 1) {
            Identity id = new Identity(); id.uin = cands.get(0)[0]; id.uid = cands.get(0)[1]; id.ntDirName = dirNames.get(0); id.ntDirPath = new File(dbDir, dirNames.get(0)).getAbsolutePath(); return id;
        }
        throw new RuntimeException("找不到与当前 QQ 账号匹配的 nt_msg.db 目录");
    }

    static void run(Context ctx) {
        if (!RUNNING.compareAndSet(false, true)) return;
        lastError = null; LOG.clear(); T0 = System.currentTimeMillis();
        try {
            syncInternal(ctx);
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage() == null ? t : t.getMessage());
            log("失败: " + lastError);
        } finally {
            phase = "";
            // persist last sync log for troubleshooting
            try {
                StringBuilder sb = new StringBuilder();
                sb.append("time=").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date()))
                  .append(" error=").append(lastError == null ? "null" : lastError).append("\n");
                synchronized (LOG) { for (String l : LOG) sb.append(l).append("\n"); }
                writeText(new File(vault(ctx), "last-sync.log"), sb.toString());
            } catch (Exception ignored) {}
            RUNNING.set(false);
        }
    }

    private static void syncInternal(Context ctx) throws Exception {
        File filesDir = ctx.getFilesDir();
        File vault = vault(ctx);
        vault.mkdirs();
        File sync = new File(filesDir, "sync");
        File scripts = new File(filesDir, "scripts");
        scripts.mkdirs();
        // wipe old staging
        deleteTree(sync);
        sync.mkdirs();

        // settings + profiles defaults
        JSONObject settings = readJson(settingsFile(ctx));
        if (settings == null) { settings = new JSONObject(); settings.put("theme", "qq"); settings.put("view", "chat"); settings.put("autoSync", false); settings.put("autoSyncIntervalMin", 30); settings.put("syncRetractions", false); writeText(settingsFile(ctx), settings.toString()); }
        JSONObject profiles = readJson(profilesFile(ctx));
        if (profiles == null) { profiles = new JSONObject(); profiles.put("schema", 1); profiles.put("active", ""); profiles.put("profiles", new JSONArray()); writeText(profilesFile(ctx), profiles.toString()); }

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
        log("解析完成: " + res.groups.length() + " 个群, " + res.media.size() + " 个媒体引用");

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
        sb.append("copy_one() {\n  dest=\"$V/media/$1\"; md5=\"$2\"; q=\"$3\"; shift 3\n");
        sb.append("  if [ -s \"$dest\" ]; then echo \"$md5\t$q\texists\" >> \"$DONE\"; return; fi\n");
        sb.append("  for p in \"$@\"; do\n    if [ -f \"$p\" ]; then\n      cp -f \"$p\" \"$dest.tmp\" && mv -f \"$dest.tmp\" \"$dest\"\n");
        sb.append("      chown ").append(appUid).append(":").append(appUid).append(" \"$dest\" 2>/dev/null; chmod 644 \"$dest\"\n");
        sb.append("      echo \"$md5\t$q\t$p\" >> \"$DONE\"; return; fi\n  done\n}\n");
        for (QqParser.MediaRef r : res.media.values()) {
            if (!r.video) {
                String destName = r.md5 + "." + r.ext;
                sb.append("copy_one ").append(shEscape(destName)).append(" ").append(shEscape(r.md5)).append(" ");
                String q = r.sources.isEmpty() ? "raw" : r.sources.get(0)[0];
                sb.append(shEscape(q));
                for (String[] src : r.sources) appendPathVariants(sb, src[1]);
                sb.append("\n");
            } else {
                String destName = r.md5 + ".mp4";
                String q = r.sources.isEmpty() ? "video" : r.sources.get(0)[0];
                sb.append("copy_one ").append(shEscape(destName)).append(" ").append(shEscape(r.md5)).append(" ").append(shEscape(q));
                if (!r.sources.isEmpty()) appendPathVariants(sb, r.sources.get(0)[1]);
                sb.append("\n");
                String thumbDest = r.md5 + "_thumb.png";
                sb.append("copy_one ").append(shEscape(thumbDest)).append(" ").append(shEscape(r.md5 + "_thumb")).append(" thumb");
                if (r.sources.size() > 1) appendPathVariants(sb, r.sources.get(1)[1]);
                sb.append("\n");
            }
        }
        sb.append("restorecon -R \"$V/media\" 2>/dev/null || true\n");
        sb.append("echo MEDIA_DONE\n");
        writeText(sh2, sb.toString());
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
        File[] mf = mediaDir.listFiles();
        log("媒体完成表 " + quality.size() + " 条, 媒体目录文件数 " + (mf == null ? 0 : mf.length));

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
        // QqParser keeps full groups in res.fullGroups
        for (int i = 0; i < res.fullGroups.length(); i++) {
            JSONObject g = res.fullGroups.getJSONObject(i);
            String gid = g.getString("id");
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
                            merged.put(nu);
                        }
                        seen.add(mid);
                    } else {
                        if (retract) mm.put("recalled", true);
                        merged.put(mm);
                    }
                }
                for (int k = 0; k < nm.length(); k++) { JSONObject mm = nm.getJSONObject(k); if (!seen.contains(mm.getString("id"))) merged.put(mm); }
                g.put("messages", merged);
                if (g.optString("name", "").isEmpty()) g.put("name", old.optString("name", gid));
            }
            // apply media results
            QqParser.applyMedia(g.getJSONArray("messages"), mediaDir, quality);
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
            if (og != null) for (int i = 0; i < og.length(); i++) { JSONObject s = og.getJSONObject(i); if (!doneG.contains(s.optString("id"))) outSummaries.put(s); }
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
        // avatars best effort
        try {
            File avatars = new File(profDir, "avatars"); avatars.mkdirs();
            for (String u : uins) download("https://q1.qlogo.cn/g?b=qq&nk=" + u + "&s=640", new File(avatars, u + ".jpg"));
            download("https://q1.qlogo.cn/g?b=qq&nk=" + id.uin + "&s=640", new File(avatars, id.uin + ".jpg"));
            for (int i = 0; i < summaries.length(); i++) {
                String gid = summaries.getJSONObject(i).getString("id");
                download("https://p.qlogo.cn/gh/0/" + gid + "/640", new File(avatars, "group_" + gid + ".jpg"));
            }
        } catch (Exception e) { log("头像下载失败(不影响): " + e.getMessage()); }

        settings.put("lastSyncAt", System.currentTimeMillis() / 1000);
        writeText(settingsFile(ctx), settings.toString());
        deleteTree(sync);
        phase = "";
        log("同步完成");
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

    static void download(String url, File dest) {
        if (dest.exists() && dest.length() > 0) return;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000); c.setReadTimeout(12000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 QQVault");
            if (c.getResponseCode() != 200) return;
            File tmp = new File(dest.getPath() + ".tmp");
            try (InputStream in = c.getInputStream(); FileOutputStream fo = new FileOutputStream(tmp)) {
                byte[] b = new byte[16384]; int n;
                while ((n = in.read(b)) > 0) fo.write(b, 0, n);
            }
            if (tmp.length() > 0) { dest.delete(); tmp.renameTo(dest); }
        } catch (Exception ignored) {
        } finally { if (c != null) c.disconnect(); }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }
}
