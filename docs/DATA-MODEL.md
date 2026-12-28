# 数据模型（v1）

私有目录根路径：`/data/user/0/com.qqvault.app/files/vault/`

## 目录布局

- `media/<md5>.<ext>`、`media/<md5>_thumb.<ext>`、`media/<file>.q`：全局共享媒体池（按 MD5 去重，所有账号共用单份最高画质媒体）
- `profiles.json`：`{schema, active, profiles:[{uin, uid, nickname, avatar}]}`
- `settings.json`：全局设置（`theme`, `darkMode`, `view`, `autoSync`, `autoSyncIntervalMin`, `syncRetractions`, `experimentalCrossSync`, `selectedGroups`, `ignoredMedia`, `favorites`, `debugLog`, `lastSyncAt`, `lastDbFingerprint`）
- `profiles/<uin>/index.json`：`{schema, uin, uid, nickname, avatar, syncedAt, groups:[{id, name, chatType, peerUin?, avatar, memberCount, lastTs, messageCount, images, recalled?}]}`
- `profiles/<uin>/groups/<gid>.json`：`{schema, id, name, chatType:"group|c2c", peerUin?, members:[{uin, uid, name, card, role, avatar, frame?}], messages:[Message]}`
- `profiles/<uin>/avatars/<uin>.jpg` / `group_<gid>.jpg`

> 兼容说明：JSON 内媒体引用仍保持相对路径 `"media/<name>"`；读取端优先解析全局共享池 `vault/media/<name>`，兼容回退旧版 `profiles/<uin>/media/<name>`。

## Message 结构

```json
{
  "id": "string",
  "seq": 12345,
  "ts": 1700000000,
  "sender": { "uin": "10001", "uid": "u_...", "name": "昵称", "frame": "" },
  "self": false,
  "type": "text|image|video|forward|mixed|...",
  "segments": [],
  "reactions": [{ "id": "66", "type": 1, "count": 2 }],
  "recalled": false,
  "cross": false
}
```

## Segment 类型（`k`）

- `text`：`{text}`
- `image`：`{md5, file?, name?, w?, h?, size?, quality:"raw|img|thumb", status:"ok|missing|deleted", permanent?}`
- `video`：`{md5, file?, thumb?, name?, w?, h?, duration?, size?, status:"ok|thumb|missing|deleted", permanent?}`
- `sticker`：`{md5?, file?, text?, status:"ok|hook"}`
- `face`：`{id, text?, faceType?}`
- `reply`：`{seq, ts?, targetId?, senderName?, summary?}`
- `forward`：`{resid?, title, preview:[text], source?, summary?, items:[ForwardItem], status:"items|preview-only|missing"}`；`ForwardItem = {id, ts, sender, segments}`（支持多层嵌套）
- `system`：`{text, subtype?}`（如拍一拍/戳一戳灰条、通话提示）
- `voice` / `file` / `redpacket` / `unknown`：占位结构

## 合并与去重规则

- **同机增量同步**：以消息 `id` 合并，保留撤回前旧内容（开启 `syncRetractions` 时对源库消失的消息标记 `recalled=true`）。
- **跨设备 / 跨账号同群合并**：群聊优先按服务端全局 `seq` 去重（私聊 `c2c` 仅在单账号内按 `id` 合并），跨账号补齐的消息标记 `cross=true` 并按目标账号重算 `self`。
- **画质升级**：按 `raw`/`video` (3) > `img` (2) > `thumb` (1) 严格只升不降。
