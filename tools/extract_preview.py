#!/usr/bin/env python3
"""Reference extractor: QQ NT DB snapshot -> normalized JSON (for preview & verification).

Not shipped in APK. The Android app implements the same model in Java.
Inputs: data/raw/plain/*.db (decrypted SQLite), data/raw/chat*-stat.txt, data/raw/uid.
Outputs: data/preview/profiles/<uin>/... and data/raw/media_map.tsv
"""
from __future__ import annotations
import json, os, re, html, sqlite3, sys, time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
RAW = ROOT / "data/raw"
PLAIN = RAW / "plain"
OUT = ROOT / "data/preview"

# ---------- protobuf wire reader ----------
def vi(b, i):
    v = 0; s = 0
    while True:
        x = b[i]; i += 1; v |= (x & 0x7f) << s
        if x < 0x80: return v, i
        s += 7

def fields(b):
    i = 0; out = []
    n = len(b)
    while i < n:
        tag, i = vi(b, i); f = tag >> 3; w = tag & 7
        if w == 0:
            v, i = vi(b, i); out.append((f, w, v))
        elif w == 1:
            out.append((f, w, b[i:i+8])); i += 8
        elif w == 2:
            ln, i = vi(b, i); out.append((f, w, b[i:i+ln])); i += ln
        elif w == 5:
            out.append((f, w, b[i:i+4])); i += 4
        else:
            raise ValueError(f"wire {w}")
    return out

def fmap(fs):
    d = {}
    for f, w, v in fs:
        d.setdefault(f, []).append(v)
    return d

def one(d, k, default=None):
    v = d.get(k)
    return v[0] if v else default

def s_text(v):
    if v is None: return ""
    if isinstance(v, bytes): return v.decode("utf8", "replace")
    return str(v)

# QQ cache file name rule (from QQDecrypt docs)
_CRC64 = None
def crc64_table():
    global _CRC64
    if _CRC64 is None:
        t = [0] * 256
        for i in range(256):
            bf = i
            for _ in range(8):
                bf = (bf >> 1) ^ -7661587058870466123 if bf & 1 else bf >> 1
            t[i] = bf
        _CRC64 = t
    return _CRC64

def crc64(s):
    t = crc64_table(); v = -1
    for c in s:
        v = t[(ord(c) ^ v) & 255] ^ (v >> 8)
    return v

def cache_name(folder, md5):
    fn = "Cache_" + hex(crc64(f"{folder}:{md5}")).replace("0x", "")
    return fn

def load_cache_sets():
    sets = {}
    for folder, fn in (("chatimg", "chatimg-stat.txt"), ("chatraw", "chatraw-stat.txt"),
                       ("chatthumb", "chatthumb-stat.txt")):
        paths = {}
        p = RAW / fn
        if p.exists():
            for line in p.read_text(errors="replace").splitlines():
                parts = line.split(" ", 2)
                if len(parts) == 3:
                    paths[os.path.basename(parts[2].strip())] = parts[2].strip()
        sets[folder] = paths
    return sets

CACHE = load_cache_sets()

def resolve_media(md5: str, ext: str = ""):
    """Return (quality, source_path) using chatraw > chatimg > chatthumb."""
    if not md5: return None, None
    for folder in ("chatraw", "chatimg", "chatthumb"):
        for m in (md5.upper(), md5.lower()):
            fn = cache_name(folder, m)
            p = CACHE[folder].get(fn)
            if p:
                return folder.replace("chat", ""), p
    return None, None

def media_ext(name: str, default="jpg"):
    if name and "." in name:
        e = name.rsplit(".", 1)[1].lower()
        if re.fullmatch(r"[a-z0-9]{2,5}", e): return e
    return default

# ---------- content parsing ----------
def parse_meta(s):
    try:
        return json.loads(s)
    except Exception:
        return {}

def parse_content(sf) -> dict:
    """sf: list of (field, wire, value) of one MsgContent."""
    d = fmap(sf)
    ct = one(d, 45002)
    if ct == 1:
        return {"k": "text", "text": s_text(one(d, 45101, b""))}
    if ct == 2:
        md5 = one(d, 45406, b"")
        md5 = md5.hex() if isinstance(md5, bytes) else s_text(md5)
        name = s_text(one(d, 45402, b""))
        q, src = resolve_media(md5, media_ext(name))
        seg = {
            "k": "image", "md5": md5, "name": name,
            "w": one(d, 45411, 0), "h": one(d, 45412, 0),
            "size": one(d, 45405, 0),
            "quality": q or "", "status": "ok" if q else "missing",
        }
        if q:
            seg["file"] = f"media/{md5}.{media_ext(name)}"
            seg["_src"] = src
        return seg
    if ct == 5:
        md5 = one(d, 45406, b"")
        md5 = md5.hex() if isinstance(md5, bytes) else s_text(md5)
        name = s_text(one(d, 45402, b""))
        seg = {"k": "video", "md5": md5, "name": name,
               "w": one(d, 45411, 0), "h": one(d, 45412, 0),
               "duration": one(d, 45415, 0), "size": one(d, 45405, 0),
               "status": "hook"}
        return seg
    if ct == 3:
        return {"k": "file", "name": s_text(one(d, 45402, b"")),
                "size": one(d, 45405, 0),
                "md5": (one(d, 45406, b"").hex() if isinstance(one(d, 45406, b""), bytes) else ""),
                "status": "hook"}
    if ct == 8:
        txt = s_text(one(d, 80900, b"")) or s_text(one(d, 80824, b"")) or ""
        return {"k": "system", "text": txt}
    if ct == 10:
        meta = parse_meta(s_text(one(d, 47901, b"")))
        detail = meta.get("meta", {}).get("detail", {})
        news = [x.get("text", "") for x in detail.get("news", []) if isinstance(x, dict)]
        resid = s_text(one(d, 47904, b"")) or detail.get("resid", "") or detail.get("uniseq", "")
        return {"k": "forward", "resid": resid, "title": meta.get("desc") or meta.get("prompt") or "[聊天记录]",
                "preview": news[:6], "source": detail.get("source", ""), "summary": detail.get("summary", ""),
                "items": [], "status": "items"}
    if ct == 16:
        xml = s_text(one(d, 48602, b""))
        brief = ""
        m = re.search(r'brief="([^"]*)"', xml)
        if m: brief = html.unescape(m.group(1))
        title = ""
        m2 = re.search(r'<title>(.*?)</title>', xml)
        if m2: title = html.unescape(m2.group(1))
        return {"k": "forward", "resid": s_text(one(d, 48601, b"")),
                "title": title or "[旧版合并转发]", "preview": [brief] if brief else [],
                "source": "", "summary": brief, "items": [], "status": "preview-only"}
    if ct == 7:
        return {"k": "reply",
                "seq": one(d, 47402, 0), "ts": one(d, 47404, 0) or one(d, 47403, 0),
                "targetId": one(d, 47422, 0), "summary": s_text(one(d, 47413, b""))}
    if ct == 6:
        return {"k": "face", "id": one(d, 47601, 0), "text": s_text(one(d, 47602, b""))}
    if ct == 4:
        return {"k": "voice", "status": "hook"}
    if ct == 9:
        return {"k": "redpacket", "status": "hook"}
    if ct == 11:
        return {"k": "sticker", "status": "hook"}
    return {"k": "unknown", "rawType": ct, "status": "hook"}

def parse_segments(blob, forward_ctx):
    """blob = MsgBody (repeated 40800 -> MsgContent)."""
    segs = []
    if not blob: return segs
    for f, w, v in fields(blob):
        if f != 40800: continue
        seg = parse_content(fields(v))
        if seg["k"] == "forward":
            seg = attach_forward_items(seg, forward_ctx)
        segs.append(seg)
    return segs

def parse_forward_content(fields_list):
    """One MsgContent inside 40900 CacheContent.message (single MsgContent, not MsgBody)."""
    d = fmap(fields_list)
    ct = one(d, 45002)
    seg = parse_content(fields_list)
    return seg

def parse_40900(blob):
    """Parse 40900 -> list of forward item dicts."""
    if not blob: return []
    items = []
    try:
        outer = fields(blob)
    except Exception:
        return []
    for f, w, v in outer:
        if f != 40900: continue
        cf = fields(v); cd = fmap(cf)
        item = {
            "id": str(one(cd, 40001, 0)),
            "ts": one(cd, 40050, 0),
            "sender": {
                "uin": one(cd, 40033, 0),
                "uid": s_text(one(cd, 40020, b"")),
                "name": s_text(one(cd, 40093, b"")),
            },
            "segments": [],
        }
        for k, ww, x in cf:
            if k != 40800: continue
            # MsgContent directly
            seg = parse_content(fields(x))
            if seg["k"] == "forward":
                seg = attach_forward_items(seg, None, nested=True)
            item["segments"].append(seg)
        if not item["segments"]:
            item["segments"].append({"k": "unknown", "rawType": one(cd, 40011, 0)})
        items.append(item)
    return items

def attach_forward_items(seg, forward_ctx, nested=False):
    if seg.get("items"):
        return seg
    fwd_blob = forward_ctx
    items = parse_40900(fwd_blob) if fwd_blob else []
    if items:
        seg["items"] = items
        seg["status"] = "items"
    else:
        seg["status"] = "preview-only" if (seg.get("preview") or seg.get("summary")) else "missing"
    return seg

# ---------- media plan ----------
MEDIA_PLAN = {}  # md5 -> (dst ext, src path, quality, name)

def note_media(seg):
    src = seg.pop("_src", None)
    if seg["k"] == "image" and src and seg.get("md5"):
        ext = media_ext(seg.get("name", ""), "jpg")
        MEDIA_PLAN.setdefault(seg["md5"], (ext, src, seg.get("quality", ""), seg.get("name", "")))
    for sub in seg.get("items", []) if seg["k"] == "forward" else []:
        for s2 in sub.get("segments", []):
            note_media(s2)

# ---------- main ----------
def main():
    nt = sqlite3.connect(PLAIN / "nt_msg.db"); nt.row_factory = sqlite3.Row
    gi = sqlite3.connect(PLAIN / "group_info.db"); gi.row_factory = sqlite3.Row
    pi = sqlite3.connect(PLAIN / "profile_info.db"); pi.row_factory = sqlite3.Row

    # account identity
    uin = uid = None
    uid_dir = RAW / "uid"
    if uid_dir.exists():
        for p in uid_dir.iterdir():
            if "###" in p.name:
                uin, uid = p.name.split("###", 1)
    if not uid:
        for r in pi.execute("select * from profile_info_v6 limit 1"):
            uid = r["1000"]; uin = str(r["1002"])
    nickname = ""
    for r in pi.execute("select * from profile_info_v6 where \"1002\"=?", (int(uin),)):
        nickname = r["20002"] or ""
        break

    # groups
    groups = {}
    for r in nt.execute('select distinct "40021" as gid from group_msg_table'):
        gid = str(r["gid"] or "")
        if not gid: continue
        groups[gid] = {"id": gid, "name": "", "members": [], "messages": [], "tsCount": 0}
    for r in gi.execute("select * from group_list"):
        gid = str(r["60001"])
        if gid in groups:
            groups[gid]["name"] = r["60007"] or ""
    owners = {}
    for r in gi.execute("select * from group_detail_info_ver1"):
        owners[str(r["60001"])] = r["60002"] or ""
    for r in gi.execute("select * from group_member3"):
        gid = str(r["60001"])
        if gid in groups:
            uid_m = r["1000"] or ""
            role = "owner" if uid_m and uid_m == owners.get(gid) else ("admin" if r["64010"] == 1 else "member")
            groups[gid]["members"].append({
                "uin": str(r["1002"] or ""), "uid": uid_m,
                "name": r["20002"] or "", "card": r["64003"] or "",
                "role": role, "avatar": f"avatars/{r['1002'] or ''}.jpg",
            })

    for r in nt.execute('select * from group_msg_table order by "40050", "40003", "40001"'):
        gid = str(r["40021"] or "")
        if gid not in groups: continue
        segs = parse_segments(r["40800"], r["40900"])
        sender = {
            "uin": str(r["40033"] or ""), "uid": r["40020"] or "",
            "name": (r["40090"] or "").strip() or (r["40093"] or "").strip() or str(r["40033"] or ""),
        }
        msg = {
            "id": str(r["40001"]), "seq": r["40003"], "ts": r["40050"],
            "sender": sender, "self": sender["uin"] == str(uin) or r["40013"] in (1, 2),
            "type": (segs[0]["k"] if len(segs) == 1 else "mixed") if segs else "empty",
            "segments": segs,
        }
        if r["40850"]: msg["replySeq"] = r["40850"]
        for s in segs: note_media(s)
        groups[gid]["messages"].append(msg)

    OUT.mkdir(parents=True, exist_ok=True)
    prof = OUT / "profiles" / uin
    (prof / "media").mkdir(parents=True, exist_ok=True)
    (prof / "groups").mkdir(parents=True, exist_ok=True)
    index = {"schema": 1, "uin": uin, "uid": uid, "nickname": nickname, "syncedAt": int(time.time()),
             "groups": []}
    for gid, g in groups.items():
        msgs = g["messages"]
        if not msgs: continue
        imgs = 0
        for m in msgs:
            for s in m["segments"]:
                if s["k"] == "image": imgs += 1
        gname = g["name"] or gid
        index["groups"].append({"id": gid, "name": gname, "memberCount": len(g["members"]),
                                "lastTs": max(m["ts"] for m in msgs), "messageCount": len(msgs), "images": imgs})
        payload = {"schema": 1, "id": gid, "name": gname,
                   "members": g["members"], "messages": msgs}
        (prof / "groups" / f"{gid}.json").write_text(json.dumps(payload, ensure_ascii=False), "utf8")
    index["avatar"] = f"avatars/{uin}.jpg"
    for g in index["groups"]:
        g["avatar"] = f"avatars/group_{g['id']}.jpg"
    (prof / "index.json").write_text(json.dumps(index, ensure_ascii=False), "utf8")
    (prof / "avatars").mkdir(parents=True, exist_ok=True)
    (OUT / "settings.json").write_text(json.dumps({"theme": "qq", "view": "chat", "autoSync": False, "autoSyncIntervalMin": 30, "syncRetractions": False}, ensure_ascii=False), "utf8")
    profs = {"schema": 1, "active": uin, "profiles": [{"uin": uin, "nickname": nickname, "uid": uid, "avatar": f"avatars/{uin}.jpg"}]}
    (OUT / "profiles.json").write_text(json.dumps(profs, ensure_ascii=False), "utf8")

    # media plan
    lines = []
    for md5, (ext, src, quality, name) in MEDIA_PLAN.items():
        lines.append("\t".join([md5, ext, quality, name, src]))
    (RAW / "media_map.tsv").write_text("\n".join(lines), "utf8")
    print("profile", uin, uid, "groups", len(index["groups"]), "media", len(MEDIA_PLAN))

if __name__ == "__main__":
    main()
