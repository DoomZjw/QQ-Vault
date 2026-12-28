package com.qqvault.app;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;

/** Export/import a group (messages + media) as a zip; order and timestamps preserved. */
final class ArchiveZip {
    static final String TYPE = "qqvault-group-export";

    static void export(Context ctx, String uin, String gid, OutputStream os) throws Exception {
        export(ctx, uin, gid, os, null);
    }

    static void export(Context ctx, String uin, String gid, OutputStream os, SyncEngine.ProgressCb cb) throws Exception {
        if (cb != null) cb.onProgress("正在准备导出清单…", 0, 0, 0);
        File vault = SyncEngine.vault(ctx);
        File prof = new File(vault, "profiles/" + uin);
        JSONObject group = SyncEngine.readJson(new File(prof, "groups/" + gid + ".json"));
        if (group == null) throw new RuntimeException("找不到群 " + gid);
        JSONObject index = SyncEngine.readJson(new File(prof, "index.json"));
        JSONObject manifest = new JSONObject();
        manifest.put("schema", 1); manifest.put("type", TYPE); manifest.put("version", 1);
        manifest.put("uin", uin); manifest.put("groupId", gid);
        manifest.put("exportedAt", System.currentTimeMillis() / 1000);
        manifest.put("messageCount", group.optJSONArray("messages") == null ? 0 : group.optJSONArray("messages").length());
        JSONObject profile = new JSONObject();
        profile.put("uin", uin);
        if (index != null) { profile.put("uid", index.optString("uid", "")); profile.put("nickname", index.optString("nickname", "")); profile.put("avatar", index.optString("avatar", "avatars/" + uin + ".jpg")); }

        Set<String> files = new HashSet<>();
        JSONArray mediaIndex = new JSONArray();
        Set<String> indexed = new HashSet<>();
        JSONArray expMsgs = group.optJSONArray("messages");
        if (expMsgs != null) for (int i = 0; i < expMsgs.length(); i++) {
            JSONObject em = expMsgs.optJSONObject(i);
            if (em != null) {
                collectMedia(em.optJSONArray("segments"), files);
                collectMediaIndex(em.optJSONArray("segments"), prof, mediaIndex, indexed);
            }
        }
        if (index != null) files.add(index.optString("avatar", "avatars/" + uin + ".jpg"));
        JSONArray mems = group.optJSONArray("members");
        if (mems != null) for (int i = 0; i < mems.length(); i++) { String a = mems.getJSONObject(i).optString("avatar", ""); if (!a.isEmpty()) files.add(a); }
        String gav = "avatars/group_" + gid + ".jpg"; files.add(gav);

        java.util.List<String> validRels = new java.util.ArrayList<>();
        java.util.List<File> validFiles = new java.util.ArrayList<>();
        for (String rel : files) {
            if (rel == null || rel.isEmpty() || rel.contains("..") || rel.startsWith("/")) continue;
            File f = rel.startsWith("media/") ? SyncEngine.resolveMediaFile(ctx, uin, rel) : new File(prof, rel);
            if (f == null || !f.isFile()) continue;
            validRels.add(rel);
            validFiles.add(f);
        }

        int total = validFiles.size();
        long writtenBytes = 0;
        if (cb != null) cb.onProgress("正在写入消息数据…", 0, total, 0);
        try (ZipOutputStream z = new ZipOutputStream(os)) {
            writtenBytes += put(z, "manifest.json", manifest.toString());
            writtenBytes += put(z, "profile.json", profile.toString());
            writtenBytes += put(z, "group.json", group.toString());
            JSONObject mi = new JSONObject();
            mi.put("schema", 1); mi.put("files", mediaIndex);
            writtenBytes += put(z, "media-index.json", mi.toString());
            File syncLog = new File(vault, "last-sync.log");
            if (syncLog.isFile()) writtenBytes += put(z, "sync-log.txt", new String(SqlCipherDecrypt.readAll(syncLog), StandardCharsets.UTF_8));
            byte[] buf = new byte[32768];
            long lastReportAt = 0;
            for (int i = 0; i < total; i++) {
                String rel = validRels.get(i);
                File f = validFiles.get(i);
                z.putNextEntry(new ZipEntry(rel));
                try (FileInputStream fi = new FileInputStream(f)) {
                    int n;
                    while ((n = fi.read(buf)) > 0) {
                        z.write(buf, 0, n);
                        writtenBytes += n;
                        if (cb != null && writtenBytes - lastReportAt >= 512 * 1024) {
                            lastReportAt = writtenBytes;
                            cb.onProgress("正在打包媒体文件…", i, total, writtenBytes);
                        }
                    }
                }
                z.closeEntry();
                if (cb != null && (i + 1 == total || ((i + 1) & 3) == 0 || writtenBytes - lastReportAt >= 256 * 1024)) {
                    lastReportAt = writtenBytes;
                    cb.onProgress("正在打包媒体文件…", i + 1, total, writtenBytes);
                }
            }
        }
        if (cb != null) cb.onProgress("打包完成", total, total, writtenBytes);
    }

    private static long put(ZipOutputStream z, String name, String text) throws Exception {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        z.putNextEntry(new ZipEntry(name));
        z.write(b);
        z.closeEntry();
        return b.length;
    }

    static int qualityRank(String q) {
        if (q == null) return 0;
        if ("raw".equals(q) || "video".equals(q)) return 3;
        if ("img".equals(q) || "inferred".equals(q)) return 2;
        if ("thumb".equals(q)) return 1;
        return 0;
    }

    static String baseName(String path) {
        int i = path.lastIndexOf('/');
        return i >= 0 ? path.substring(i + 1) : path;
    }

    static String sidecarValue(File mediaFile) {
        File qf = new File(mediaFile.getParentFile(), mediaFile.getName() + ".q");
        if (!qf.isFile()) return null;
        try {
            String q = new String(SqlCipherDecrypt.readAll(qf), StandardCharsets.UTF_8).trim();
            return q.isEmpty() ? null : q;
        } catch (Exception e) { return null; }
    }

    static void writeSidecar(File mediaFile, String q) {
        if (q == null || q.isEmpty()) return;
        try { SyncEngine.writeText(new File(mediaFile.getParentFile(), mediaFile.getName() + ".q"), q); } catch (Exception ignored) {}
    }

    static void copyInto(File src, File dst) throws Exception {
        try (FileInputStream fi = new FileInputStream(src); FileOutputStream fo = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768]; int n;
            while ((n = fi.read(buf)) > 0) fo.write(buf, 0, n);
        }
    }

    private static File resolveProfMedia(File prof, String rel) {
        File f = new File(prof, rel);
        if (f.isFile()) return f;
        if (rel.startsWith("media/") && prof.getParentFile() != null && prof.getParentFile().getParentFile() != null) {
            File sf = new File(new File(prof.getParentFile().getParentFile(), "media"), rel.substring("media/".length()));
            if (sf.isFile()) return sf;
        }
        return f;
    }

    private static void collectMediaIndex(JSONArray segs, File prof, JSONArray out, Set<String> seen) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            String file = s.optString("file", "");
            if (file.startsWith("media/") && seen.add(file)) {
                String q = s.optString("quality", "");
                if (q.isEmpty() && "video".equals(k)) q = "video";
                File mf = resolveProfMedia(prof, file);
                if (q.isEmpty()) { String sc = sidecarValue(mf); if (sc != null) q = sc; }
                JSONObject e = new JSONObject();
                e.put("file", file); e.put("md5", s.optString("md5", "")); e.put("quality", q);
                e.put("size", mf.isFile() ? mf.length() : 0); e.put("kind", k);
                out.put(e);
            }
            String thumb = s.optString("thumb", "");
            if (thumb.startsWith("media/") && seen.add(thumb)) {
                File tf = resolveProfMedia(prof, thumb);
                JSONObject e = new JSONObject();
                e.put("file", thumb); e.put("md5", s.optString("md5", "") + "_thumb"); e.put("quality", "thumb");
                e.put("size", tf.isFile() ? tf.length() : 0); e.put("kind", "thumb");
                out.put(e);
            }
            JSONArray items = s.optJSONArray("items");
            if (items != null) collectMediaIndex(itemsToSegs(items), prof, out, seen);
            JSONArray inf = s.optJSONArray("inferred");
            if (inf != null) for (int j = 0; j < inf.length(); j++) {
                JSONObject in = inf.optJSONObject(j); if (in == null) continue;
                String f = in.optString("file", "");
                if (f.startsWith("media/") && seen.add(f)) {
                    File mf = resolveProfMedia(prof, f);
                    JSONObject e = new JSONObject();
                    e.put("file", f); e.put("md5", in.optString("md5", "")); e.put("quality", "inferred");
                    e.put("size", mf.isFile() ? mf.length() : 0); e.put("kind", "inferred");
                    out.put(e);
                }
            }
        }
    }

    static void collectQualityFromSegs(JSONArray segs, Map<String, String> out) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            String file = s.optString("file", "");
            if (file.startsWith("media/")) {
                String q = s.optString("quality", "");
                if (q.isEmpty() && "video".equals(k)) q = "video";
                if (!q.isEmpty()) out.put(baseName(file), q);
            }
            String thumb = s.optString("thumb", "");
            if (thumb.startsWith("media/")) out.put(baseName(thumb), "thumb");
            JSONArray items = s.optJSONArray("items");
            if (items != null) collectQualityFromSegs(itemsToSegs(items), out);
            JSONArray inf = s.optJSONArray("inferred");
            if (inf != null) for (int j = 0; j < inf.length(); j++) {
                JSONObject in = inf.optJSONObject(j); if (in == null) continue;
                String f = in.optString("file", "");
                if (f.startsWith("media/")) out.put(baseName(f), "inferred");
            }
        }
    }

    private static void applyBestQuality(JSONArray segs, Map<String, String> bestQ) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String file = s.optString("file", "");
            if (file.startsWith("media/")) {
                String q = bestQ.get(baseName(file));
                if (q != null && qualityRank(q) > qualityRank(s.optString("quality", ""))) s.put("quality", q);
            }
            JSONArray items = s.optJSONArray("items");
            if (items != null) applyBestQuality(itemsToSegs(items), bestQ);
        }
    }

    private static void collectMedia(JSONArray segs, Set<String> files) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String file = s.optString("file", "");
            if (!file.isEmpty()) files.add(file);
            String thumb = s.optString("thumb", "");
            if (!thumb.isEmpty()) files.add(thumb);
            JSONArray inf = s.optJSONArray("inferred");
            if (inf != null) for (int j = 0; j < inf.length(); j++) {
                JSONObject in = inf.optJSONObject(j); if (in == null) continue;
                String f = in.optString("file", ""); if (!f.isEmpty()) files.add(f);
            }
            collectMedia(s.optJSONArray("items") == null ? null : itemsToSegs(s.optJSONArray("items")), files);
        }
    }
    private static int countImages(JSONArray segs) {
        if (segs == null) return 0;
        int n = 0;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            if ("image".equals(s.optString("k"))) n++;
            JSONArray items = s.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) {
                JSONObject it = items.optJSONObject(j); if (it == null) continue;
                n += countImages(it.optJSONArray("segments"));
            }
        }
        return n;
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }

    private static JSONArray itemsToSegs(JSONArray items) throws Exception {
        JSONArray all = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i); if (it == null) continue;
            JSONArray segs = it.optJSONArray("segments");
            if (segs != null) for (int j = 0; j < segs.length(); j++) all.put(segs.getJSONObject(j));
        }
        return all;
    }

    static JSONObject importFrom(Context ctx, InputStream is) throws Exception {
        return importFrom(ctx, is, null);
    }

    static JSONObject importFrom(Context ctx, InputStream is, SyncEngine.ProgressCb cb) throws Exception {
        if (cb != null) cb.onProgress("正在解压归档包…", 0, 0, 0);
        Map<String, byte[]> entries = new HashMap<>();
        Map<String, File> mediaFiles = new LinkedHashMap<>();
        File tmpDir = new File(ctx.getFilesDir(), "import_tmp");
        deleteTree(tmpDir); tmpDir.mkdirs();
        int extracted = 0;
        long extractedBytes = 0;
        long lastReportBytes = 0;
        try (ZipInputStream z = new ZipInputStream(is)) {
            ZipEntry e;
            byte[] buf = new byte[32768];
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.contains("..") || name.startsWith("/")) continue;
                if (name.equals("manifest.json") || name.equals("profile.json") || name.equals("group.json") || name.equals("media-index.json")) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    int n;
                    while ((n = z.read(buf)) > 0) { bo.write(buf, 0, n); extractedBytes += n; }
                    entries.put(name, bo.toByteArray());
                    extracted++;
                    if (cb != null) cb.onProgress("正在解压归档包…", extracted, 0, extractedBytes);
                } else if (name.startsWith("media/") || name.startsWith("avatars/")) {
                    String base = name.substring(name.indexOf('/') + 1);
                    if (base.isEmpty() || base.contains("/") || base.contains("..")) continue;
                    File tf = new File(tmpDir, (name.startsWith("media/") ? "m_" : "a_") + base);
                    try (FileOutputStream fo = new FileOutputStream(tf)) {
                        int n;
                        while ((n = z.read(buf)) > 0) {
                            fo.write(buf, 0, n);
                            extractedBytes += n;
                            if (cb != null && extractedBytes - lastReportBytes >= 512 * 1024) {
                                lastReportBytes = extractedBytes;
                                cb.onProgress("正在解压归档包…", extracted, 0, extractedBytes);
                            }
                        }
                    }
                    mediaFiles.put(name, tf);
                    extracted++;
                    if (cb != null && ((extracted & 3) == 0 || extractedBytes - lastReportBytes >= 256 * 1024)) {
                        lastReportBytes = extractedBytes;
                        cb.onProgress("正在解压归档包…", extracted, 0, extractedBytes);
                    }
                }
            }
        }
        if (cb != null) cb.onProgress("正在校验归档元数据…", extracted, 0, extractedBytes);
        if (!entries.containsKey("group.json") || !entries.containsKey("profile.json")) throw new RuntimeException("不是有效的归档包");
        JSONObject manifest = entries.containsKey("manifest.json") ? new JSONObject(new String(entries.get("manifest.json"), StandardCharsets.UTF_8)) : new JSONObject();
        if (manifest.has("type") && !TYPE.equals(manifest.optString("type"))) throw new RuntimeException("不支持的归档包类型");
        JSONObject profile = new JSONObject(new String(entries.get("profile.json"), StandardCharsets.UTF_8));
        JSONObject group = new JSONObject(new String(entries.get("group.json"), StandardCharsets.UTF_8));
        String uin = profile.optString("uin", manifest.optString("uin", ""));
        if (uin.isEmpty()) throw new RuntimeException("归档包缺少 QQ 号");
        String gid = group.optString("id", manifest.optString("groupId", ""));
        if (gid.isEmpty()) throw new RuntimeException("归档包缺少群号");

        File vault = SyncEngine.vault(ctx);
        boolean isC2cImport = "c2c".equals(group.optString("chatType", "group"));

        // Smart same-group deduplication: if this is a group chat from another device/account (not already a local synced account here)
        // and an existing profile on this phone ALREADY owns this group, merge directly into that profile instead of creating a duplicate!
        String targetUin = uin;
        boolean mergedIntoExistingProfile = false;
        if (!isC2cImport) {
            File ownGroupFile = new File(vault, "profiles/" + uin + "/groups/" + gid + ".json");
            JSONObject stObj = SyncEngine.readJson(SyncEngine.settingsFile(ctx));
            JSONObject selObj = stObj == null ? null : stObj.optJSONObject("selectedGroups");
            boolean isLocalSyncedUin = selObj != null && selObj.has(uin);
            if (!ownGroupFile.isFile() && !isLocalSyncedUin) {
                JSONObject profsObj = SyncEngine.readJson(SyncEngine.profilesFile(ctx));
                String activeUin = profsObj == null ? "" : profsObj.optString("active", "");
                if (!activeUin.isEmpty() && new File(vault, "profiles/" + activeUin + "/groups/" + gid + ".json").isFile()) {
                    targetUin = activeUin;
                    mergedIntoExistingProfile = true;
                } else {
                    File[] pdirs = new File(vault, "profiles").listFiles();
                    if (pdirs != null) {
                        for (File pd : pdirs) {
                            if (!pd.isDirectory() || uin.equals(pd.getName())) continue;
                            if (new File(pd, "groups/" + gid + ".json").isFile()) {
                                targetUin = pd.getName();
                                mergedIntoExistingProfile = true;
                                if (selObj != null && selObj.has(targetUin)) break;
                            }
                        }
                    }
                }
            }
        }
        if (mergedIntoExistingProfile) {
            manifest.put("mergedIntoUin", targetUin);
            JSONArray nm = group.optJSONArray("messages");
            if (nm != null) for (int i = 0; i < nm.length(); i++) {
                JSONObject m = nm.optJSONObject(i); if (m == null) continue;
                JSONObject sd = m.optJSONObject("sender");
                String suin = sd == null ? "" : sd.optString("uin", "");
                m.put("self", targetUin.equals(suin));
            }
        }

        File prof = new File(vault, "profiles/" + targetUin);
        // Write all imported media directly into the shared vault/media/ pool (zero duplication across accounts!)
        File mediaDir = SyncEngine.sharedMediaDir(ctx); mediaDir.mkdirs();
        File legacyMediaDir = new File(prof, "media");
        File avDir = new File(prof, "avatars"); avDir.mkdirs();
        File groupsDir = new File(prof, "groups"); groupsDir.mkdirs();
        File gf = new File(groupsDir, gid + ".json");
        JSONObject old = SyncEngine.readJson(gf);

        Map<String, String> incomingQ = new HashMap<>();
        collectQualityFromSegs(group.optJSONArray("messages"), incomingQ);
        if (entries.containsKey("media-index.json")) {
            try {
                JSONObject mi = new JSONObject(new String(entries.get("media-index.json"), StandardCharsets.UTF_8));
                JSONArray arr = mi.optJSONArray("files");
                if (arr != null) for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i); if (it == null) continue;
                    String f = it.optString("file", ""); String q = it.optString("quality", "");
                    if (f.startsWith("media/") && !q.isEmpty()) incomingQ.put(baseName(f), q);
                }
            } catch (Exception ignored) {}
        }
        Map<String, String> localQ = new HashMap<>();
        if (old != null) collectQualityFromSegs(old.optJSONArray("messages"), localQ);
        for (File dirToScan : new File[]{mediaDir, legacyMediaDir}) {
            File[] qfs = dirToScan.listFiles();
            if (qfs != null) for (File qf : qfs) {
                if (!qf.isFile() || !qf.getName().endsWith(".q")) continue;
                try {
                    String qv = new String(SqlCipherDecrypt.readAll(qf), StandardCharsets.UTF_8).trim();
                    String bname = qf.getName().substring(0, qf.getName().length() - 2);
                    if (!qv.isEmpty() && qualityRank(qv) > qualityRank(localQ.get(bname))) localQ.put(bname, qv);
                } catch (Exception ignored) {}
            }
        }
        int totalMedia = mediaFiles.size();
        int doneMedia = 0;
        long copiedBytes = 0;
        if (cb != null) cb.onProgress("正在导入媒体文件…", 0, totalMedia, extractedBytes);
        for (Map.Entry<String, File> en : mediaFiles.entrySet()) {
            String name = en.getKey();
            String base = name.substring(name.indexOf('/') + 1);
            if (!name.startsWith("media/")) {
                File dst = new File(avDir, base);
                if (!dst.exists() || !mergedIntoExistingProfile) {
                    if (!en.getValue().renameTo(dst)) {
                        copyInto(en.getValue(), dst);
                    }
                    copiedBytes += dst.length();
                }
                doneMedia++;
                if (cb != null && (doneMedia == totalMedia || (doneMedia & 7) == 0)) {
                    cb.onProgress("正在导入媒体文件…", doneMedia, totalMedia, Math.max(extractedBytes, copiedBytes));
                }
                continue;
            }
            // If legacy per-profile media exists, promote it into shared vault/media/ first so we compare accurately without duplicating
            File legacyDst = new File(legacyMediaDir, base);
            File dst = new File(mediaDir, base);
            if (!dst.exists() && legacyDst.isFile()) {
                SyncEngine.promoteMediaToShared(legacyDst, mediaDir, sidecarValue(legacyDst), true);
            }
            String inQ = incomingQ.get(base);
            int inRank = qualityRank(inQ);
            if (!dst.exists()) {
                if (!en.getValue().renameTo(dst)) copyInto(en.getValue(), dst);
                if (inQ != null && !inQ.isEmpty()) writeSidecar(dst, inQ);
                if (inQ != null && !inQ.isEmpty()) localQ.put(base, inQ);
                copiedBytes += dst.length();
            } else if (inRank > qualityRank(localQ.get(base))) {
                // incoming is a better quality copy: replace (never downgrade an existing better file)
                copyInto(en.getValue(), dst);
                writeSidecar(dst, inQ);
                localQ.put(base, inQ);
                copiedBytes += dst.length();
            } else {
                // keep existing file (same or higher quality)
            }
            doneMedia++;
            if (cb != null && (doneMedia == totalMedia || (doneMedia & 7) == 0)) {
                cb.onProgress("正在导入媒体文件…", doneMedia, totalMedia, Math.max(extractedBytes, copiedBytes));
            }
        }
        deleteTree(tmpDir);
        if (cb != null) cb.onProgress("正在合并消息记录与索引…", totalMedia, totalMedia, Math.max(extractedBytes, copiedBytes));
        // merge group (deduplicate by server seq for groups so cross-device imports never duplicate messages)
        if (old != null) {
            boolean isC2c = "c2c".equals(group.optString("chatType", old.optString("chatType", "group")));
            Map<String, JSONObject> byKey = new HashMap<>();
            JSONArray merged = new JSONArray();
            JSONArray om = old.optJSONArray("messages");
            Set<String> added = new HashSet<>();
            JSONArray nm = group.optJSONArray("messages");
            if (nm != null) for (int i = 0; i < nm.length(); i++) { JSONObject m = nm.getJSONObject(i); byKey.put(SyncEngine.msgMergeKey(m, isC2c), m); }
            if (om != null) for (int i = 0; i < om.length(); i++) {
                JSONObject m = om.getJSONObject(i); String key = SyncEngine.msgMergeKey(m, isC2c);
                JSONObject inc = byKey.get(key);
                if (inc != null) {
                    if (mergedIntoExistingProfile) {
                        // Preserve local message & fill missing media/segments/reactions from incoming
                        JSONArray cseg = m.optJSONArray("segments");
                        JSONArray oseg = inc.optJSONArray("segments");
                        if ((cseg == null || cseg.length() == 0) && oseg != null && oseg.length() > 0) {
                            m.put("segments", new JSONArray(oseg.toString()));
                        } else {
                            Map<String, JSONObject> byMd5 = new HashMap<>();
                            SyncEngine.collectByMd5(oseg, byMd5);
                            SyncEngine.fillFromOther(cseg, byMd5);
                        }
                        if (!m.has("reactions") && inc.has("reactions")) {
                            JSONArray rx = inc.optJSONArray("reactions");
                            if (rx != null && rx.length() > 0) m.put("reactions", new JSONArray(rx.toString()));
                        }
                        merged.put(m);
                    } else {
                        merged.put(inc);
                    }
                } else {
                    merged.put(m);
                }
                added.add(key);
            }
            if (nm != null) for (int i = 0; i < nm.length(); i++) {
                JSONObject m = nm.getJSONObject(i);
                String key = SyncEngine.msgMergeKey(m, isC2c);
                if (!added.contains(key)) {
                    if (mergedIntoExistingProfile) m.put("cross", true);
                    merged.put(m);
                }
            }
            // Merge member lists (union)
            JSONArray omem = old.optJSONArray("members"), nmem = group.optJSONArray("members");
            if (omem != null && omem.length() > 0) {
                if (nmem == null || nmem.length() == 0) {
                    group.put("members", omem);
                } else {
                    Set<String> have = new HashSet<>();
                    JSONArray unionM = new JSONArray();
                    for (int i = 0; i < omem.length(); i++) { JSONObject mm = omem.getJSONObject(i); unionM.put(mm); have.add(mm.optString("uin", "")); }
                    for (int i = 0; i < nmem.length(); i++) { JSONObject mm = nmem.getJSONObject(i); String mu = mm.optString("uin", ""); if (!mu.isEmpty() && have.add(mu)) unionM.put(mm); }
                    group.put("members", unionM);
                }
            }
            group.put("messages", SyncEngine.sortMessages(merged));
            if (mergedIntoExistingProfile && !old.optString("name", "").isEmpty()) group.put("name", old.optString("name", gid));
            else if (group.optString("name", "").isEmpty()) group.put("name", old.optString("name", gid));
        }
        Map<String, String> bestQ = new HashMap<>(localQ);
        for (Map.Entry<String, String> e : incomingQ.entrySet()) {
            String cur = bestQ.get(e.getKey());
            if (qualityRank(e.getValue()) > qualityRank(cur)) bestQ.put(e.getKey(), e.getValue());
        }
        JSONArray bmsgs = group.optJSONArray("messages");
        if (bmsgs != null) for (int bi = 0; bi < bmsgs.length(); bi++) {
            JSONObject bm = bmsgs.optJSONObject(bi); if (bm != null) applyBestQuality(bm.optJSONArray("segments"), bestQ);
        }
        SyncEngine.writeText(gf, group.toString());

        // index
        File idxF = new File(prof, "index.json");
        JSONObject index = SyncEngine.readJson(idxF);
        if (index == null) { index = new JSONObject(); index.put("schema", 1); index.put("uin", targetUin); index.put("uid", profile.optString("uid", "")); index.put("nickname", profile.optString("nickname", "")); index.put("avatar", "avatars/" + targetUin + ".jpg"); JSONArray gl = new JSONArray(); index.put("groups", gl); }
        JSONArray groups = index.optJSONArray("groups"); if (groups == null) { groups = new JSONArray(); index.put("groups", groups); }
        JSONObject sum = new JSONObject();
        sum.put("id", gid); sum.put("name", group.optString("name", gid));
        JSONArray mems = group.optJSONArray("members"); sum.put("memberCount", mems == null ? 0 : mems.length());
        JSONArray msgs = group.optJSONArray("messages"); sum.put("messageCount", msgs == null ? 0 : msgs.length());
        long lastTs = 0; int images = 0;
        if (msgs != null) for (int i = 0; i < msgs.length(); i++) { JSONObject m = msgs.getJSONObject(i); lastTs = Math.max(lastTs, m.optLong("ts", 0)); if (m.has("recalled") && m.optBoolean("recalled")) sum.put("recalled", true); images += countImages(m.optJSONArray("segments")); }
        String ctype = group.optString("chatType", "group");
        String puin = group.optString("peerUin", "");
        sum.put("chatType", ctype);
        if (!puin.isEmpty()) sum.put("peerUin", puin);
        sum.put("lastTs", lastTs); sum.put("images", images);
        sum.put("avatar", "c2c".equals(ctype) ? (puin.isEmpty() ? "" : "avatars/" + puin + ".jpg") : ("avatars/group_" + gid + ".jpg"));
        boolean found = false;
        for (int i = 0; i < groups.length(); i++) if (gid.equals(groups.getJSONObject(i).optString("id"))) { groups.put(i, sum); found = true; break; }
        if (!found) groups.put(sum);
        index.put("syncedAt", System.currentTimeMillis() / 1000);
        SyncEngine.writeText(idxF, index.toString());

        // profiles.json (only add/update profile entry if we did NOT merge into an existing local profile)
        if (!mergedIntoExistingProfile) {
            JSONObject profiles = SyncEngine.readJson(SyncEngine.profilesFile(ctx));
            if (profiles == null) { profiles = new JSONObject(); profiles.put("schema", 1); profiles.put("active", targetUin); profiles.put("profiles", new JSONArray()); }
            JSONArray pa = profiles.optJSONArray("profiles"); if (pa == null) { pa = new JSONArray(); profiles.put("profiles", pa); }
            boolean pf = false;
            for (int i = 0; i < pa.length(); i++) if (targetUin.equals(pa.getJSONObject(i).optString("uin"))) { pa.getJSONObject(i).put("nickname", index.optString("nickname", profile.optString("nickname", ""))); pa.getJSONObject(i).put("uid", profile.optString("uid", index.optString("uid", ""))); pa.getJSONObject(i).put("avatar", "avatars/" + targetUin + ".jpg"); pf = true; }
            if (!pf) { JSONObject p = new JSONObject(); p.put("uin", targetUin); p.put("nickname", profile.optString("nickname", "")); p.put("uid", profile.optString("uid", "")); p.put("avatar", "avatars/" + targetUin + ".jpg"); pa.put(p); }
            if (profiles.optString("active", "").isEmpty()) profiles.put("active", targetUin);
            SyncEngine.writeText(SyncEngine.profilesFile(ctx), profiles.toString());
        }
        try { SyncEngine.crossSyncAfterImport(ctx); } catch (Exception ignored) {}
        return manifest;
    }
}
