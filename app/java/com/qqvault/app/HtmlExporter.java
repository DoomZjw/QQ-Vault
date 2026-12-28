package com.qqvault.app;

import android.content.Context;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Export a group or private chat into a single self-contained offline HTML reader file. */
final class HtmlExporter {
    static void export(Context ctx, String uin, String gid, OutputStream rawOut) throws Exception {
        export(ctx, uin, gid, rawOut, null);
    }

    static void export(Context ctx, String uin, String gid, OutputStream rawOut, SyncEngine.ProgressCb cb) throws Exception {
        File vault = SyncEngine.vault(ctx);
        File prof = new File(vault, "profiles/" + uin);
        exportFromDir(prof, gid, rawOut, cb);
    }

    static void exportFromDir(File prof, String gid, OutputStream rawOut) throws Exception {
        exportFromDir(prof, gid, rawOut, null);
    }

    static void exportFromDir(File prof, String gid, OutputStream rawOut, SyncEngine.ProgressCb cb) throws Exception {
        if (cb != null) cb.onProgress("正在读取会话消息…", 0, 0, 0);
        JSONObject group = SyncEngine.readJson(new File(prof, "groups/" + gid + ".json"));
        if (group == null) throw new RuntimeException("找不到会话 " + gid);
        String name = group.optString("name", gid);
        boolean isC2c = "c2c".equals(group.optString("chatType", "group"));
        JSONArray msgs = group.optJSONArray("messages");
        if (msgs == null) msgs = new JSONArray();
        JSONArray mems = group.optJSONArray("members");
        Map<String, JSONObject> memByUin = new HashMap<>();
        Map<String, JSONObject> memByUid = new HashMap<>();
        if (mems != null) for (int i = 0; i < mems.length(); i++) {
            JSONObject m = mems.optJSONObject(i); if (m == null) continue;
            String u = m.optString("uin", ""), uid = m.optString("uid", "");
            if (!u.isEmpty()) memByUin.put(u, m);
            if (!uid.isEmpty()) memByUid.put(uid, m);
        }

        // Collect all unique referenced avatars & images (deduplicated so base64 is written only once per file)
        Set<String> assets = new LinkedHashSet<>();
        if (mems != null) for (int i = 0; i < mems.length(); i++) {
            JSONObject m = mems.optJSONObject(i);
            if (m != null) { String av = m.optString("avatar", ""); if (!av.isEmpty()) assets.add(av); }
        }
        int totalMsgs = msgs.length();
        if (cb != null) cb.onProgress("正在扫描消息与资源…", 0, totalMsgs, 0);
        for (int i = 0; i < totalMsgs; i++) {
            JSONObject m = msgs.optJSONObject(i); if (m == null) continue;
            JSONObject s = m.optJSONObject("sender");
            if (s != null) { String su = s.optString("uin", ""); if (!su.isEmpty()) assets.add("avatars/" + su + ".jpg"); }
            collectSegAssets(m.optJSONArray("segments"), assets);
        }

        BufferedOutputStream bos = new BufferedOutputStream(rawOut, 32768);
        Writer w = new OutputStreamWriter(bos, StandardCharsets.UTF_8);

        w.write("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">");
        w.write("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">");
        w.write("<title>"); w.write(esc(name)); w.write(" · 群藏离线阅读包</title>");
        w.write("<style>");
        w.write(":root{--bg:#f2f4f8;--panel:#fff;--text:#18191c;--muted:#7d8592;--accent:#0099ff;--bthem:#fff;--bme:#0099ff;--bmet:#fff;--line:rgba(0,0,0,.08)}");
        w.write("body.dark{--bg:#10141c;--panel:#181e29;--text:#e8edf5;--muted:#8c96a8;--accent:#38acff;--bthem:#1f2634;--bme:#1677d4;--bmet:#fff;--line:rgba(255,255,255,.09)}");
        w.write("*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:15px/1.5 -apple-system,'PingFang SC','Noto Sans CJK SC',system-ui,sans-serif}");
        w.write("header{position:sticky;top:0;z-index:10;background:var(--panel);border-bottom:1px solid var(--line);padding:10px 14px;display:flex;align-items:center;gap:10px;flex-wrap:wrap}");
        w.write("header h1{margin:0;font-size:16px;flex:1;min-width:140px}header small{color:var(--muted);font-weight:400;margin-left:6px;font-size:12px}");
        w.write(".tools{display:flex;gap:8px;align-items:center}.tools input{padding:6px 10px;border-radius:9px;border:1px solid var(--line);background:var(--bg);color:var(--text);font:inherit;font-size:13px;width:180px}");
        w.write(".btn{padding:6px 12px;border-radius:9px;border:1px solid var(--line);background:var(--bg);color:var(--text);cursor:pointer;font-size:13px}");
        w.write("main{max-width:860px;margin:0 auto;padding:12px 12px 48px}.dsep{text-align:center;margin:16px 0 8px}.dsep span{font-size:11.5px;color:var(--muted);background:rgba(128,128,128,.13);padding:3px 10px;border-radius:999px}");
        w.write(".msg{display:flex;gap:9px;margin:10px 0;align-items:flex-start}.msg.me{flex-direction:row-reverse}.msg.hide{display:none}");
        w.write(".av{width:38px;height:38px;border-radius:50%;background:#96a8c6;color:#fff;font-weight:600;display:flex;align-items:center;justify-content:center;overflow:hidden;flex:none;font-size:14px}.av img{width:100%;height:100%;object-fit:cover;display:block}");
        w.write(".mcol{max-width:80%;min-width:0;display:flex;flex-direction:column;gap:3px}.msg.me .mcol{align-items:flex-end}");
        w.write(".nm{font-size:12px;color:var(--muted);padding:0 3px}.bub{background:var(--bthem);color:var(--text);border-radius:12px;padding:8px 11px;box-shadow:0 1px 2px rgba(0,0,0,.06);overflow-wrap:anywhere;word-break:break-word}");
        w.write(".msg.me .bub{background:var(--bme);color:var(--bmet)}.txt{white-space:pre-wrap}.meta{font-size:10.5px;color:var(--muted);padding:0 3px}");
        w.write(".pic{display:block;max-width:min(280px,70vw);max-height:360px;border-radius:8px;cursor:zoom-in;margin:3px 0}.miss{font-size:12px;color:var(--muted);border:1px dashed var(--line);border-radius:8px;padding:8px 10px;margin:3px 0}");
        w.write("details.fwd{border:1px solid var(--line);border-radius:9px;padding:7px 10px;background:rgba(128,128,128,.06);margin:3px 0;color:var(--text)}details.fwd summary{cursor:pointer;font-weight:600;font-size:13px}");
        w.write(".fwd-list{margin-top:8px;padding-top:6px;border-top:1px solid var(--line);display:flex;flex-direction:column;gap:8px}.fi{font-size:13px;padding-left:8px;border-left:2px solid var(--accent)}");
        w.write(".reply{border-left:3px solid var(--accent);padding:3px 8px;margin-bottom:5px;font-size:12px;opacity:.8;background:rgba(128,128,128,.08);border-radius:4px}");
        w.write("#lb{position:fixed;inset:0;background:rgba(0,0,0,.92);display:none;align-items:center;justify-content:center;z-index:50;cursor:zoom-out}#lb img{max-width:96vw;max-height:94vh;object-fit:contain}");
        w.write("</style></head><body>");

        w.write("<header><h1>"); w.write(esc(name));
        w.write("<small>"); w.write(isC2c ? "私聊" : "群聊");
        w.write(" · "); w.write(String.valueOf(msgs.length())); w.write(" 条记录</small></h1>");
        w.write("<div class=\"tools\"><input id=\"q\" type=\"search\" placeholder=\"搜索消息或发送者…\">");
        w.write("<button class=\"btn\" id=\"dm\">深色</button></div></header><main>");

        SimpleDateFormat dfDate = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        SimpleDateFormat dfTime = new SimpleDateFormat("HH:mm", Locale.US);
        String lastDate = "";
        if (cb != null) cb.onProgress("正在生成消息内容…", 0, totalMsgs, 0);
        for (int i = 0; i < totalMsgs; i++) {
            if (cb != null && ((i + 1) == totalMsgs || ((i + 1) % 100 == 0))) {
                cb.onProgress("正在生成消息内容…", i + 1, totalMsgs, 0);
            }
            JSONObject m = msgs.optJSONObject(i); if (m == null) continue;
            long ts = m.optLong("ts", 0);
            String dStr = ts > 0 ? dfDate.format(new Date(ts * 1000L)) : "未知日期";
            if (!dStr.equals(lastDate)) {
                lastDate = dStr;
                w.write("<div class=\"dsep\"><span>"); w.write(esc(dStr)); w.write("</span></div>");
            }
            boolean isMe = m.optBoolean("self", false);
            JSONObject s = m.optJSONObject("sender");
            String suin = s == null ? "" : s.optString("uin", "");
            String suid = s == null ? "" : s.optString("uid", "");
            JSONObject mem = !suin.isEmpty() ? memByUin.get(suin) : null;
            if (mem == null && !suid.isEmpty()) mem = memByUid.get(suid);
            String sname = "";
            if (mem != null) {
                sname = mem.optString("card", "");
                if (sname.isEmpty()) sname = mem.optString("name", "");
            }
            if (sname.isEmpty() && s != null) sname = s.optString("name", "");
            if (sname.isEmpty()) sname = suin.isEmpty() ? "未知" : suin;
            String avRel = (mem != null && !mem.optString("avatar", "").isEmpty()) ? mem.optString("avatar", "") : (suin.isEmpty() ? "" : "avatars/" + suin + ".jpg");
            String init = sname.trim().isEmpty() ? "?" : sname.trim().substring(0, 1).toUpperCase(Locale.ROOT);

            w.write("<div class=\"msg"); if (isMe) w.write(" me"); w.write("\">");
            w.write("<div class=\"av\"");
            if (!avRel.isEmpty()) { w.write(" data-av=\""); w.write(esc(avRel)); w.write("\""); }
            w.write(">"); w.write(esc(init)); w.write("</div>");
            w.write("<div class=\"mcol\">");
            if (!isMe) { w.write("<div class=\"nm\">"); w.write(esc(sname)); w.write("</div>"); }
            w.write("<div class=\"bub\">");
            JSONArray segs = m.optJSONArray("segments");
            if (segs == null || segs.length() == 0) {
                w.write("<div class=\"miss\">"); w.write(m.optBoolean("recalled") ? "消息已撤回" : "空白消息"); w.write("</div>");
            } else {
                writeSegs(w, segs, dfTime);
            }
            w.write("</div><div class=\"meta\">");
            w.write(ts > 0 ? dfTime.format(new Date(ts * 1000L)) : "");
            if (m.optBoolean("recalled")) w.write(" · 已撤回");
            w.write("</div></div></div>\n");
        }
        w.write("</main><div id=\"lb\"><img id=\"lbi\" alt=\"\"></div>");

        // Embedded deduplicated assets dictionary (streamed in chunks to avoid OOM)
        File sharedMedia = (prof.getParentFile() != null && prof.getParentFile().getParentFile() != null)
                ? new File(prof.getParentFile().getParentFile(), "media") : null;
        java.util.List<String> embedRels = new java.util.ArrayList<>();
        java.util.List<File> embedFiles = new java.util.ArrayList<>();
        for (String rel : assets) {
            if (rel == null || rel.isEmpty() || rel.contains("..") || rel.startsWith("/")) continue;
            File f = new File(prof, rel);
            if (!f.isFile() && sharedMedia != null && rel.startsWith("media/")) {
                File sf = new File(sharedMedia, rel.substring("media/".length()));
                if (sf.isFile()) f = sf;
            }
            if (!f.isFile() || f.length() == 0 || f.length() > 25L * 1024 * 1024) continue;
            if (!mimeOf(f.getName()).startsWith("image/")) continue;
            embedRels.add(rel);
            embedFiles.add(f);
        }
        int totalAssets = embedFiles.size();
        long assetBytes = 0;
        if (cb != null) cb.onProgress("正在内嵌图片资源…", 0, totalAssets, 0);
        w.write("<script>window.__M={};\n");
        w.flush();
        byte[] rawBuf = new byte[18 * 1024]; // exact multiple of 3 for clean chunked base64!
        Base64.Encoder b64 = Base64.getEncoder();
        for (int idx = 0; idx < totalAssets; idx++) {
            String rel = embedRels.get(idx);
            File f = embedFiles.get(idx);
            String mime = mimeOf(f.getName());
            w.write("window.__M["); w.write(JSONObject.quote(rel)); w.write("]=\"data:");
            w.write(mime); w.write(";base64,");
            try (FileInputStream fi = new FileInputStream(f)) {
                int n;
                while ((n = fi.read(rawBuf)) > 0) {
                    assetBytes += n;
                    if (n == rawBuf.length) {
                        w.write(b64.encodeToString(rawBuf));
                    } else {
                        byte[] tail = new byte[n];
                        System.arraycopy(rawBuf, 0, tail, 0, n);
                        w.write(b64.encodeToString(tail));
                    }
                }
            }
            w.write("\";\n");
            if (cb != null && (idx + 1 == totalAssets || ((idx + 1) & 3) == 0)) {
                cb.onProgress("正在内嵌图片资源…", idx + 1, totalAssets, assetBytes);
            }
        }
        w.write("const M=window.__M;\n");
        w.write("document.querySelectorAll('[data-av]').forEach(el=>{const u=M[el.dataset.av];if(u){const i=document.createElement('img');i.src=u;el.textContent='';el.appendChild(i);}});\n");
        w.write("document.querySelectorAll('img[data-src]').forEach(el=>{const u=M[el.dataset.src];if(u){el.src=u;}else{el.remove();}});\n");
        w.write("const lb=document.getElementById('lb'),lbi=document.getElementById('lbi');\n");
        w.write("document.addEventListener('click',e=>{const im=e.target.closest('img.pic');if(im&&im.src){lbi.src=im.src;lb.style.display='flex';}});\n");
        w.write("lb.addEventListener('click',()=>{lb.style.display='none';lbi.removeAttribute('src');});\n");
        w.write("document.getElementById('dm').addEventListener('click',()=>document.body.classList.toggle('dark'));\n");
        w.write("document.getElementById('q').addEventListener('input',e=>{const q=e.target.value.trim().toLowerCase();document.querySelectorAll('.msg').forEach(m=>{m.classList.toggle('hide',!!q&&!m.textContent.toLowerCase().includes(q));});});\n");
        w.write("</script></body></html>");
        w.flush();
        bos.flush();
    }

    private static void collectSegAssets(JSONArray segs, Set<String> out) {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            if ("image".equals(k) && "ok".equals(s.optString("status"))) {
                String f = s.optString("file", "");
                if (!f.isEmpty()) out.add(f);
            } else if ("video".equals(k)) {
                String th = s.optString("thumb", "");
                if (!th.isEmpty()) out.add(th);
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) collectSegAssets(it.optJSONArray("segments"), out);
                }
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null) for (int j = 0; j < inf.length(); j++) {
                    JSONObject in = inf.optJSONObject(j);
                    if (in != null && "ok".equals(in.optString("status"))) {
                        String f = in.optString("file", "");
                        if (!f.isEmpty()) out.add(f);
                    }
                }
            }
        }
    }

    private static void writeSegs(Writer w, JSONArray segs, SimpleDateFormat dfTime) throws Exception {
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            if ("text".equals(k)) {
                w.write("<div class=\"txt\">"); w.write(esc(s.optString("text", ""))); w.write("</div>");
            } else if ("image".equals(k)) {
                String f = s.optString("file", "");
                if ("ok".equals(s.optString("status")) && !f.isEmpty()) {
                    w.write("<img class=\"pic\" loading=\"lazy\" data-src=\""); w.write(esc(f)); w.write("\" alt=\"图片\">");
                } else {
                    w.write("<div class=\"miss\">[图片未缓存或已删除]</div>");
                }
            } else if ("video".equals(k)) {
                String th = s.optString("thumb", "");
                if (!th.isEmpty()) {
                    w.write("<img class=\"pic\" loading=\"lazy\" data-src=\""); w.write(esc(th)); w.write("\" alt=\"视频封面\">");
                }
                w.write("<div class=\"miss\">[视频");
                String vn = s.optString("name", "");
                if (!vn.isEmpty()) { w.write(" · "); w.write(esc(vn)); }
                w.write("]</div>");
            } else if ("reply".equals(k)) {
                w.write("<div class=\"reply\">");
                String sn = s.optString("senderName", "");
                if (!sn.isEmpty()) { w.write("<b>"); w.write(esc(sn)); w.write("</b>: "); }
                String sum = s.optString("summary", "");
                w.write(esc(sum.isEmpty() ? ("回复 #" + s.optLong("seq", 0)) : sum));
                w.write("</div>");
            } else if ("sticker".equals(k)) {
                String f = s.optString("file", "");
                if ("ok".equals(s.optString("status")) && !f.isEmpty()) {
                    w.write("<img class=\"pic\" loading=\"lazy\" data-src=\""); w.write(esc(f)); w.write("\" alt=\"表情包\">");
                } else {
                    String tx = s.optString("text", "");
                    w.write("<div class=\"miss\">[表情包");
                    if (!tx.isEmpty()) { w.write(" · "); w.write(esc(tx)); }
                    w.write("]</div>");
                }
            } else if ("forward".equals(k)) {
                w.write("<details class=\"fwd\"><summary>");
                w.write(esc(s.optString("title", "[聊天记录]")));
                String sum = s.optString("summary", "");
                if (!sum.isEmpty()) { w.write(" · "); w.write(esc(sum)); }
                w.write("</summary><div class=\"fwd-list\">");
                JSONArray items = s.optJSONArray("items");
                if (items != null && items.length() > 0) {
                    for (int j = 0; j < items.length(); j++) {
                        JSONObject it = items.optJSONObject(j); if (it == null) continue;
                        JSONObject sd = it.optJSONObject("sender");
                        String nm = sd == null ? "QQ用户" : sd.optString("name", sd.optString("uin", "QQ用户"));
                        long its = it.optLong("ts", 0);
                        w.write("<div class=\"fi\"><div class=\"nm\">"); w.write(esc(nm));
                        if (its > 0) { w.write(" · "); w.write(dfTime.format(new Date(its * 1000L))); }
                        w.write("</div>");
                        writeSegs(w, it.optJSONArray("segments"), dfTime);
                        w.write("</div>");
                    }
                } else {
                    JSONArray pv = s.optJSONArray("preview");
                    if (pv != null) for (int j = 0; j < pv.length(); j++) {
                        w.write("<div class=\"nm\">"); w.write(esc(pv.optString(j, ""))); w.write("</div>");
                    }
                }
                JSONArray inf = s.optJSONArray("inferred");
                if (inf != null && inf.length() > 0) {
                    for (int j = 0; j < inf.length(); j++) {
                        JSONObject in = inf.optJSONObject(j);
                        if (in != null && "ok".equals(in.optString("status")) && !in.optString("file", "").isEmpty()) {
                            w.write("<img class=\"pic\" loading=\"lazy\" data-src=\""); w.write(esc(in.optString("file", ""))); w.write("\" alt=\"推断图片\">");
                        }
                    }
                }
                w.write("</div></details>");
            } else if ("face".equals(k)) {
                w.write("<div class=\"txt\">[表情");
                String tx = s.optString("text", "");
                if (!tx.isEmpty()) { w.write(" "); w.write(esc(tx)); }
                w.write("]</div>");
            } else if ("system".equals(k)) {
                w.write("<div class=\"miss\">"); w.write(esc(s.optString("text", "系统消息"))); w.write("</div>");
            } else {
                w.write("<div class=\"miss\">["); w.write(esc(k)); w.write("]</div>");
            }
        }
    }

    private static String mimeOf(String name) {
        String l = name.toLowerCase(Locale.US);
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".gif")) return "image/gif";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        return "application/octet-stream";
    }

    private static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == '\'') sb.append("&#39;");
            else sb.append(c);
        }
        return sb.toString();
    }
}
