# 架构（群藏 / QQVault）

## 数据流

```
QQ (root) ─ 只读 ─► su 流式输出 nt_db ──► 4 线程分块解密 (SqlCipherDecrypt) ─► 明文 sqlite（8 分钟缓存复用）
                                                                                    │
                                             SQL 侧按选定会话过滤的 rowid 分块扫描 (QqParser)
                                                                                    │
                   root 单根探测只读拷贝 chatraw/chatimg/chatthumb/shortvideo ──► vault/media/（全局共享媒体池）
                                                                                    │
                      8 线程并发下载头像 + 增量合并（群聊按 seq 去重、无拷贝跨账号补齐）──► profiles/<uin>/
                                                                                    │
                           本地 HTTP (LocalServer, 127.0.0.1 + 随机 token cookie + Range/ETag)
                                                                                    │
                                WebView 加载 assets/web（支持 files/web 开发覆盖）
```

## 核心设计

- **共享媒体池（`vault/media/`）**：所有账号与跨设备同群共用一份按 MD5 索引的媒体与 `<file>.q` 画质标记（`raw`/`video` > `img` > `thumb`）；`LocalServer`、`VaultFileProvider`、`ArchiveZip`、`HtmlExporter` 与 `SyncEngine` 均透明优先读取 `vault/media/` 并兼容旧版 `profiles/<uin>/media/`。
- **跨设备同群导入合并**：导入 `.zip` 归档包时，若本机已存在同群且导入账号并非本机同步账号，直接将消息与成员合并进本机现有账号的同群（自动重算 `self` 方向），媒体直写 `vault/media/` 且只升不降画质，不生成重复账号与双份媒体。
- **统一异步任务通道**：归档 `.zip` 导入导出、独立离线 `.html` 导出、调试包导出、归档去重清理、补回 QQ 缓存与精准清理 QQ 重复反补缓存统一通过 `SyncEngine` 任务进度状态 + `/api/task-status` 驱动前端实时进度弹窗。
- **大库稳定性**：
  - 零额外密文拷贝流式解密，支持 4 GB+ 大库；
  - `SQLiteDatabase` 使用空操作 `DatabaseErrorHandler` + `rowid` 分块扫描容忍损坏页；
  - 按需检索嵌套转发体，避免把未选中群的 `40900` 载荷加载进内存。

## 扩展点

- **新消息类型**：`QqParser.parseContent()` 按 `45002` contentType 增加分支输出 Segment；前端 `segHtml()` 增加对应渲染。
- **新主题**：`app/assets/web/themes/*.css` + `themes/index.json`，基于 CSS 变量与可选布局覆盖。
- **视图扩展**：`app/assets/web/app.js` 中 `renderChat()` / `renderGallery()` / `renderMembers()` 与 `state.view` 切换。
- **头像框**：数据模型预留 `member.frame` / `sender.frame`（相对 `avatars/` 路径），`avatarHtml` 自动叠加 `.avatar-frame`。

## 安全与隐私

- 归档媒体存于 App 私有目录 `filesDir/vault/media/`，不写入系统相册 MediaStore。
- 本地 HTTP 仅监听 `127.0.0.1` 随机端口，启动时下发随机 token 的 `HttpOnly` Cookie 鉴权。
- 正常同步仅以只读方式读取 QQ 数据库与缓存；临时明文库在退出或过期后清理。
- **调试日志**：`settings.debugLog` 默认关闭；关闭后所有 `vault/debug/*.log`（`sync-history.log`、`task-history.log`、`client-errors.log`、`crash.log`）完全停写，前端错误上报亦停发；开启时单文件硬上限 300 KB 滚动裁切。导出诊断 zip 不含聊天正文与数据库密钥，并统一将 `u_...` UID 正则脱敏为 `u_***`。
