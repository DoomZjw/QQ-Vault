# 数据模型（v1）

每个 QQ 账号一个 profile 目录：`profiles/<uin>/`

- `index.json`：`{schema, uin, uid, nickname, avatar, syncedAt, groups:[{id,name,avatar,memberCount,lastTs,messageCount,images}]}`
- `groups/<gid>.json`：`{schema, id, name, members:[{uin,uid,name,card,role}], messages:[Message]}`
- `media/<md5>.<ext>`：图片/视频等文件，按 md5 去重
- `avatars/<uin>.<ext>` / `avatars/group_<gid>.<ext>`

Message：`{id, seq, ts, sender:{uin,uid,name}, self, type, segments:[Segment], recalled?, reply?}`

Segment 的 `k`：
- `text`：`{text}`
- `image`：`{md5,file,thumb?,w,h,size,quality:"raw|img|thumb",status:"ok|missing",name}`
- `video`：`{md5,file?,thumb?,w,h,duration,size,status}`（预留，后续完整接入）
- `file`：`{name,size,md5,status}`（预留）
- `face`：`{id,text?}`
- `forward`：`{resid,title,preview:[text],source,items:[ForwardItem],status}`；`ForwardItem = {id,ts,sender,segments}`
- `reply`：`{seq,ts,summary,targetId}`
- `system`：`{text}`
- `unknown`：`{rawType}`

同步与撤回：增量合并以 `id` 为键；`settings.syncRetractions` 为 true 时，源库中消失的消息标 `recalled=true`（缺省保留旧记录）。
