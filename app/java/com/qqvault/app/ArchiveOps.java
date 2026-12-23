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

        File mediaDir = new File(prof, "media");
        File[] files = mediaDir.listFiles();
        if (files != null) for (File f : files) {
            String n = f.getName();
            String base = n.contains(".") ? n.substring(0, n.indexOf('.')) : n;
            if (base.equals(md5) || base.equals(md5 + "_thumb")) f.delete();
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
