package com.qqvault.app;

import android.content.Context;
import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;

/** Long-press actions on archived media: soft delete (re-syncable) or permanent (ignored on future syncs). */
final class ArchiveOps {
    static void deleteMedia(Context ctx, String uin, String gid, String md5, boolean permanent) throws Exception {
        if (md5 == null || md5.isEmpty()) throw new RuntimeException("缺少图片标识");
        File vault = SyncEngine.vault(ctx);
        File prof = new File(vault, "profiles/" + uin);
        File gf = new File(prof, "groups/" + gid + ".json");
        JSONObject g = SyncEngine.readJson(gf);
        if (g == null) throw new RuntimeException("找不到群");
        JSONArray msgs = g.optJSONArray("messages");
        if (msgs != null) for (int i = 0; i < msgs.length(); i++) walkDelete(msgs.getJSONObject(i).optJSONArray("segments"), md5, permanent);
        SyncEngine.writeText(gf, g.toString());

        // For purge (global ignore), mark deleted across ALL profiles/groups and remove physical file everywhere;
        // for soft delete, keep shared physical file if ANY other group (in any profile) still uses it.
        boolean usedElsewhere = false;
        File[] allProfs = new File(vault, "profiles").listFiles();
        if (allProfs != null) for (File opd : allProfs) {
            if (!opd.isDirectory()) continue;
            File[] allGroups = new File(opd, "groups").listFiles();
            if (allGroups == null) continue;
            for (File ogf : allGroups) {
                if (!ogf.getName().endsWith(".json")) continue;
                if (opd.getName().equals(uin) && ogf.getName().equals(gid + ".json")) continue;
                JSONObject og = SyncEngine.readJson(ogf);
                if (og == null) continue;
                JSONArray omsgs = og.optJSONArray("messages");
                if (permanent) {
                    if (omsgs != null) {
                        boolean ch = false;
                        for (int i = 0; i < omsgs.length(); i++) {
                            if (hasActiveMd5(omsgs.getJSONObject(i).optJSONArray("segments"), md5)) {
                                walkDelete(omsgs.getJSONObject(i).optJSONArray("segments"), md5, true);
                                ch = true;
                            }
                        }
                        if (ch) SyncEngine.writeText(ogf, og.toString());
                    }
                } else {
                    if (omsgs != null) for (int i = 0; i < omsgs.length(); i++) {
                        if (hasActiveMd5(omsgs.getJSONObject(i).optJSONArray("segments"), md5)) { usedElsewhere = true; break; }
                    }
                }
            }
        }

        if (permanent || !usedElsewhere) {
            deleteMd5Files(SyncEngine.sharedMediaDir(ctx), md5);
            if (permanent && allProfs != null) {
                for (File opd : allProfs) if (opd.isDirectory()) deleteMd5Files(new File(opd, "media"), md5);
            } else {
                deleteMd5Files(new File(prof, "media"), md5);
            }
        }
        if (permanent) {
            JSONObject st = SyncEngine.ensureSettings(ctx);
            JSONArray ig = st.optJSONArray("ignoredMedia");
            if (ig == null) { ig = new JSONArray(); st.put("ignoredMedia", ig); }
            boolean has = false; for (int i = 0; i < ig.length(); i++) if (md5.equals(ig.optString(i))) has = true;
            if (!has) ig.put(md5);
            SyncEngine.writeText(SyncEngine.settingsFile(ctx), st.toString());
        }
        File idxF = new File(prof, "index.json");
        JSONObject idx = SyncEngine.readJson(idxF);
        if (idx != null) {
            JSONArray gs = idx.optJSONArray("groups");
            if (gs != null) for (int i = 0; i < gs.length(); i++) {
                JSONObject s = gs.getJSONObject(i);
                if (gid.equals(s.optString("id"))) {
                    int imgs = 0;
                    if (msgs != null) for (int j = 0; j < msgs.length(); j++) imgs += countImages(msgs.getJSONObject(j).optJSONArray("segments"));
                    s.put("images", imgs);
                    break;
                }
            }
            SyncEngine.writeText(idxF, idx.toString());
        }
    }

    private static void deleteMd5Files(File mediaDir, String md5) {
        if (mediaDir == null || !mediaDir.isDirectory()) return;
        File[] files = mediaDir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            String base = n.contains(".") ? n.substring(0, n.indexOf('.')) : n;
            if (base.equals(md5) || base.equals(md5 + "_thumb")) f.delete();
        }
    }

    private static void walkDelete(JSONArray segs, String md5, boolean permanent) throws Exception {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if (("image".equals(k) || "video".equals(k)) && md5.equals(s.optString("md5"))) {
                s.remove("file"); s.remove("thumb");
                s.put("status", "deleted"); s.put("permanent", permanent);
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) walkDelete(items.getJSONObject(j).optJSONArray("segments"), md5, permanent);
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.getJSONObject(j);
                    if (md5.equals(in.optString("md5"))) {
                        in.remove("file");
                        in.put("status", "deleted");
                        in.put("permanent", permanent);
                    }
                }
            }
        }
    }

    private static boolean hasActiveMd5(JSONArray segs, String md5) throws Exception {
        if (segs == null) return false;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if (("image".equals(k) || "video".equals(k)) && md5.equals(s.optString("md5")) && !"deleted".equals(s.optString("status"))) return true;
            if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) if (hasActiveMd5(items.getJSONObject(j).optJSONArray("segments"), md5)) return true;
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.getJSONObject(j);
                    if (md5.equals(in.optString("md5")) && !"deleted".equals(in.optString("status"))) return true;
                }
            }
        }
        return false;
    }

    private static int countImages(JSONArray segs) throws Exception {
        if (segs == null) return 0;
        int n = 0;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            if ("image".equals(s.optString("k"))) n++;
            JSONArray items = s.optJSONArray("items");
            if (items != null) for (int j = 0; j < items.length(); j++) n += countImages(items.getJSONObject(j).optJSONArray("segments"));
        }
        return n;
    }
}
