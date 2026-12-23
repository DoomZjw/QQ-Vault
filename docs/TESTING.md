# 验证记录（离线可复现部分）

数据来源：QQ 9.3.5 Android / Android 16 的本地快照副本（不入库）。

- **SQLCipher 解密**：Java `SqlCipherDecrypt` 在 JVM 上用副本测试（含 WAL 重放），输出 8,798,208 字节，`PRAGMA integrity_check` = ok，`group_msg_table` 1164 行。
- **解析一致性**：Java `QqParser` 与 Python 参考解析器逐条比较 1164 条消息的段结构（文字、图片 md5/尺寸、回复、转发标题/预览/子消息），结果 1164/1164 一致；期间修复了「转发 desc 为空时未回退 prompt」的差异。
- **图片缓存命名**：Java `CacheName` 与 Python 参考实现对比 1455 条媒体映射，1455/1455 一致。
- **Web 界面**：jsdom 自动化（聊天 1164 条 / 210 个日期分隔；图墙 1485 格；转发面板；设置面板；首次空态 + 刷新后恢复）全部通过；手机 Chrome 用真实数据预览确认过聊天流与图墙显示。
- **本地 HTTP 服务**（JVM + 最小 Android 桩）：无 Cookie 403、token 跳转并设 HttpOnly Cookie、主页/静态资源、vault 文件、目录穿越拦截、设置读写、状态接口、主题资源共 11 项全部通过。
- **完整同步管道**（JVM + 假 `su` + sqlite-jdbc 桩 + 模拟媒体树）：一次同步跑通「复制 DB → 解密 → 解析（1 个群、1164 条消息、1241 条转发子消息、2375 个媒体引用）→ 媒体归档（模拟缓存 180 个文件全部命中）→ 写 index/groups/profiles/settings」；二次同步约 0.7s 且幂等（消息数与媒体文件数不变）。
- **撤回处理增强**：源库同 id 消息内容被清空（空白记录）时不覆盖旧内容；`syncRetractions` 开则保留旧内容并标 `recalled=true`，关则保留旧记录不动；源库整条记录消失的同样按该开关处理。重跑完整同步管道测试仍通过。
- **归档导出/导入**（JVM + 桩）：zip 含 manifest/profile/group 与媒体/头像；导入到新账号目录后消息顺序与时间戳保持、媒体与头像写回、index 统计（messageCount/images）正确；导入已改为流式写临时文件再移动，避免大归档占用内存。

## 真机验证（2026-12-23，QQ 9.3.5 / Android 16 / 群藏 1.0）

- 首轮真机同步发现媒体全部显示「图片已过期/未缓存」：排查为 App 的 `su` 进程处于应用挂载命名空间，`/sdcard/Android/data/com.tencent.mobileqq` 不可见（而 `/data/media/0/Android/data/...` 可见）。已把媒体根路径改为 `/data/media/0/...`，并在脚本里同时保留 `/sdcard` 变体做回退。
- 修复后真机同步成功：1 个群、1165 条消息、1473 个媒体文件（938MB，raw/img/thumb 和视频/封面），1496 张图片状态 ok、897 张已过期/未缓存；同步耗时约 45 秒（全量复制），二次同步会跳过已有文件。
- 同步日志持久化到 `vault/last-sync.log`；`am start -n com.qqvault.app/.MainActivity --ez sync true` 可在启动时触发同步（调试用）。
- 真机截图确认聊天界面能正常显示原图、头像、群主标识与 1165 条消息计数；App 内实测：图墙 1496 张（可按发送者筛选）、点开大图（收藏/原图按钮）、设置面板（上次同步时间、自动同步开关、同步撤回开关、主题切换「类原生（Material）」、导出/导入按钮）；导出走系统 SAF 保存对话框，实测生成 971MB zip（1473 条目：1466 媒体 + 4 头像 + manifest/profile/group），manifest 与 group 消息数均 1165，顺序时间不变。
- 主题切换、SAF 保存对话框路径已在 App 内实际验证；归档「导入」按钮的 App 内 SAF 文件选择未点测（导入逻辑在 JVM 上测过：顺序/时间/媒体/头像/统计正确）。

## 尚未完成

- 真机安装 APK、SukiSU 授权 root、在 App 内实际同步一次并回归（需要用户在手机确认卡/手动安装后继续）。
- 头像框真实数据源：本地 QQ 数据库（profile_info_v6 等）未发现头像框/挂件字段（公开字段文档只有头像链接 20004）；QQ 个性装扮页 zb.vip.qq.com 需要登录态 cookie 才能查询，离线镜像无法取得。已做成可用的钩子：UI 自动尝试 `avatars/frame_<QQ号>.png` 叠加，放文件即生效。
- 语音/表情包/红包解析与渲染（目前为占位）；视频会尝试复制 `shortvideo`。
