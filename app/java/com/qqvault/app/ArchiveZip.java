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
        JSONArray expMsgs = group.optJSONArray("messages");
        if (expMsgs != null) for (int i = 0; i < expMsgs.length(); i++) {
            JSONObject em = expMsgs.optJSONObject(i);
            if (em != null) collectMedia(em.optJSONArray("segments"), files);
        }
        if (index != null) files.add(index.optString("avatar", "avatars/" + uin + ".jpg"));
        JSONArray mems = group.optJSONArray("members");
        if (mems != null) for (int i = 0; i < mems.length(); i++) { String a = mems.getJSONObject(i).optString("avatar", ""); if (!a.isEmpty()) files.add(a); }
        String gav = "avatars/group_" + gid + ".jpg"; files.add(gav);

        try (ZipOutputStream z = new ZipOutputStream(os)) {
            put(z, "manifest.json", manifest.toString());
            put(z, "profile.json", profile.toString());
            put(z, "group.json", group.toString());
            for (String rel : files) {
                if (rel == null || rel.isEmpty() || rel.contains("..") || rel.startsWith("/")) continue;
                File f = new File(prof, rel);
                if (!f.isFile()) continue;
                z.putNextEntry(new ZipEntry(rel));
                try (FileInputStream fi = new FileInputStream(f)) { byte[] buf = new byte[32768]; int n; while ((n = fi.read(buf)) > 0) z.write(buf, 0, n); }
                z.closeEntry();
            }
        }
    }

    private static void put(ZipOutputStream z, String name, String text) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(text.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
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
        Map<String, byte[]> entries = new HashMap<>();
        Map<String, File> mediaFiles = new LinkedHashMap<>();
        File tmpDir = new File(ctx.getFilesDir(), "import_tmp");
        deleteTree(tmpDir); tmpDir.mkdirs();
        try (ZipInputStream z = new ZipInputStream(is)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.contains("..") || name.startsWith("/")) continue;
                if (name.equals("manifest.json") || name.equals("profile.json") || name.equals("group.json")) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] buf = new byte[32768]; int n;
                    while ((n = z.read(buf)) > 0) bo.write(buf, 0, n);
                    entries.put(name, bo.toByteArray());
                } else if (name.startsWith("media/") || name.startsWith("avatars/")) {
                    String base = name.substring(name.indexOf('/') + 1);
                    if (base.isEmpty() || base.contains("/") || base.contains("..")) continue;
                    File tf = new File(tmpDir, (name.startsWith("media/") ? "m_" : "a_") + base);
                    try (FileOutputStream fo = new FileOutputStream(tf)) {
                        byte[] buf = new byte[32768]; int n;
                        while ((n = z.read(buf)) > 0) fo.write(buf, 0, n);
                    }
                    mediaFiles.put(name, tf);
                }
            }
        }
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
        File prof = new File(vault, "profiles/" + uin);
        File mediaDir = new File(prof, "media"); mediaDir.mkdirs();
        File avDir = new File(prof, "avatars"); avDir.mkdirs();
        File groupsDir = new File(prof, "groups"); groupsDir.mkdirs();
        for (Map.Entry<String, File> en : mediaFiles.entrySet()) {
            String name = en.getKey();
            String base = name.substring(name.indexOf('/') + 1);
            File dst = new File(name.startsWith("media/") ? mediaDir : avDir, base);
            if (!en.getValue().renameTo(dst)) {
                try (FileInputStream fi = new FileInputStream(en.getValue()); FileOutputStream fo = new FileOutputStream(dst)) {
                    byte[] buf = new byte[32768]; int n;
                    while ((n = fi.read(buf)) > 0) fo.write(buf, 0, n);
                }
            }
        }
        deleteTree(tmpDir);
        // merge group
        File gf = new File(groupsDir, gid + ".json");
        JSONObject old = SyncEngine.readJson(gf);
        if (old != null) {
            Map<String, JSONObject> byId = new HashMap<>();
            JSONArray merged = new JSONArray();
            JSONArray om = old.optJSONArray("messages");
            Set<String> added = new HashSet<>();
            JSONArray nm = group.optJSONArray("messages");
            if (nm != null) for (int i = 0; i < nm.length(); i++) { JSONObject m = nm.getJSONObject(i); byId.put(m.getString("id"), m); }
            if (om != null) for (int i = 0; i < om.length(); i++) {
                JSONObject m = om.getJSONObject(i); String id = m.getString("id");
                JSONObject src = byId.containsKey(id) ? byId.get(id) : m;
                merged.put(src); added.add(id);
            }
            if (nm != null) for (int i = 0; i < nm.length(); i++) { JSONObject m = nm.getJSONObject(i); if (!added.contains(m.getString("id"))) merged.put(m); }
            group.put("messages", SyncEngine.sortMessages(merged));
            if (group.optString("name", "").isEmpty()) group.put("name", old.optString("name", gid));
            if (group.optJSONArray("members") == null || group.optJSONArray("members").length() == 0) group.put("members", old.optJSONArray("members"));
        }
        SyncEngine.writeText(gf, group.toString());

        // index
        File idxF = new File(prof, "index.json");
        JSONObject index = SyncEngine.readJson(idxF);
        if (index == null) { index = new JSONObject(); index.put("schema", 1); index.put("uin", uin); index.put("uid", profile.optString("uid", "")); index.put("nickname", profile.optString("nickname", "")); index.put("avatar", "avatars/" + uin + ".jpg"); JSONArray gl = new JSONArray(); index.put("groups", gl); }
        JSONArray groups = index.optJSONArray("groups"); if (groups == null) { groups = new JSONArray(); index.put("groups", groups); }
        JSONObject sum = new JSONObject();
        sum.put("id", gid); sum.put("name", group.optString("name", gid));
        JSONArray mems = group.optJSONArray("members"); sum.put("memberCount", mems == null ? 0 : mems.length());
        JSONArray msgs = group.optJSONArray("messages"); sum.put("messageCount", msgs == null ? 0 : msgs.length());
        long lastTs = 0; int images = 0;
        if (msgs != null) for (int i = 0; i < msgs.length(); i++) { JSONObject m = msgs.getJSONObject(i); lastTs = Math.max(lastTs, m.optLong("ts", 0)); if (m.has("recalled") && m.optBoolean("recalled")) sum.put("recalled", true); images += countImages(m.optJSONArray("segments")); }
        sum.put("lastTs", lastTs); sum.put("images", images); sum.put("avatar", "avatars/group_" + gid + ".jpg");
        boolean found = false;
        for (int i = 0; i < groups.length(); i++) if (gid.equals(groups.getJSONObject(i).optString("id"))) { groups.put(i, sum); found = true; break; }
        if (!found) groups.put(sum);
        index.put("syncedAt", System.currentTimeMillis() / 1000);
        SyncEngine.writeText(idxF, index.toString());

        // profiles.json
        JSONObject profiles = SyncEngine.readJson(SyncEngine.profilesFile(ctx));
        if (profiles == null) { profiles = new JSONObject(); profiles.put("schema", 1); profiles.put("active", uin); profiles.put("profiles", new JSONArray()); }
        JSONArray pa = profiles.optJSONArray("profiles"); if (pa == null) { pa = new JSONArray(); profiles.put("profiles", pa); }
        boolean pf = false;
        for (int i = 0; i < pa.length(); i++) if (uin.equals(pa.getJSONObject(i).optString("uin"))) { pa.getJSONObject(i).put("nickname", index.optString("nickname", profile.optString("nickname", ""))); pa.getJSONObject(i).put("uid", profile.optString("uid", index.optString("uid", ""))); pa.getJSONObject(i).put("avatar", "avatars/" + uin + ".jpg"); pf = true; }
        if (!pf) { JSONObject p = new JSONObject(); p.put("uin", uin); p.put("nickname", profile.optString("nickname", "")); p.put("uid", profile.optString("uid", "")); p.put("avatar", "avatars/" + uin + ".jpg"); pa.put(p); }
        if (profiles.optString("active", "").isEmpty()) profiles.put("active", uin);
        SyncEngine.writeText(SyncEngine.profilesFile(ctx), profiles.toString());
        try { SyncEngine.crossSyncAfterImport(ctx); } catch (Exception ignored) {}
        return manifest;
    }
}
