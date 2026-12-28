package com.qqvault.app;

import android.database.Cursor;
import android.database.DatabaseErrorHandler;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** Parses decrypted QQ NT databases into the normalized JSON model (see docs/DATA-MODEL.md). */
final class QqParser {
    static String QQ_ROOT = "/data/user/0/com.tencent.mobileqq";
    static String MEDIA_ROOT = "/data/media/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ";

    static final class MediaRef {
        final String md5; String ext = "jpg", name = "", quality = "";
        boolean video;
        final List<String[]> sources = new ArrayList<>(); // {quality, absolutePath}
        MediaRef(String md5) { this.md5 = md5; }
    }

    static final class Result {
        JSONObject profile;
        JSONArray groups = new JSONArray();
        JSONArray fullGroups = new JSONArray();
        Map<String, MediaRef> media = new LinkedHashMap<>();
        Map<String, JSONArray> forwardByResid = new HashMap<>();
        Map<String, JSONArray> forwardByPreview = new HashMap<>();
        Map<String, String> nameByUid = new HashMap<>();
        Map<String, String> nameByUin = new HashMap<>();
        int nestedInlineResolved = 0;
        int nestedResidResolved = 0;
        int nestedPreviewResolved = 0;
        boolean collectMedia = true;
    }

    private static final JSONArray AMBIGUOUS_ITEMS = new JSONArray();

    // ---------- CRC64 (QQ cache file name rule) ----------
    private static long[] crcTable;
    private static long[] crcTable() {
        if (crcTable == null) {
            long[] t = new long[256];
            for (int i = 0; i < 256; i++) {
                long bf = i;
                for (int k = 0; k < 8; k++) bf = (bf & 1) != 0 ? ((bf >>> 1) ^ 0x95AC9329AC4BC9B5L) : (bf >>> 1);
                t[i] = bf;
            }
            crcTable = t;
        }
        return crcTable;
    }
    static String crcCacheName(String folder, String md5) {
        long[] t = crcTable(); long v = -1L;
        String s = folder + ":" + md5;
        for (int i = 0; i < s.length(); i++) v = t[(int) ((s.charAt(i) ^ v) & 255)] ^ (v >>> 8);
        if (v < 0) return "Cache_-" + Long.toHexString(-v);
        return "Cache_" + Long.toHexString(v);
    }
    private static final char[] HEX_CHARS = "0123456789abcdef".toCharArray();
    static String hex(byte[] b) {
        if (b == null || b.length == 0) return "";
        char[] out = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            int v = b[i] & 0xff;
            out[i * 2] = HEX_CHARS[v >>> 4];
            out[i * 2 + 1] = HEX_CHARS[v & 0x0f];
        }
        return new String(out);
    }
    static String suffix(String name) {
        if (name == null) return "";
        int i = name.lastIndexOf('.');
        if (i < 0) return "";
        String e = name.substring(i + 1).toLowerCase();
        return e.matches("[a-z0-9]{2,5}") ? e : "";
    }

    // ---------- content parsing ----------
    static JSONObject parseContent(List<ProtoReader.Field> sfs, Result res, byte[] forwardBlob) {
        return parseContent(sfs, res, forwardBlob, null, 0);
    }

    static JSONObject parseContent(List<ProtoReader.Field> sfs, Result res, byte[] forwardBlob,
                                   List<ProtoReader.Field> nested40900, int depth) {
        Map<Integer, List<ProtoReader.Field>> m = ProtoReader.byNum(sfs);
        long ct = ProtoReader.num(m, 45002, -1);
        JSONObject seg = new JSONObject();
        try {
            if (ct == 1) {
                seg.put("k", "text"); seg.put("text", ProtoReader.str(m, 45101, ""));
            } else if (ct == 2) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                String name = ProtoReader.str(m, 45402, "");
                String fileExt = ProtoReader.str(m, 45419, "");
                String localPath = ProtoReader.str(m, 45812, "");
                String filePath = ProtoReader.str(m, 45403, "");
                long subType = ProtoReader.num(m, 45410, 0);
                if (subType == 0) subType = ProtoReader.num(m, 45414, 0);
                seg.put("k", "image"); seg.put("md5", md5); seg.put("name", name);
                if (!fileExt.isEmpty()) seg.put("ext", fileExt);
                seg.put("w", ProtoReader.num(m, 45411, 0)); seg.put("h", ProtoReader.num(m, 45412, 0));
                seg.put("size", ProtoReader.num(m, 45405, 0));
                seg.put("quality", ""); seg.put("status", "missing");
                String lowerName = name.toLowerCase();
                String lowerPath = (localPath + " " + filePath).toLowerCase();
                boolean isEmoji = subType == 1 || lowerName.endsWith(".gif") || lowerPath.contains("emoji") || lowerPath.contains("diskcache") || lowerPath.contains("fav");
                if (isEmoji) seg.put("isEmoji", true);
                if (!md5.isEmpty()) registerImage(md5, name, fileExt, localPath, filePath, res);
            } else if (ct == 5) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                seg.put("k", "video"); seg.put("md5", md5); seg.put("name", ProtoReader.str(m, 45402, ""));
                seg.put("w", ProtoReader.num(m, 45411, 0)); seg.put("h", ProtoReader.num(m, 45412, 0));
                seg.put("duration", ProtoReader.num(m, 45415, 0)); seg.put("size", ProtoReader.num(m, 45405, 0));
                seg.put("status", "hook");
                if (!md5.isEmpty()) registerVideo(md5, res);
            } else if (ct == 3) {
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                seg.put("k", "file"); seg.put("name", ProtoReader.str(m, 45402, ""));
                seg.put("size", ProtoReader.num(m, 45405, 0));
                seg.put("md5", md5f == null ? "" : md5f.b == null ? "" : hex(md5f.b));
                seg.put("status", "hook");
            } else if (ct == 8) {
                String txt = parseGrayTip(sfs, m, res);
                seg.put("k", "system");
                seg.put("text", txt.isEmpty() ? "系统消息" : txt);
                if (txt.contains("戳") || txt.contains("拍了拍") || txt.contains("拍一拍")) seg.put("subtype", "poke");
                else if (txt.contains("回应") || txt.contains("贴了") || txt.contains("表情")) seg.put("subtype", "reaction");
            } else if (ct == 10 || ct == 16) {
                seg.put("k", "forward");
                if (ct == 10) {
                    String metaStr = ProtoReader.str(m, 47901, "");
                    JSONObject meta = new JSONObject();
                    try { meta = new JSONObject(metaStr); } catch (Exception e) {}
                    JSONObject detail = meta.optJSONObject("meta") instanceof JSONObject
                            ? meta.optJSONObject("meta").optJSONObject("detail") : null;
                    if (detail == null) detail = new JSONObject();
                    JSONArray news = new JSONArray(); JSONArray pv = detail.optJSONArray("news");
                    if (pv != null) for (int i = 0; i < pv.length(); i++) {
                        JSONObject n = pv.optJSONObject(i);
                        if (n != null && n.has("text")) news.put(n.optString("text"));
                    }
                    String resid = ProtoReader.str(m, 47904, "");
                    if (resid.isEmpty()) resid = detail.optString("resid", "");
                    if (resid.isEmpty()) resid = detail.optString("m_resid", "");
                    if (resid.isEmpty()) resid = detail.optString("uniseq", "");
                    if (resid.isEmpty()) resid = detail.optString("fileName", "");
                    seg.put("resid", resid);
                    String title = meta.optString("desc", "");
                    if (title.isEmpty()) title = meta.optString("prompt", "");
                    if (title.isEmpty()) title = "[聊天记录]";
                    seg.put("title", title);
                    seg.put("preview", news);
                    seg.put("source", detail.optString("source", ""));
                    seg.put("summary", detail.optString("summary", ""));
                    seg.put("items", new JSONArray());
                    seg.put("status", "preview-only");
                } else {
                    String xml = ProtoReader.str(m, 48602, "");
                    String brief = "";
                    java.util.regex.Matcher b = java.util.regex.Pattern.compile("brief=\"([^\"]*)\"").matcher(xml);
                    if (b.find()) brief = b.group(1);
                    brief = brief.replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">");
                    java.util.List<String> titles = new java.util.ArrayList<>();
                    java.util.regex.Matcher t = java.util.regex.Pattern.compile("<title[^>]*>(.*?)</title>", java.util.regex.Pattern.DOTALL).matcher(xml);
                    while (t.find()) {
                        String tx = t.group(1).replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'");
                        if (!tx.trim().isEmpty()) titles.add(tx.trim());
                    }
                    String title = titles.isEmpty() ? "" : titles.get(0);
                    JSONArray pv = new JSONArray();
                    for (int i = 1; i < titles.size(); i++) pv.put(titles.get(i));
                    if (pv.length() == 0 && !brief.isEmpty()) pv.put(brief);
                    String resid = ProtoReader.str(m, 48601, "");
                    if (resid.isEmpty()) {
                        java.util.regex.Matcher rm = java.util.regex.Pattern.compile("(?:m_resid|resid|m_fileName)=\"([^\"]+)\"").matcher(xml);
                        if (rm.find()) resid = rm.group(1);
                    }
                    seg.put("resid", resid);
                    seg.put("title", title.isEmpty() ? "[旧版合并转发]" : title);
                    seg.put("preview", pv);
                    seg.put("source", "");
                    seg.put("summary", brief);
                    seg.put("items", new JSONArray());
                    seg.put("status", pv.length() == 0 && title.isEmpty() ? "missing" : "preview-only");
                }
                if (forwardBlob != null && forwardBlob.length > 0) {
                    JSONArray items = parse40900(forwardBlob, res, depth);
                    if (items.length() > 0) {
                        seg.put("items", items);
                        seg.put("status", "items");
                        indexForwardSegment(seg, res);
                    }
                } else if (nested40900 != null && !nested40900.isEmpty()) {
                    JSONArray items = parse40900Fields(nested40900, res, depth);
                    if (items.length() > 0) {
                        seg.put("items", items);
                        seg.put("status", "items");
                        seg.put("resolvedBy", "inline");
                        res.nestedInlineResolved++;
                        indexForwardSegment(seg, res);
                    }
                }
            } else if (ct == 7) {
                seg.put("k", "reply");
                long rMsgId = ProtoReader.num(m, 47401, 0);
                if (rMsgId != 0) seg.put("replyMsgId", String.valueOf(rMsgId));
                seg.put("seq", ProtoReader.num(m, 47402, 0));
                long ts = ProtoReader.num(m, 47404, 0);
                if (ts == 0) ts = ProtoReader.num(m, 47403, 0);
                seg.put("ts", ts);
                long tid = ProtoReader.num(m, 47422, 0);
                seg.put("targetId", tid == 0 ? "" : String.valueOf(tid));
                String sum = ProtoReader.str(m, 47413, "");
                if (sum.isEmpty()) sum = ProtoReader.str(m, 47713, "");
                String sUid = ProtoReader.str(m, 47703, "");
                String sName = ProtoReader.str(m, 47421, "");
                if (sName.isEmpty()) sName = ProtoReader.str(m, 47706, "");
                if (sName.isEmpty()) sName = ProtoReader.str(m, 47705, "");
                if (sName.isEmpty() && !sUid.isEmpty() && res != null) sName = res.nameByUid.getOrDefault(sUid, "");
                if (sum.isEmpty()) {
                    ProtoReader.Field refF = ProtoReader.first(m, 47710);
                    if (refF != null && refF.b != null) sum = extractRefSnippet(refF.b);
                }
                if (!sName.isEmpty()) seg.put("senderName", sName);
                if (!sUid.isEmpty()) seg.put("senderUid", sUid);
                seg.put("summary", sum);
            } else if (ct == 6) {
                seg.put("k", "face");
                seg.put("id", ProtoReader.num(m, 47601, 0));
                String ft = ProtoReader.str(m, 47602, "");
                if (ft.isEmpty()) ft = ProtoReader.str(m, 45815, "");
                if (ft.isEmpty()) ft = ProtoReader.str(m, 80900, "");
                seg.put("text", ft);
                long ftype = ProtoReader.num(m, 47605, 0);
                if (ftype != 0) seg.put("faceType", ftype);
            } else if (ct == 4) {
                seg.put("k", "voice"); seg.put("status", "hook");
            } else if (ct == 9) {
                seg.put("k", "redpacket"); seg.put("status", "hook");
            } else if (ct == 11) {
                seg.put("k", "sticker");
                String txt = ProtoReader.str(m, 80900, "");
                if (txt.isEmpty()) txt = ProtoReader.str(m, 45815, "");
                if (txt.isEmpty()) txt = ProtoReader.str(m, 47602, "");
                if (txt.isEmpty()) txt = ProtoReader.str(m, 45402, "");
                seg.put("text", txt);
                ProtoReader.Field md5f = ProtoReader.first(m, 45406);
                String md5 = md5f == null ? "" : hex(md5f.b);
                String localPath = ProtoReader.str(m, 45812, "");
                String filePath = ProtoReader.str(m, 45403, "");
                String name = ProtoReader.str(m, 45402, "");
                String fileExt = ProtoReader.str(m, 45419, "");
                if (!md5.isEmpty()) {
                    seg.put("md5", md5);
                    if (!name.isEmpty()) seg.put("name", name);
                    if (!fileExt.isEmpty()) seg.put("ext", fileExt);
                    registerImage(md5, name, fileExt, localPath, filePath, res);
                }
                seg.put("status", "hook");
            } else if (ct == 21) {
                seg.put("k", "system");
                String desc = ProtoReader.str(m, 48153, "");
                if (desc.isEmpty()) desc = ProtoReader.str(m, 48157, "");
                long dur = ProtoReader.num(m, 48152, 0);
                if (desc.isEmpty()) desc = dur > 0 ? ("通话 · " + Math.round(dur / 1000.0) + " 秒") : "音视频通话";
                seg.put("text", desc);
                seg.put("subtype", "call");
            } else {
                seg.put("k", "unknown"); seg.put("rawType", ct); seg.put("status", "hook");
            }
        } catch (Exception e) {
            try { seg = new JSONObject(); seg.put("k", "unknown"); seg.put("rawType", ct); seg.put("status", "error"); } catch (Exception ignored) {}
        }
        return seg;
    }

    static void registerImage(String md5, String name, Result res) {
        registerImage(md5, name, "", "", "", res);
    }

    static void registerImage(String md5, String name, String fileExt, String localPath, String filePath, Result res) {
        if (md5 == null || md5.isEmpty() || res == null || !res.collectMedia) return;
        MediaRef r = res.media.get(md5);
        if (r == null) {
            r = new MediaRef(md5);
            r.name = name == null ? "" : name;
            String e = suffix(r.name);
            if (e.isEmpty() && fileExt != null && fileExt.toLowerCase().matches("[a-z0-9]{2,5}")) e = fileExt.toLowerCase();
            if (!e.isEmpty()) r.ext = e;
            String up = md5.toUpperCase();
            String low = md5.toLowerCase();
            for (String folder : new String[]{"chatraw", "chatimg", "chatthumb"}) {
                String fn = CacheName.cacheName(folder, up);
                String sub = fn.length() >= 3 ? fn.substring(fn.length() - 3) : fn;
                r.sources.add(new String[]{folder.replace("chat", ""), MEDIA_ROOT + "/chatpic/" + folder + "/" + sub + "/" + fn});
                String fnLow = CacheName.cacheName(folder, low);
                if (!fnLow.equals(fn)) {
                    String subLow = fnLow.length() >= 3 ? fnLow.substring(fnLow.length() - 3) : fnLow;
                    r.sources.add(new String[]{folder.replace("chat", ""), MEDIA_ROOT + "/chatpic/" + folder + "/" + subLow + "/" + fnLow});
                }
            }
            // Custom/favorite emoji & sticker fallback cache locations on QQ Android
            r.sources.add(new String[]{"img", MEDIA_ROOT + "/diskcache/" + md5});
            r.sources.add(new String[]{"img", MEDIA_ROOT + "/diskcache/" + up});
            r.sources.add(new String[]{"img", MEDIA_ROOT + "/Emoji/" + md5});
            res.media.put(md5, r);
        }
        // If QQ DB recorded an explicit local cache path (45812 / 45403), add it as an extra source
        if (localPath != null && localPath.startsWith("/") && !localPath.contains("..")) {
            r.sources.add(new String[]{"img", localPath});
        }
        if (filePath != null && filePath.startsWith("/") && !filePath.contains("..") && !filePath.equals(localPath)) {
            r.sources.add(new String[]{"img", filePath});
        }
    }

    private static String extractRefSnippet(byte[] refBytes) {
        try {
            Map<Integer, List<ProtoReader.Field>> rm = ProtoReader.byNum(ProtoReader.parse(refBytes));
            long rct = ProtoReader.num(rm, 45002, -1);
            if (rct == 1) return ProtoReader.str(rm, 45101, "");
            if (rct == 2) return "[图片]";
            if (rct == 5) return "[视频]";
            if (rct == 6) { String ft = ProtoReader.str(rm, 47602, ""); return ft.isEmpty() ? "[表情]" : "[" + ft.replaceFirst("^/", "") + "]"; }
            if (rct == 10 || rct == 16) return "[聊天记录]";
            if (rct == 11) { String mt = ProtoReader.str(rm, 80900, ""); return mt.isEmpty() ? "[表情包]" : mt; }
            if (rct == 3) return "[文件] " + ProtoReader.str(rm, 45402, "");
            if (rct == 4) return "[语音]";
            String t = ProtoReader.str(rm, 45101, "");
            if (!t.isEmpty()) return t;
        } catch (Exception ignored) {}
        return "";
    }

    static String resolveName(Result res, String uid, String uin, String fallback) {
        if (fallback != null && !fallback.trim().isEmpty() && !fallback.trim().startsWith("u_")) return fallback.trim();
        if (res != null) {
            for (String key : new String[]{uid, uin}) {
                if (key == null || key.isEmpty()) continue;
                String n = res.nameByUid.get(key);
                if (n != null && !n.isEmpty()) return n;
                n = res.nameByUin.get(key);
                if (n != null && !n.isEmpty()) return n;
            }
        }
        if (fallback != null && !fallback.trim().isEmpty()) return fallback.trim();
        return (uin != null && !uin.isEmpty()) ? uin : (uid == null ? "" : uid);
    }

    private static String decodeFaceEmoji(String typeStr, String idStr) {
        if (idStr == null || idStr.isEmpty()) return "";
        try {
            int id = Integer.parseInt(idStr.trim());
            int type = (typeStr == null || typeStr.isEmpty()) ? 1 : Integer.parseInt(typeStr.trim());
            if (type == 2 || id > 1000) {
                return new String(Character.toChars(id));
            }
            switch (id) {
                case 0: return "😮"; case 1: return "😒"; case 2: return "😍"; case 3: return "😳"; case 4: return "😎";
                case 5: return "😢"; case 6: return "😊"; case 7: return "🤐"; case 8: return "😴"; case 9: return "😭";
                case 10: return "😅"; case 11: return "😡"; case 12: return "😜"; case 13: return "😁"; case 14: return "🙂";
                case 15: return "😞"; case 16: return "😎"; case 18: return "😫"; case 19: return "🤮"; case 20: return "🤭";
                case 21: return "🥰"; case 22: return "🙄"; case 23: return "😤"; case 24: return "😋"; case 25: return "😪";
                case 26: return "😱"; case 27: return "😓"; case 28: return "😄"; case 29: return "😌"; case 30: return "💪";
                case 32: return "❓"; case 33: return "🤫"; case 34: return "😵"; case 37: return "💀"; case 38: return "🔨";
                case 39: return "👋"; case 42: return "❤️"; case 46: return "🐷"; case 49: return "🤗"; case 53: return "🎂";
                case 54: return "⚡"; case 55: return "💣"; case 59: return "💩"; case 60: return "☕"; case 63: return "🌹";
                case 64: return "🥀"; case 66: return "❤️"; case 67: return "💔"; case 69: return "🎁"; case 74: return "☀️";
                case 75: return "🌙"; case 76: return "👍"; case 77: return "👎"; case 78: return "🤝"; case 79: return "✌️";
                case 85: return "💋"; case 89: return "🍉"; case 96: return "😰"; case 97: return "😅"; case 99: return "👏";
                case 101: return "😏"; case 104: return "🥱"; case 106: return "🥺"; case 108: return "😈"; case 109: return "😘";
                case 111: return "🥺"; case 112: return "🔪"; case 113: return "🍺"; case 118: return "🙏"; case 120: return "✊";
                case 122: return "🤟"; case 123: return "🙅"; case 124: return "👌"; case 144: return "🎉"; case 173: return "😭";
                case 174: return "🤷"; case 175: return "😍"; case 178: return "😏"; case 179: return "🐶"; case 182: return "😂";
                case 187: return "👻"; case 212: return "🤔"; case 264: return "🤦"; case 270: return "🤔"; case 271: return "🍉";
                case 273: return "🍋"; case 277: return "🐶"; case 281: return "😆"; case 282: return "🫡"; case 283: return "🤣";
                case 284: return "😐"; case 285: return "🐟"; case 293: return "🐟"; case 294: return "🤩"; case 297: return "🙏";
                case 298: return "🧧"; case 299: return "🐮"; case 306: return "💪"; case 307: return "🐱"; case 315: return "💪";
                case 317: return "🐶"; case 318: return "🙏"; case 319: return "🫶"; case 320: return "🎉"; case 333: return "🎆";
                case 339: return "😋"; case 342: return "🥲"; case 344: return "🤡"; case 350: return "🥰"; case 351: return "🔨";
                case 353: return "🙏"; case 354: return "😳"; case 355: return "✌️"; case 356: return "🔥"; case 424: return "🔥";
                default: return "[表情#" + id + "]";
            }
        } catch (Exception e) {
            return "[表情#" + idStr + "]";
        }
    }

    private static String parseGrayTipJson(String raw, Result res) {
        try {
            JSONObject obj = new JSONObject(raw);
            JSONArray items = obj.optJSONArray("items");
            if (items == null) {
                JSONObject data = obj.optJSONObject("data");
                if (data != null) items = data.optJSONArray("items");
            }
            if (items != null && items.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i); if (it == null) continue;
                    String type = it.optString("type", "");
                    String txt = it.optString("txt", it.optString("text", ""));
                    if ("qq".equals(type) || "user".equals(type)) {
                        String nm = resolveName(res, it.optString("uid", ""), it.optString("uin", ""),
                                !txt.isEmpty() ? txt : it.optString("nick", it.optString("nm", "")));
                        if (!nm.isEmpty()) sb.append(nm);
                    } else if ("face".equals(type)) {
                        String em = decodeFaceEmoji(it.optString("faceType", "1"), it.optString("id", it.optString("faceId", "")));
                        if (!em.isEmpty()) sb.append(em);
                    } else if (!txt.isEmpty()) {
                        sb.append(txt);
                    }
                }
                String out = sb.toString().trim();
                if (!out.isEmpty()) return out;
            }
            String content = obj.optString("content", obj.optString("text", obj.optString("prompt", "")));
            if (!content.isEmpty()) return content.trim();
        } catch (Exception ignored) {}
        return "";
    }

    private static String parseGrayTipXml(String xml, Result res) {
        if (xml == null || !xml.contains("<")) return "";
        StringBuilder sb = new StringBuilder();
        // Match ANY XML tag first so unknown/wrapper tags (<gtip>, </gtip>, </face>, etc.) never leak into plain text!
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<(/?)([a-zA-Z0-9_:-]+)([^>]*)>|([^<]+)").matcher(xml);
        while (m.find()) {
            String plain = m.group(4);
            if (plain != null) {
                String t = unescapeXml(plain);
                if (!t.trim().isEmpty()) sb.append(t);
                continue;
            }
            boolean isClose = "/".equals(m.group(1));
            if (isClose) continue;
            String tag = m.group(2);
            String attrs = m.group(3) == null ? "" : m.group(3);
            if ("nor".equalsIgnoreCase(tag) || "url".equalsIgnoreCase(tag)) {
                String txt = xmlAttr(attrs, "txt");
                if (!txt.isEmpty()) sb.append(txt);
            } else if ("qq".equalsIgnoreCase(tag)) {
                String txt = xmlAttr(attrs, "txt");
                if (txt.isEmpty()) txt = xmlAttr(attrs, "nick");
                if (txt.isEmpty()) txt = xmlAttr(attrs, "nm");
                String uin = xmlAttr(attrs, "uin");
                String uid = xmlAttr(attrs, "uid");
                String nm = resolveName(res, uid, uin, txt);
                if (!nm.isEmpty()) sb.append(nm);
            } else if ("face".equalsIgnoreCase(tag)) {
                String ftype = xmlAttr(attrs, "type");
                String fid = xmlAttr(attrs, "id");
                String em = decodeFaceEmoji(ftype, fid);
                if (!em.isEmpty()) sb.append(em);
            } else if ("img".equalsIgnoreCase(tag)) {
                String alt = xmlAttr(attrs, "alt");
                if (!alt.isEmpty()) sb.append(alt);
            }
        }
        return sb.toString().replaceAll("\\s+", " ").trim();
    }

    private static String xmlAttr(String attrs, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b" + key + "=\"([^\"]*)\"").matcher(attrs);
        return m.find() ? unescapeXml(m.group(1)) : "";
    }

    private static String unescapeXml(String s) {
        return s.replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&#39;", "'");
    }

    private static void collectGrayCandidates(List<ProtoReader.Field> fs, List<String> out, int depth) {
        if (fs == null || depth > 4) return;
        for (ProtoReader.Field f : fs) {
            if (f.wire != 2 || f.b == null || f.b.length == 0) continue;
            String s = new String(f.b, StandardCharsets.UTF_8).trim();
            if (s.startsWith("{") && s.endsWith("}") && (s.contains("\"items\"") || s.contains("\"content\"") || s.contains("戳") || s.contains("拍"))) {
                out.add(s);
            } else if (s.contains("<gtip") || s.contains("<nor ") || s.contains("<qq ")) {
                out.add(s);
            } else if (f.num == 48210 || f.num == 48217 || f.num == 48218 || f.num == 80970 || f.num == 80983 || f.num == 47710 || f.num == 80903) {
                try { collectGrayCandidates(ProtoReader.parse(f.b), out, depth + 1); } catch (Exception ignored) {}
            }
        }
    }

    static String parseGrayTip(List<ProtoReader.Field> sfs, Map<Integer, List<ProtoReader.Field>> m, Result res) {
        String j = ProtoReader.str(m, 48271, "").trim();
        if (j.startsWith("{")) {
            String p = parseGrayTipJson(j, res);
            if (!p.isEmpty()) return p;
        }
        String xml = ProtoReader.str(m, 48214, "").trim();
        if (xml.contains("<")) {
            String p = parseGrayTipXml(xml, res);
            if (!p.isEmpty()) return p;
        }
        List<String> cands = new ArrayList<>();
        collectGrayCandidates(sfs, cands, 0);
        for (String c : cands) {
            String p = c.startsWith("{") ? parseGrayTipJson(c, res) : parseGrayTipXml(c, res);
            if (!p.isEmpty()) return p;
        }
        for (int tag : new int[]{80900, 80824, 80941, 80942, 45923, 47713, 47413}) {
            String t = ProtoReader.str(m, tag, "").trim();
            if (t.isEmpty()) continue;
            if (t.startsWith("{")) { String p = parseGrayTipJson(t, res); if (!p.isEmpty()) return p; }
            else if (t.contains("<gtip") || t.contains("<nor ")) { String p = parseGrayTipXml(t, res); if (!p.isEmpty()) return p; }
            else return t;
        }
        return "";
    }

    static JSONArray parseReactions40062(byte[] blob) {
        JSONArray out = new JSONArray();
        if (blob == null || blob.length == 0) return out;
        try {
            for (ProtoReader.Field f : ProtoReader.parse(blob)) {
                if (f.num != 40062 || f.b == null) continue;
                Map<Integer, List<ProtoReader.Field>> sub = ProtoReader.byNum(ProtoReader.parse(f.b));
                String eid = ProtoReader.str(sub, 48301, "").trim();
                long flag = ProtoReader.num(sub, 48302, 1);
                long count = ProtoReader.num(sub, 48303, 0);
                boolean isSelf = ProtoReader.num(sub, 48304, 0) != 0;
                if (!eid.isEmpty() && count > 0) {
                    JSONObject r = new JSONObject();
                    r.put("id", eid);
                    r.put("type", flag);
                    r.put("count", count);
                    if (isSelf) r.put("self", true);
                    out.put(r);
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    static void registerVideo(String md5, Result res) {
        if (md5 == null || md5.isEmpty() || res == null || !res.collectMedia) return;
        String key = md5 + "_v";
        if (res.media.containsKey(key)) return;
        MediaRef r = new MediaRef(md5); r.video = true; r.ext = "mp4"; r.quality = "video";
        r.sources.add(new String[]{"video", MEDIA_ROOT + "/shortvideo/" + md5 + "/" + md5 + ".mp4"});
        r.sources.add(new String[]{"thumb", MEDIA_ROOT + "/shortvideo/thumbs/" + md5 + "_0.png"});
        res.media.put(key, r);
    }

    static JSONArray parseMsgBody(byte[] blob, byte[] fwdBlob, Result res) {
        JSONArray segs = new JSONArray();
        if (blob == null || blob.length == 0) return segs;
        try {
            List<ProtoReader.Field> top = ProtoReader.parse(blob);
            for (ProtoReader.Field f : top) {
                if (f.num != 40800 || f.b == null) continue;
                List<ProtoReader.Field> sf = ProtoReader.parse(f.b);
                segs.put(parseContent(sf, res, fwdBlob));
            }
        } catch (Exception ignored) {}
        return segs;
    }

    static JSONArray parse40900(byte[] blob, Result res) {
        return parse40900(blob, res, 0);
    }

    static JSONArray parse40900(byte[] blob, Result res, int depth) {
        if (blob == null || blob.length == 0 || depth > 6) return new JSONArray();
        try {
            return parse40900Fields(ProtoReader.parse(blob), res, depth);
        } catch (Exception ignored) {
            return new JSONArray();
        }
    }

    static JSONArray parse40900Fields(List<ProtoReader.Field> outer, Result res, int depth) {
        JSONArray items = new JSONArray();
        if (outer == null || outer.isEmpty() || depth > 6) return items;
        try {
            for (ProtoReader.Field f : outer) {
                if (f.num != 40900 || f.b == null) continue;
                List<ProtoReader.Field> cf = ProtoReader.parse(f.b);
                Map<Integer, List<ProtoReader.Field>> cd = ProtoReader.byNum(cf);
                List<ProtoReader.Field> child40900 = cd.get(40900);
                JSONObject item = new JSONObject();
                item.put("id", String.valueOf(ProtoReader.num(cd, 40001, 0)));
                item.put("ts", ProtoReader.num(cd, 40050, 0));
                JSONObject sender = new JSONObject();
                sender.put("uin", String.valueOf(ProtoReader.num(cd, 40033, 0)));
                sender.put("uid", ProtoReader.str(cd, 40020, ""));
                sender.put("name", ProtoReader.str(cd, 40093, ""));
                item.put("sender", sender);
                JSONArray segs = new JSONArray();
                for (ProtoReader.Field k : cf) {
                    if (k.num != 40800 || k.b == null) continue;
                    segs.put(parseContent(ProtoReader.parse(k.b), res, null, child40900, depth + 1));
                }
                if (segs.length() == 0) {
                    JSONObject u = new JSONObject(); u.put("k", "unknown");
                    u.put("rawType", ProtoReader.num(cd, 40011, 0)); u.put("status", "hook");
                    segs.put(u);
                }
                item.put("segments", segs);
                items.put(item);
            }
        } catch (Exception ignored) {}
        return items;
    }

    // ---------- local nested-forward index (resid + strict unique preview signature) ----------
    static String forwardPreviewKey(JSONObject seg) {
        if (seg == null) return null;
        JSONArray pv = seg.optJSONArray("preview");
        if (pv == null || pv.length() < 2) return null;
        StringBuilder norm = new StringBuilder();
        StringBuilder meaningful = new StringBuilder();
        for (int i = 0; i < pv.length() && i < 4; i++) {
            String line = pv.optString(i, "").trim();
            if (line.isEmpty()) continue;
            norm.append(line).append('\n');
            // Strip sender prefix ("xxx:") and generic placeholders to ensure non-trivial text
            int colon = line.indexOf(':');
            if (colon < 0) colon = line.indexOf('：');
            String body = (colon >= 0 && colon < 24) ? line.substring(colon + 1) : line;
            body = body.replace("[图片]", "").replace("[视频]", "").replace("[聊天记录]", "").replace("[表情]", "").replace("[动画表情]", "").trim();
            meaningful.append(body);
        }
        if (meaningful.length() < 8) return null;
        String title = seg.optString("title", "").trim();
        String summary = seg.optString("summary", "").trim();
        return title + "|" + summary + "|" + norm.toString();
    }

    static void indexForwardSegment(JSONObject seg, Result res) {
        if (seg == null || res == null) return;
        JSONArray items = seg.optJSONArray("items");
        if (items == null || items.length() == 0) return;
        String resid = seg.optString("resid", "").trim();
        if (!resid.isEmpty() && !res.forwardByResid.containsKey(resid)) {
            res.forwardByResid.put(resid, items);
        }
        String pk = forwardPreviewKey(seg);
        if (pk != null) {
            JSONArray existing = res.forwardByPreview.get(pk);
            if (existing == null) {
                res.forwardByPreview.put(pk, items);
            } else if (existing != AMBIGUOUS_ITEMS) {
                if (existing.length() != items.length() || !existing.toString().equals(items.toString())) {
                    res.forwardByPreview.put(pk, AMBIGUOUS_ITEMS);
                }
            }
        }
    }

    private static void collectPendingForwards(JSONArray segs, Result res, java.util.Set<String> needResids, java.util.Set<String> needPreviews, int depth) {
        if (segs == null || depth > 6) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            if (!"forward".equals(s.optString("k"))) continue;
            JSONArray items = s.optJSONArray("items");
            if (items == null || items.length() == 0) {
                String resid = s.optString("resid", "").trim();
                if (!resid.isEmpty() && !res.forwardByResid.containsKey(resid)) needResids.add(resid);
                String pk = forwardPreviewKey(s);
                if (pk != null && !res.forwardByPreview.containsKey(pk)) needPreviews.add(pk);
            } else {
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) collectPendingForwards(it.optJSONArray("segments"), res, needResids, needPreviews, depth + 1);
                }
            }
        }
    }

    /** Demand-driven forward scan: ONLY parses 40900 blobs matching unresolved resids/previews needed by selected chats (prevents OOM on 4 GB DBs). */
    private static void indexNeededForwardsFromDb(SQLiteDatabase nt, Result res, java.util.Set<String> needResids, java.util.Set<String> needPreviews) {
        if ((needResids.isEmpty() && needPreviews.isEmpty()) || nt == null) return;
        boolean prevCollect = res.collectMedia;
        res.collectMedia = false;
        int matched = 0;
        try {
            String[] tables = {"group_msg_table", "c2c_msg_table", "c2c_temp_msg_table", "discuss_msg_table", "dataline_msg_table"};
            for (String table : tables) {
                if (needResids.isEmpty() && needPreviews.isEmpty()) break;
                if (!hasColumn(nt, table, "40800") || !hasColumn(nt, table, "40900")) continue;
                String sql = "select rowid,"
                        + "case when \"40900\" is not null and length(\"40900\") > 0 and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                        + "case when \"40900\" is not null and length(\"40900\") > 0 and length(\"40900\") <= 1500000 then \"40900\" else NULL end"
                        + " from \"" + table + "\" where rowid > ? order by rowid limit 6000";
                long lastRowId = 0, maxRowId = queryMaxRowId(nt, table), badStep = 4000;
                int bad = 0;
                while (lastRowId < maxRowId && bad < 60 && (!needResids.isEmpty() || !needPreviews.isEmpty())) {
                    Cursor c = null; int batch = 0;
                    try {
                        c = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                        while (c.moveToNext()) {
                            batch++; lastRowId = c.getLong(0);
                            if (c.isNull(2)) continue;
                            byte[] blob = c.isNull(1) ? null : c.getBlob(1);
                            if (blob == null || blob.length == 0) continue;
                            // Inspect outer 40800 metadata ONLY first (no 40900 parse unless it matches a needed resid or preview!)
                            JSONArray metaSegs = parseMsgBody(blob, null, res);
                            boolean hit = false;
                            for (int i = 0; i < metaSegs.length(); i++) {
                                JSONObject s = metaSegs.optJSONObject(i);
                                if (s == null || !"forward".equals(s.optString("k"))) continue;
                                String r = s.optString("resid", "").trim();
                                String pk = forwardPreviewKey(s);
                                if ((!r.isEmpty() && needResids.contains(r)) || (pk != null && needPreviews.contains(pk))) {
                                    hit = true; break;
                                }
                            }
                            if (!hit) continue;
                            byte[] fwd = c.getBlob(2);
                            if (fwd == null || fwd.length == 0) continue;
                            JSONArray fullSegs = parseMsgBody(blob, fwd, res);
                            for (int i = 0; i < fullSegs.length(); i++) {
                                JSONObject s = fullSegs.optJSONObject(i);
                                if (s == null || !"forward".equals(s.optString("k"))) continue;
                                String r = s.optString("resid", "").trim();
                                String pk = forwardPreviewKey(s);
                                if (!r.isEmpty() && res.forwardByResid.containsKey(r)) needResids.remove(r);
                                if (pk != null && res.forwardByPreview.containsKey(pk)) needPreviews.remove(pk);
                                matched++;
                            }
                        }
                        badStep = 4000;
                        if (batch < 6000) break;
                    } catch (Exception e) {
                        bad++;
                        if (maxRowId == Long.MAX_VALUE) break;
                        lastRowId += badStep;
                        long cap = Math.max(100000L, (maxRowId - lastRowId) / 16L);
                        badStep = Math.min(badStep * 2L, Math.max(4000L, cap));
                    } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
                }
            }
            if (matched > 0) SyncEngine.log("按需跨表匹配嵌套转发 " + matched + " 条");
        } finally {
            res.collectMedia = prevCollect;
        }
    }

    private static void indexArchiveSegs(JSONArray segs, Result res) {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            if (!"forward".equals(s.optString("k"))) continue;
            JSONArray items = s.optJSONArray("items");
            if (items != null && items.length() > 0) {
                indexForwardSegment(s, res);
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) indexArchiveSegs(it.optJSONArray("segments"), res);
                }
            }
        }
    }

    private static void registerMediaFromSegs(JSONArray segs, Result res) {
        if (segs == null) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            String k = s.optString("k");
            if ("image".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty()) registerImage(md5, s.optString("name", ""), res);
            } else if ("video".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty()) registerVideo(md5, res);
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) registerMediaFromSegs(it.optJSONArray("segments"), res);
                }
            }
        }
    }

    /** Resolve nested forwards using global resid index (exact) and unique preview fingerprint across all QQ tables & archived vault. */
    static void resolveNestedForwards(Result res, File vaultDir) {
        if (res == null) return;
        // Also index previously archived forwards across all profiles in vault (handles expired QQ DB rows)
        if (vaultDir != null && vaultDir.isDirectory()) {
            File[] pdirs = new File(vaultDir, "profiles").listFiles();
            if (pdirs != null) for (File pd : pdirs) {
                File[] gfs = new File(pd, "groups").listFiles();
                if (gfs == null) continue;
                for (File gf : gfs) {
                    if (!gf.getName().endsWith(".json")) continue;
                    JSONObject g = SyncEngine.readJson(gf);
                    if (g == null) continue;
                    JSONArray msgs = g.optJSONArray("messages");
                    if (msgs != null) for (int i = 0; i < msgs.length(); i++) {
                        JSONObject m = msgs.optJSONObject(i);
                        if (m != null) indexArchiveSegs(m.optJSONArray("segments"), res);
                    }
                }
            }
        }
        // Now recursively resolve any preview-only forward segments in parsed groups/chats
        for (int i = 0; i < res.fullGroups.length(); i++) {
            JSONObject g = res.fullGroups.optJSONObject(i);
            if (g == null) continue;
            JSONArray msgs = g.optJSONArray("messages");
            if (msgs == null) continue;
            for (int j = 0; j < msgs.length(); j++) {
                JSONObject m = msgs.optJSONObject(j);
                if (m != null) resolveSegs(m.optJSONArray("segments"), res, new java.util.HashSet<>(), 0);
            }
        }
    }

    private static void resolveSegs(JSONArray segs, Result res, java.util.Set<String> visited, int depth) {
        if (segs == null || depth > 6) return;
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.optJSONObject(i); if (s == null) continue;
            if (!"forward".equals(s.optString("k"))) continue;
            String resid = s.optString("resid", "").trim();
            JSONArray items = s.optJSONArray("items");
            boolean empty = items == null || items.length() == 0;
            String addedKey = null;
            if (empty) {
                JSONArray matched = null;
                String by = null;
                if (!resid.isEmpty() && !visited.contains("r:" + resid)) {
                    matched = res.forwardByResid.get(resid);
                    if (matched != null && matched.length() > 0) { by = "resid"; addedKey = "r:" + resid; }
                }
                if (matched == null) {
                    String pk = forwardPreviewKey(s);
                    if (pk != null && !visited.contains("p:" + pk)) {
                        JSONArray cand = res.forwardByPreview.get(pk);
                        if (cand != null && cand != AMBIGUOUS_ITEMS && cand.length() > 0) {
                            matched = cand; by = "preview"; addedKey = "p:" + pk;
                        }
                    }
                }
                if (matched != null) {
                    try {
                        JSONArray copy = new JSONArray(matched.toString());
                        s.put("items", copy);
                        s.put("status", "items");
                        s.put("resolvedBy", by);
                        if ("resid".equals(by)) res.nestedResidResolved++;
                        else res.nestedPreviewResolved++;
                        registerMediaFromSegs(copy, res);
                        items = copy;
                    } catch (Exception ignored) {}
                }
            } else if (!resid.isEmpty()) {
                addedKey = "r:" + resid;
            }
            if (items != null && items.length() > 0) {
                if (addedKey != null) visited.add(addedKey);
                for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.optJSONObject(j);
                    if (it != null) resolveSegs(it.optJSONArray("segments"), res, visited, depth + 1);
                }
                if (addedKey != null) visited.remove(addedKey);
            }
        }
    }

    private static final DatabaseErrorHandler NOOP_ERR = dbObj -> {};

    private static SQLiteDatabase openReadOnlySafe(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            SQLiteDatabase db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY, NOOP_ERR);
            execPragma(db, "PRAGMA cache_size=-16384");
            execPragma(db, "PRAGMA mmap_size=268435456");
            return db;
        } catch (Exception e) { return null; }
    }

    private static void execPragma(SQLiteDatabase db, String sql) {
        Cursor c = null;
        try { c = db.rawQuery(sql, null); if (c != null) c.moveToFirst(); }
        catch (Exception ignored) {}
        finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
    }

    private static long queryMaxRowId(SQLiteDatabase db, String table) {
        Cursor c = null;
        try {
            c = db.rawQuery("select max(rowid) from \"" + table + "\"", null);
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        return Long.MAX_VALUE;
    }

    // ---------- main ----------
    static Result parse(File plainDir, String uin, String uid) throws Exception {
        return parse(plainDir, uin, uid, null, false);
    }

    static Result parse(File plainDir, String uin, String uid, java.util.Set<String> selectedGroups, boolean summaryOnly) throws Exception {
        Result res = new Result();
        JSONObject profile = new JSONObject();
        profile.put("uin", uin); profile.put("uid", uid); profile.put("nickname", "");
        profile.put("avatar", "avatars/" + uin + ".jpg");
        res.profile = profile;

        SQLiteDatabase gi = openReadOnlySafe(new File(plainDir, "group_info.db"));
        SQLiteDatabase pi = openReadOnlySafe(new File(plainDir, "profile_info.db"));
        SQLiteDatabase nt = openReadOnlySafe(new File(plainDir, "nt_msg.db"));
        if (nt == null) throw new RuntimeException("无法打开解密后的 nt_msg.db");
        try {
            // profile map (uid/uin -> nick & optional remark)
            Map<String, String[]> profilesByUid = new HashMap<>();
            Map<String, String[]> profilesByUin = new HashMap<>();
            if (pi != null) {
                boolean hasRemarkCol = hasColumn(pi, "profile_info_v6", "20009");
                Cursor cp = null;
                try {
                    cp = pi.rawQuery("select \"1000\",\"1002\",\"20002\"" + (hasRemarkCol ? ",\"20009\"" : "") + " from profile_info_v6", null);
                    while (cp.moveToNext()) {
                        String puid = cp.isNull(0) ? "" : cp.getString(0);
                        String puin = cp.isNull(1) ? "" : cp.getString(1);
                        String pnick = cp.isNull(2) ? "" : cp.getString(2);
                        String premark = (hasRemarkCol && !cp.isNull(3)) ? cp.getString(3) : "";
                        String[] info = new String[]{puin, puid, pnick, premark};
                        if (!puid.isEmpty()) profilesByUid.put(puid, info);
                        if (!puin.isEmpty()) profilesByUin.put(puin, info);
                        String disp = !premark.trim().isEmpty() ? premark.trim() : pnick.trim();
                        if (!disp.isEmpty()) {
                            if (!puid.isEmpty()) res.nameByUid.put(puid, disp);
                            if (!puin.isEmpty()) res.nameByUin.put(puin, disp);
                        }
                        if (uin.isEmpty() ? uid.equals(puid) : uin.equals(puin)) {
                            if (uin.isEmpty() && !puin.isEmpty() && !"0".equals(puin)) {
                                uin = puin; profile.put("uin", puin); profile.put("avatar", "avatars/" + puin + ".jpg");
                            }
                            if (!pnick.isEmpty()) profile.put("nickname", pnick);
                        }
                    }
                } catch (Exception ignored) {
                } finally { if (cp != null) try { cp.close(); } catch (Exception ignored) {} }
            }
            String selfNick0 = profile.optString("nickname", "");
            if (!uid.isEmpty() && !selfNick0.isEmpty()) res.nameByUid.putIfAbsent(uid, selfNick0);
            if (!uin.isEmpty() && !selfNick0.isEmpty()) res.nameByUin.putIfAbsent(uin, selfNick0);

            // groups + names + members
            Map<String, String> groupNames = new HashMap<>();
            Map<String, String> owners = new HashMap<>();
            Map<String, JSONArray> membersByGid = new HashMap<>();
            if (gi != null) {
                Cursor cg = null;
                try {
                    cg = gi.rawQuery("select \"60001\",\"60007\" from group_list", null);
                    while (cg.moveToNext()) {
                        String gid = cg.getString(0);
                        if (gid != null) groupNames.put(gid, cg.getString(1) == null ? "" : cg.getString(1));
                    }
                } catch (Exception ignored) {
                } finally { if (cg != null) try { cg.close(); } catch (Exception ignored) {} }

                Cursor co = null;
                try {
                    co = gi.rawQuery("select \"60001\",\"60002\" from group_detail_info_ver1", null);
                    while (co.moveToNext()) owners.put(co.getString(0), co.getString(1) == null ? "" : co.getString(1));
                } catch (Exception ignored) {
                } finally { if (co != null) try { co.close(); } catch (Exception ignored) {} }

                Cursor cm = null;
                try {
                    cm = gi.rawQuery("select \"60001\",\"1000\",\"1002\",\"20002\",\"64003\",\"64010\" from group_member3", null);
                    while (cm.moveToNext()) {
                        String gid = cm.getString(0);
                        if (gid == null || gid.isEmpty()) continue;
                        String muid = cm.isNull(1) ? "" : cm.getString(1);
                        String muin = cm.isNull(2) ? "" : cm.getString(2);
                        String mname = cm.isNull(3) ? "" : cm.getString(3);
                        String mcard = cm.isNull(4) ? "" : cm.getString(4);
                        String mdisp = !mcard.trim().isEmpty() ? mcard.trim() : mname.trim();
                        if (!mdisp.isEmpty()) {
                            if (!muid.isEmpty()) res.nameByUid.put(muid, mdisp);
                            if (!muin.isEmpty()) res.nameByUin.put(muin, mdisp);
                        }
                        if (!summaryOnly && selectedGroups != null && !selectedGroups.contains(gid)) continue;
                        JSONArray ma = membersByGid.get(gid);
                        if (ma == null) { ma = new JSONArray(); membersByGid.put(gid, ma); }
                        JSONObject mem = new JSONObject();
                        mem.put("uin", muin); mem.put("uid", muid);
                        mem.put("name", mname); mem.put("card", mcard);
                        boolean admin = false;
                        try { admin = cm.getInt(5) == 1; } catch (Exception ignored) {}
                        String role = (muid.equals(owners.get(gid))) ? "owner" : admin ? "admin" : "member";
                        mem.put("role", role);
                        mem.put("avatar", "avatars/" + muin + ".jpg");
                        ma.put(mem);
                    }
                } catch (Exception ignored) {
                } finally { if (cm != null) try { cm.close(); } catch (Exception ignored) {} }
            }

            if (summaryOnly) {
                parseGroupSummariesFast(nt, groupNames, membersByGid, res);
                parseC2cSummariesFast(nt, uin, uid, profilesByUid, profilesByUin, res);
                return res;
            }

            // Full/selective group_msg_table scan: index-first per selected group (<1s!), with resilient rowid-chunk fallback!
            Map<String, JSONObject> groups = new LinkedHashMap<>();
            boolean has40062 = hasColumn(nt, "group_msg_table", "40062");
            java.util.Set<String> fallbackGids = new java.util.LinkedHashSet<>();
            boolean doFullGroupScan = (selectedGroups == null);
            if (selectedGroups != null) {
                java.util.List<String> selGroupIds = new ArrayList<>();
                for (String s : selectedGroups) if (s != null && !s.startsWith("c2c_")) selGroupIds.add(s);
                for (int giIdx = 0; giIdx < selGroupIds.size(); giIdx++) {
                    String wantGid = selGroupIds.get(giIdx);
                    SyncEngine.phase = "读取群聊 (" + (giIdx + 1) + "/" + selGroupIds.size() + ")";
                    String idxSql = "select rowid,\"40001\",\"40003\",\"40011\",\"40012\",\"40013\",\"40020\",\"40021\",\"40030\",\"40033\",\"40050\",\"40090\",\"40093\","
                            + "case when \"40800\" is not null and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                            + "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end,"
                            + "\"40850\"" + (has40062 ? ",case when length(\"40062\") <= 500000 then \"40062\" else NULL end" : "")
                            + " from group_msg_table where \"40021\"=?";
                    Cursor q = null;
                    try {
                        q = nt.rawQuery(idxSql, new String[]{wantGid});
                        while (q.moveToNext()) {
                            consumeGroupMsgRow(q, has40062, uin, groupNames, membersByGid, groups, res);
                        }
                    } catch (Exception e) {
                        SyncEngine.log("群 " + wantGid + " 索引查询遇到异常，切入分段容错扫描: " + e.getMessage());
                        groups.remove(wantGid);
                        fallbackGids.add(wantGid);
                    } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
                }
            }
            if (doFullGroupScan || !fallbackGids.isEmpty()) {
                java.util.Set<String> scanTargets = doFullGroupScan ? null : fallbackGids;
                String gSql = "select rowid,\"40001\",\"40003\",\"40011\",\"40012\",\"40013\",\"40020\",\"40021\",\"40030\",\"40033\",\"40050\",\"40090\",\"40093\","
                        + "case when \"40800\" is not null and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                        + "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end,"
                        + "\"40850\"" + (has40062 ? ",case when length(\"40062\") <= 500000 then \"40062\" else NULL end" : "")
                        + " from group_msg_table where rowid > ? order by rowid limit 4000";
                long lastRowId = 0, maxRowId = queryMaxRowId(nt, "group_msg_table"), badStep = 2000;
                int gRows = 0, gBad = 0;
                while (lastRowId < maxRowId && gBad < 80) {
                    Cursor q = null; int batch = 0;
                    try {
                        q = nt.rawQuery(gSql, new String[]{String.valueOf(lastRowId)});
                        while (q.moveToNext()) {
                            batch++; gRows++;
                            lastRowId = q.getLong(0);
                            String gid = q.isNull(7) ? "" : q.getString(7);
                            if (gid.isEmpty() && !q.isNull(8)) gid = q.getString(8);
                            if (gid == null || gid.isEmpty()) continue;
                            if (scanTargets != null && !scanTargets.contains(gid)) continue;
                            consumeGroupMsgRow(q, has40062, uin, groupNames, membersByGid, groups, res);
                        }
                        badStep = 2000;
                        if ((gRows % 60000) == 0 && gRows > 0) {
                            SyncEngine.phase = "容错解析群聊消息 (" + (gRows / 10000) + " 万行)";
                        }
                        if (batch < 4000) break;
                    } catch (Exception e) {
                        gBad++;
                        if (gBad <= 3) SyncEngine.log("group_msg_table rowid>" + lastRowId + " 遇到损坏页并跳过: " + e.getMessage());
                        if (maxRowId == Long.MAX_VALUE) break;
                        lastRowId += badStep;
                        long cap = Math.max(100000L, (maxRowId - lastRowId) / 16L);
                        badStep = Math.min(badStep * 2L, Math.max(2000L, cap));
                    } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
                }
                if (gBad > 0) SyncEngine.log("group_msg_table: 已读 " + gRows + " 行（跳过 " + gBad + " 处损坏区间）");
            }

            // group summaries
            for (JSONObject g : groups.values()) {
                JSONArray msgs = g.getJSONArray("messages");
                if (msgs.length() == 0) continue;
                msgs = SyncEngine.sortMessages(msgs);
                g.put("messages", msgs);
                long lastTs = 0; int images = 0;
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.getJSONObject(i);
                    lastTs = Math.max(lastTs, m.optLong("ts", 0));
                    JSONArray segs = m.getJSONArray("segments");
                    for (int j = 0; j < segs.length(); j++) if ("image".equals(segs.getJSONObject(j).optString("k"))) images++;
                }
                JSONObject sum = new JSONObject();
                sum.put("id", g.getString("id")); sum.put("name", g.getString("name"));
                sum.put("chatType", "group");
                sum.put("memberCount", g.getJSONArray("members").length());
                sum.put("lastTs", lastTs); sum.put("messageCount", msgs.length()); sum.put("images", images);
                sum.put("avatar", "avatars/group_" + g.getString("id") + ".jpg");
                g.put("schema", 1);
                g.put("chatType", "group");
                res.groups.put(sum);
                res.fullGroups.put(g);
            }

            // private chats (c2c_msg_table) — only scan if selectedGroups is null or contains at least one c2c_* chat
            boolean wantAnyC2c = (selectedGroups == null);
            if (!wantAnyC2c) for (String s : selectedGroups) if (s != null && s.startsWith("c2c_")) { wantAnyC2c = true; break; }
            if (wantAnyC2c) {
                parseC2cChats(nt, uin, uid, profile.optString("nickname", ""), profilesByUid, profilesByUin, selectedGroups, res);
            }

            // Demand-driven cross-table forward resolution ONLY for unresolved nested forwards actually inside selected chats!
            java.util.Set<String> needResids = new java.util.HashSet<>();
            java.util.Set<String> needPreviews = new java.util.HashSet<>();
            for (int i = 0; i < res.fullGroups.length(); i++) {
                JSONObject g = res.fullGroups.optJSONObject(i);
                JSONArray msgs = g == null ? null : g.optJSONArray("messages");
                if (msgs != null) for (int j = 0; j < msgs.length(); j++) {
                    JSONObject m = msgs.optJSONObject(j);
                    if (m != null) collectPendingForwards(m.optJSONArray("segments"), res, needResids, needPreviews, 0);
                }
            }
            if (!needResids.isEmpty() || !needPreviews.isEmpty()) {
                SyncEngine.phase = "按需关联嵌套转发 (" + (needResids.size() + needPreviews.size()) + " 条)";
                indexNeededForwardsFromDb(nt, res, needResids, needPreviews);
            }
        } finally {
            if (gi != null) try { gi.close(); } catch (Exception e) {}
            if (pi != null) try { pi.close(); } catch (Exception e) {}
            try { nt.close(); } catch (Exception e) {}
        }
        return res;
    }

    private static void consumeGroupMsgRow(Cursor q, boolean has40062, String uin,
                                           Map<String, String> groupNames, Map<String, JSONArray> membersByGid,
                                           Map<String, JSONObject> groups, Result res) {
        try {
            String gid = q.isNull(7) ? "" : q.getString(7);
            if (gid.isEmpty() && !q.isNull(8)) gid = q.getString(8);
            if (gid == null || gid.isEmpty()) return;
            String sUid = q.isNull(6) ? "" : q.getString(6);
            String sUin = q.isNull(9) ? "" : q.getString(9);
            String card = q.isNull(11) ? "" : q.getString(11);
            String nick = q.isNull(12) ? "" : q.getString(12);
            String disp = !card.trim().isEmpty() ? card.trim() : nick.trim();
            if (!disp.isEmpty()) {
                if (!sUid.isEmpty()) res.nameByUid.putIfAbsent(sUid, disp);
                if (!sUin.isEmpty() && !"0".equals(sUin)) res.nameByUin.putIfAbsent(sUin, disp);
            }
            JSONObject g = groups.get(gid);
            if (g == null) {
                g = new JSONObject();
                g.put("id", gid);
                g.put("name", groupNames.getOrDefault(gid, ""));
                g.put("members", membersByGid.containsKey(gid) ? membersByGid.get(gid) : new JSONArray());
                g.put("messages", new JSONArray());
                groups.put(gid, g);
            }
            JSONObject msg = new JSONObject();
            msg.put("id", q.getString(1));
            msg.put("seq", q.isNull(2) ? 0 : q.getLong(2));
            long dir = q.isNull(5) ? 0 : q.getLong(5);
            long ts = q.isNull(10) ? 0 : q.getLong(10);
            JSONObject sender = new JSONObject();
            sender.put("uin", sUin); sender.put("uid", sUid);
            sender.put("name", !disp.isEmpty() ? disp : sUin);
            msg.put("sender", sender);
            msg.put("ts", ts);
            msg.put("self", sUin.equals(uin) || dir == 1 || dir == 2);
            byte[] blob = q.isNull(13) ? null : q.getBlob(13);
            byte[] fwd = q.isNull(14) ? null : q.getBlob(14);
            JSONArray segs = parseMsgBody(blob, fwd, res);
            msg.put("segments", segs);
            String type = segs.length() == 0 ? "empty" : segs.length() == 1 ? segs.getJSONObject(0).optString("k", "unknown") : "mixed";
            msg.put("type", type);
            if (!q.isNull(15) && q.getLong(15) != 0) msg.put("replySeq", q.getLong(15));
            if (has40062 && !q.isNull(16)) {
                JSONArray rx = parseReactions40062(q.getBlob(16));
                if (rx.length() > 0) msg.put("reactions", rx);
            }
            g.getJSONArray("messages").put(msg);
        } catch (Exception ignoredRow) {}
    }

    /** Ultra-fast lightweight group summary scan for "选择要读取的群" (index GROUP BY first, resilient rowid fallback). */
    private static void parseGroupSummariesFast(SQLiteDatabase nt, Map<String, String> groupNames,
                                                Map<String, JSONArray> membersByGid, Result res) {
        Map<String, long[]> stats = new LinkedHashMap<>(); // gid -> [count, lastTs]
        boolean fastOk = false;
        Cursor fc = null;
        try {
            fc = nt.rawQuery("select \"40021\", count(*), max(\"40050\") from group_msg_table where \"40021\" is not null and \"40021\" != '' group by \"40021\"", null);
            while (fc.moveToNext()) {
                String gid = fc.getString(0);
                if (gid == null || gid.isEmpty()) continue;
                stats.put(gid, new long[]{fc.getLong(1), fc.isNull(2) ? 0L : fc.getLong(2)});
            }
            fastOk = !stats.isEmpty();
        } catch (Exception ignored) {
            stats.clear();
        } finally { if (fc != null) try { fc.close(); } catch (Exception ignored) {} }

        if (!fastOk) {
            String sql = "select rowid,\"40021\",\"40030\",\"40050\" from group_msg_table where rowid > ? order by rowid limit 8000";
            long lastRowId = 0, maxRowId = queryMaxRowId(nt, "group_msg_table"), badStep = 4000;
            int bad = 0, rows = 0;
            while (lastRowId < maxRowId && bad < 80) {
                Cursor c = null; int batch = 0;
                try {
                    c = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                    while (c.moveToNext()) {
                        batch++; rows++; lastRowId = c.getLong(0);
                        String gid = c.isNull(1) ? "" : c.getString(1);
                        if (gid.isEmpty() && !c.isNull(2)) gid = c.getString(2);
                        if (gid == null || gid.isEmpty()) continue;
                        long ts = c.isNull(3) ? 0 : c.getLong(3);
                        long[] st = stats.get(gid);
                        if (st == null) { st = new long[]{0, 0}; stats.put(gid, st); }
                        st[0]++; if (ts > st[1]) st[1] = ts;
                    }
                    badStep = 4000;
                    if ((rows % 160000) == 0 && rows > 0) SyncEngine.phase = "读取会话列表 (" + (rows / 10000) + " 万行)";
                    if (batch < 8000) break;
                } catch (Exception e) {
                    bad++;
                    if (maxRowId == Long.MAX_VALUE) break;
                    lastRowId += badStep;
                    long cap = Math.max(100000L, (maxRowId - lastRowId) / 16L);
                    badStep = Math.min(badStep * 2L, Math.max(4000L, cap));
                } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
            }
        }
        for (Map.Entry<String, long[]> en : stats.entrySet()) {
            try {
                String gid = en.getKey(); long[] st = en.getValue();
                JSONObject sum = new JSONObject();
                sum.put("id", gid);
                sum.put("name", groupNames.getOrDefault(gid, ""));
                sum.put("chatType", "group");
                sum.put("memberCount", membersByGid.containsKey(gid) ? membersByGid.get(gid).length() : 0);
                sum.put("lastTs", st[1]);
                sum.put("messageCount", st[0]);
                sum.put("images", 0);
                sum.put("avatar", "avatars/group_" + gid + ".jpg");
                res.groups.put(sum);
            } catch (Exception ignored) {}
        }
    }

    /** Ultra-fast lightweight c2c summary scan for "选择要读取的群/私聊" (reads zero message blobs). */
    private static void parseC2cSummariesFast(SQLiteDatabase nt, String selfUin, String selfUid,
                                              Map<String, String[]> profilesByUid, Map<String, String[]> profilesByUin,
                                              Result res) {
        if (!hasColumn(nt, "c2c_msg_table", "40800")) return;
        boolean has40090 = hasColumn(nt, "c2c_msg_table", "40090");
        boolean has40093 = hasColumn(nt, "c2c_msg_table", "40093");
        String sql = "select rowid,\"40013\",\"40020\",\"40021\",\"40030\",\"40033\",\"40050\","
                + (has40090 ? "\"40090\"" : "''") + "," + (has40093 ? "\"40093\"" : "''")
                + " from c2c_msg_table where rowid > ? order by rowid limit 8000";
        Map<String, long[]> stats = new LinkedHashMap<>();
        Map<String, String[]> peerMeta = new HashMap<>();
        long lastRowId = 0, maxRowId = queryMaxRowId(nt, "c2c_msg_table"), badStep = 4000;
        int bad = 0;
        while (lastRowId < maxRowId && bad < 60) {
            Cursor q = null; int batch = 0;
            try {
                q = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                while (q.moveToNext()) {
                    batch++; lastRowId = q.getLong(0);
                    long dir = q.isNull(1) ? 0 : q.getLong(1);
                    String sUid = q.isNull(2) ? "" : q.getString(2);
                    String peerUid = q.isNull(3) ? "" : q.getString(3);
                    String peerUin = q.isNull(4) ? "" : q.getString(4);
                    String sUin = q.isNull(5) ? "" : q.getString(5);
                    long ts = q.isNull(6) ? 0 : q.getLong(6);
                    if ("0".equals(peerUin)) peerUin = "";
                    if ("0".equals(sUin)) sUin = "";
                    boolean isSelf = (!sUin.isEmpty() && sUin.equals(selfUin)) || (!sUid.isEmpty() && sUid.equals(selfUid)) || dir == 1 || dir == 2;
                    if (peerUin.isEmpty() && !peerUid.isEmpty()) {
                        String[] info = profilesByUid.get(peerUid);
                        if (info != null && info[0] != null && !info[0].isEmpty() && !"0".equals(info[0])) peerUin = info[0];
                    }
                    if (peerUin.isEmpty() && !isSelf && !sUin.isEmpty()) peerUin = sUin;
                    if (peerUid.isEmpty() && !isSelf && !sUid.isEmpty()) peerUid = sUid;
                    String key = !peerUin.isEmpty() ? peerUin : peerUid;
                    if (key.isEmpty()) continue;
                    String cid = "c2c_" + key;
                    long[] st = stats.get(cid);
                    if (st == null) {
                        st = new long[]{0, 0}; stats.put(cid, st);
                        String[] info = !peerUin.isEmpty() ? profilesByUin.get(peerUin) : profilesByUid.get(peerUid);
                        if (info == null && !peerUid.isEmpty()) info = profilesByUid.get(peerUid);
                        String pname = "";
                        if (info != null) pname = (info[3] != null && !info[3].trim().isEmpty()) ? info[3].trim() : (info[2] != null ? info[2].trim() : "");
                        peerMeta.put(cid, new String[]{peerUin, peerUid, pname});
                    }
                    st[0]++; if (ts > st[1]) st[1] = ts;
                    String[] pm = peerMeta.get(cid);
                    if (pm != null && pm[2].isEmpty() && !isSelf) {
                        String card = q.isNull(7) ? "" : q.getString(7);
                        String nick = q.isNull(8) ? "" : q.getString(8);
                        String cand = !card.trim().isEmpty() ? card.trim() : nick.trim();
                        if (!cand.isEmpty()) pm[2] = cand;
                    }
                }
                badStep = 4000;
                if (batch < 8000) break;
            } catch (Exception e) {
                bad++;
                if (maxRowId == Long.MAX_VALUE) break;
                lastRowId += badStep; badStep = Math.min(badStep * 2L, 100000L);
            } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
        }
        for (Map.Entry<String, long[]> en : stats.entrySet()) {
            try {
                String cid = en.getKey(); long[] st = en.getValue();
                String[] pm = peerMeta.get(cid);
                String pUin = pm == null ? "" : pm[0];
                String pName = (pm != null && !pm[2].isEmpty()) ? pm[2] : (!pUin.isEmpty() ? pUin : cid);
                JSONObject sum = new JSONObject();
                sum.put("id", cid); sum.put("name", pName); sum.put("chatType", "c2c");
                sum.put("peerUin", pUin); sum.put("memberCount", 2);
                sum.put("lastTs", st[1]); sum.put("messageCount", st[0]); sum.put("images", 0);
                sum.put("avatar", pUin.isEmpty() ? "" : ("avatars/" + pUin + ".jpg"));
                res.groups.put(sum);
            } catch (Exception ignored) {}
        }
    }

    private static boolean hasColumn(SQLiteDatabase db, String table, String col) {
        Cursor c = null;
        try {
            c = db.rawQuery("PRAGMA table_info(\"" + table + "\")", null);
            while (c.moveToNext()) {
                if (col.equals(c.getString(1))) return true;
            }
        } catch (Exception ignored) {
        } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
        return false;
    }

    private static void parseC2cChats(SQLiteDatabase nt, String selfUin, String selfUid, String selfNick,
                                      Map<String, String[]> profilesByUid, Map<String, String[]> profilesByUin,
                                      java.util.Set<String> selectedGroups, Result res) {
        if (!hasColumn(nt, "c2c_msg_table", "40800")) return;
        boolean has40090 = hasColumn(nt, "c2c_msg_table", "40090");
        boolean has40093 = hasColumn(nt, "c2c_msg_table", "40093");
        boolean has40900 = hasColumn(nt, "c2c_msg_table", "40900");
        boolean has40850 = hasColumn(nt, "c2c_msg_table", "40850");
        String sql = "select rowid,\"40001\",\"40003\",\"40013\",\"40020\",\"40021\",\"40030\",\"40033\",\"40050\","
                + (has40090 ? "\"40090\"" : "''") + ","
                + (has40093 ? "\"40093\"" : "''") + ","
                + "case when \"40800\" is not null and length(\"40800\") <= 1500000 then \"40800\" else NULL end,"
                + (has40900 ? "case when \"40900\" is not null and length(\"40900\") <= 1500000 then \"40900\" else NULL end" : "NULL") + ","
                + (has40850 ? "\"40850\"" : "0")
                + " from c2c_msg_table where rowid > ? order by rowid limit 4000";
        Map<String, JSONObject> chats = new LinkedHashMap<>();
        Map<String, String[]> peerMeta = new HashMap<>(); // chatId -> {peerUin, peerUid, peerName}
        long lastRowId = 0, maxRowId = queryMaxRowId(nt, "c2c_msg_table"), badStep = 2000;
        int bad = 0;
        while (lastRowId < maxRowId && bad < 60) {
            Cursor q = null; int batch = 0;
            try {
                q = nt.rawQuery(sql, new String[]{String.valueOf(lastRowId)});
                while (q.moveToNext()) {
                    batch++; lastRowId = q.getLong(0);
                    try {
                        long dir = q.isNull(3) ? 0 : q.getLong(3);
                        String sUid = q.isNull(4) ? "" : q.getString(4);
                        String peerUid = q.isNull(5) ? "" : q.getString(5);
                        String peerUin = q.isNull(6) ? "" : q.getString(6);
                        String sUin = q.isNull(7) ? "" : q.getString(7);
                        if ("0".equals(peerUin)) peerUin = "";
                        if ("0".equals(sUin)) sUin = "";
                        boolean isSelf = (!sUin.isEmpty() && sUin.equals(selfUin)) || (!sUid.isEmpty() && sUid.equals(selfUid)) || dir == 1 || dir == 2;
                        if (peerUin.isEmpty() && !peerUid.isEmpty()) {
                            String[] info = profilesByUid.get(peerUid);
                            if (info != null && info[0] != null && !info[0].isEmpty() && !"0".equals(info[0])) peerUin = info[0];
                        }
                        if (peerUin.isEmpty() && !isSelf && !sUin.isEmpty()) peerUin = sUin;
                        if (peerUid.isEmpty() && !isSelf && !sUid.isEmpty()) peerUid = sUid;
                        String key = !peerUin.isEmpty() ? peerUin : peerUid;
                        if (key.isEmpty()) continue;
                        String cid = "c2c_" + key;
                        boolean want = (selectedGroups == null || selectedGroups.contains(cid));
                        if (!want) continue;
                        String card = q.isNull(9) ? "" : q.getString(9);
                        String nick = q.isNull(10) ? "" : q.getString(10);

                        JSONObject chat = chats.get(cid);
                        if (chat == null) {
                            chat = new JSONObject();
                            chat.put("schema", 1);
                            chat.put("id", cid);
                            chat.put("chatType", "c2c");
                            chat.put("peerUin", peerUin);
                            chat.put("peerUid", peerUid);
                            chat.put("members", new JSONArray());
                            chat.put("messages", new JSONArray());
                            chats.put(cid, chat);
                            String[] info = !peerUin.isEmpty() ? profilesByUin.get(peerUin) : profilesByUid.get(peerUid);
                            if (info == null && !peerUid.isEmpty()) info = profilesByUid.get(peerUid);
                            String pname = "";
                            if (info != null) {
                                if (info[3] != null && !info[3].trim().isEmpty()) pname = info[3].trim();
                                else if (info[2] != null && !info[2].trim().isEmpty()) pname = info[2].trim();
                            }
                            peerMeta.put(cid, new String[]{peerUin, peerUid, pname});
                        }
                        String[] pm = peerMeta.get(cid);
                        if (pm != null) {
                            if (pm[0].isEmpty() && !peerUin.isEmpty()) { pm[0] = peerUin; chat.put("peerUin", peerUin); }
                            if (pm[1].isEmpty() && !peerUid.isEmpty()) { pm[1] = peerUid; chat.put("peerUid", peerUid); }
                            if (pm[2].isEmpty() && !isSelf) {
                                String cand = !card.trim().isEmpty() ? card.trim() : nick.trim();
                                if (!cand.isEmpty()) pm[2] = cand;
                            }
                        }

                        JSONObject msg = new JSONObject();
                        msg.put("id", q.getString(1));
                        msg.put("seq", q.isNull(2) ? 0 : q.getLong(2));
                        long ts = q.isNull(8) ? 0 : q.getLong(8);
                        JSONObject sender = new JSONObject();
                        String actualUin = isSelf ? selfUin : (!sUin.isEmpty() ? sUin : (pm == null ? "" : pm[0]));
                        String actualUid = isSelf ? selfUid : (!sUid.isEmpty() ? sUid : (pm == null ? "" : pm[1]));
                        String sname = !card.trim().isEmpty() ? card.trim() : !nick.trim().isEmpty() ? nick.trim()
                                : isSelf ? (selfNick.isEmpty() ? selfUin : selfNick)
                                : (pm != null && !pm[2].isEmpty() ? pm[2] : actualUin);
                        sender.put("uin", actualUin);
                        sender.put("uid", actualUid);
                        sender.put("name", sname);
                        msg.put("sender", sender);
                        msg.put("ts", ts);
                        msg.put("self", isSelf);
                        byte[] blob = q.isNull(11) ? null : q.getBlob(11);
                        byte[] fwd = q.isNull(12) ? null : q.getBlob(12);
                        JSONArray segs = parseMsgBody(blob, fwd, res);
                        msg.put("segments", segs);
                        String type = segs.length() == 0 ? "empty" : segs.length() == 1 ? segs.getJSONObject(0).optString("k", "unknown") : "mixed";
                        msg.put("type", type);
                        if (!q.isNull(13) && q.getLong(13) != 0) msg.put("replySeq", q.getLong(13));
                        chat.getJSONArray("messages").put(msg);
                    } catch (Exception ignoredRow) {}
                }
                badStep = 2000;
                if (batch < 4000) break;
            } catch (Exception e) {
                bad++;
                if (bad <= 3) SyncEngine.log("c2c_msg_table rowid>" + lastRowId + " 遇到损坏页并跳过: " + e.getMessage());
                if (maxRowId == Long.MAX_VALUE) break;
                lastRowId += badStep; badStep = Math.min(badStep * 2L, 100000L);
            } finally { if (q != null) try { q.close(); } catch (Exception ignored) {} }
        }

        for (Map.Entry<String, JSONObject> en : chats.entrySet()) {
            try {
                String cid = en.getKey();
                JSONObject chat = en.getValue();
                JSONArray msgs = chat.getJSONArray("messages");
                if (msgs.length() == 0) continue;
                msgs = SyncEngine.sortMessages(msgs);
                chat.put("messages", msgs);
                String[] pm = peerMeta.get(cid);
                String pUin = pm == null ? "" : pm[0];
                String pUid = pm == null ? "" : pm[1];
                String pName = (pm != null && !pm[2].isEmpty()) ? pm[2] : (!pUin.isEmpty() ? pUin : cid);
                chat.put("name", pName);
                JSONArray mems = chat.getJSONArray("members");
                JSONObject mSelf = new JSONObject();
                mSelf.put("uin", selfUin); mSelf.put("uid", selfUid);
                mSelf.put("name", selfNick.isEmpty() ? selfUin : selfNick); mSelf.put("card", "");
                mSelf.put("role", "member"); mSelf.put("avatar", "avatars/" + selfUin + ".jpg");
                mems.put(mSelf);
                if (!pUin.equals(selfUin) || pUin.isEmpty()) {
                    JSONObject mPeer = new JSONObject();
                    mPeer.put("uin", pUin); mPeer.put("uid", pUid);
                    mPeer.put("name", pName); mPeer.put("card", "");
                    mPeer.put("role", "member");
                    mPeer.put("avatar", pUin.isEmpty() ? "" : ("avatars/" + pUin + ".jpg"));
                    mems.put(mPeer);
                }
                long lastTs = 0; int images = 0;
                for (int i = 0; i < msgs.length(); i++) {
                    JSONObject m = msgs.getJSONObject(i);
                    lastTs = Math.max(lastTs, m.optLong("ts", 0));
                    JSONArray segs = m.getJSONArray("segments");
                    for (int j = 0; j < segs.length(); j++) if ("image".equals(segs.getJSONObject(j).optString("k"))) images++;
                }
                JSONObject sum = new JSONObject();
                sum.put("id", cid); sum.put("name", pName); sum.put("chatType", "c2c");
                sum.put("peerUin", pUin);
                sum.put("memberCount", mems.length());
                sum.put("lastTs", lastTs); sum.put("messageCount", msgs.length()); sum.put("images", images);
                sum.put("avatar", pUin.isEmpty() ? "" : ("avatars/" + pUin + ".jpg"));
                res.groups.put(sum);
                res.fullGroups.put(chat);
            } catch (Exception ignored) {}
        }
    }

    /** Collect image md5s referenced by every QQ chat table (all groups + private/discuss etc.) so cache files used elsewhere can be excluded from nested inference. */
    static java.util.Set<String> collectAllReferencedImageMd5s(File plainDir) throws Exception {
        java.util.Set<String> out = new java.util.HashSet<>();
        SQLiteDatabase nt = null;
        try {
            nt = SQLiteDatabase.openDatabase(new File(plainDir, "nt_msg.db").getPath(), null, SQLiteDatabase.OPEN_READONLY);
            for (String table : new String[]{"group_msg_table", "c2c_msg_table", "c2c_temp_msg_table", "discuss_msg_table", "dataline_msg_table"}) {
                Cursor c = null;
                try {
                    c = nt.rawQuery("select \"40800\",\"40900\" from \"" + table + "\"", null);
                    while (c.moveToNext()) {
                        try {
                            byte[] blob = c.isNull(0) ? null : c.getBlob(0);
                            byte[] fwd = c.isNull(1) ? null : c.getBlob(1);
                            collectMsgImages(blob, fwd, out);
                        } catch (Exception ignored) {}
                    }
                } catch (Exception ignored) {
                } finally { if (c != null) try { c.close(); } catch (Exception ignored) {} }
            }
        } finally { if (nt != null) try { nt.close(); } catch (Exception ignored) {} }
        return out;
    }

    private static void collectMsgImages(byte[] blob, byte[] fwd, java.util.Set<String> out) {
        try {
            if (blob != null && blob.length > 0) {
                for (ProtoReader.Field f : ProtoReader.parse(blob)) {
                    if (f.num == 40800 && f.b != null) collectContentImages(ProtoReader.parse(f.b), out);
                }
            }
            if (fwd != null && fwd.length > 0) {
                for (ProtoReader.Field outer : ProtoReader.parse(fwd)) {
                    if (outer.num != 40900 || outer.b == null) continue;
                    for (ProtoReader.Field k : ProtoReader.parse(outer.b)) {
                        if (k.num == 40800 && k.b != null) collectContentImages(ProtoReader.parse(k.b), out);
                    }
                }
            }
        } catch (Exception ignored) {}
    }

    private static void collectContentImages(java.util.List<ProtoReader.Field> fields, java.util.Set<String> out) {
        long ct = 0; byte[] md5 = null;
        for (ProtoReader.Field f : fields) {
            if (f.num == 45002) ct = f.v;
            else if (f.num == 45406 && f.b != null) md5 = f.b;
        }
        if (ct == 2 && md5 != null && md5.length > 0) out.add(hex(md5));
    }

    /** After media copy: mark segments ok if the vault has the file. */
    static void applyMedia(JSONArray messages, File mediaDir, Map<String, String> qualityMap) throws Exception {
        for (int i = 0; i < messages.length(); i++) {
            JSONObject msg = messages.getJSONObject(i);
            walkApply(msg.getJSONArray("segments"), mediaDir, qualityMap);
        }
    }
    private static void walkApply(JSONArray segs, File mediaDir, Map<String, String> qualityMap) throws Exception {
        for (int i = 0; i < segs.length(); i++) {
            JSONObject s = segs.getJSONObject(i);
            String k = s.optString("k");
            if ("image".equals(k) || "sticker".equals(k)) {
                String md5 = s.optString("md5", "");
                if (!md5.isEmpty()) {
                    String name = s.optString("name", "");
                    String ext = suffix(name);
                    if (ext.isEmpty()) ext = s.optString("ext", "");
                    if (ext.isEmpty()) ext = "jpg";
                    File f = new File(mediaDir, md5 + "." + ext);
                    if (!f.exists()) {
                        File alt = SyncEngine.findMediaFile(mediaDir, md5);
                        if (alt != null && alt.isFile() && alt.length() > 0) f = alt;
                    }
                    if (f.exists() && f.length() > 0) {
                        s.put("status", "ok"); s.put("file", "media/" + f.getName());
                        if (qualityMap.containsKey(md5)) {
                            String qv = qualityMap.get(md5);
                            if (qv != null && !qv.isEmpty() && !"exists".equals(qv)) s.put("quality", qv);
                        }
                    }
                }
            } else if ("video".equals(k)) {
                String md5 = s.optString("md5");
                File f = new File(mediaDir, md5 + ".mp4");
                File th = new File(mediaDir, md5 + "_thumb.png");
                boolean hasThumb = th.exists() && th.length() > 0;
                if (hasThumb) s.put("thumb", "media/" + th.getName());
                if (f.exists() && f.length() > 0) {
                    s.put("status", "ok"); s.put("file", "media/" + f.getName());
                } else if (hasThumb) {
                    s.put("status", "thumb");
                } else {
                    s.put("status", "hook");
                }
            } else if ("forward".equals(k)) {
                JSONArray items = s.optJSONArray("items");
                if (items != null) for (int j = 0; j < items.length(); j++) {
                    JSONObject it = items.getJSONObject(j);
                    JSONArray is = it.optJSONArray("segments");
                    if (is != null) walkApply(is, mediaDir, qualityMap);
                }
            }
        }
    }
}
