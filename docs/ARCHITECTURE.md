# 架构

## 数据流

```
QQ (root) ─ 只读 ─► su 脚本复制 nt_db + uid  ─► app files/sync/（临时）
                                     │
                          SQLCipher 解密 (SqlCipherDecrypt) ─► 明文 sqlite（临时）
                                     │
                                  QqParser ─► 归一化 JSON + 媒体引用清单
                                     │
                root 只读复制 chatraw/chatimg/chatthumb/shortvideo ──► vault/profiles/<uin>/media/
                                     │
                       合并旧归档（撤回开关）、写 index/groups/profiles/settings
                                     │
                       本地 HTTP (LocalServer, 127.0.0.1 + 随机 token cookie)
                                     │
                        WebView 加载 assets/web（或 files/web 覆盖，方便调试）
```

## 扩展点

- **新消息类型**：`QqParser.parseContent()` 按 `45002` contentType 增加分支，输出 Segment；前端 `segHtml()` 增加对应渲染。
- **新主题**：`assets/web/themes/*.css` + `themes/index.json`，只依赖 CSS 变量；布局类可在主题里覆盖。
- **视图**：`assets/web/app.js` 中 `renderChat()` / `renderGallery()` 与 `state.view` 切换；新增视图只需加一个 render 函数和顶栏按钮。
- **同步来源**：`SyncEngine` 目前只读 QQ 自身的数据库；如需接入 PC 导出/备份，可在 `QqParser` 前增加适配器输出相同 JSON 模型。
- **头像框**：模型里预留 `member.frame` / `sender.frame`（相对 `avatars/` 的图片路径），`avatarHtml` 会自动叠加 `.avatar-frame`。

## 安全与隐私

- App 私有目录 `filesDir/vault`，无相册 MediaStore 写入。
- 本地 HTTP 只绑定 127.0.0.1，并要求启动时随机 token 设置的 HttpOnly Cookie，防止其他本机 App 直接读取。
- root 仅用于只读复制 QQ 数据；脚本不写 QQ 目录。
- 数据库解密与解析都在本机内存/临时明文文件完成，临时目录在同步结束后清理。

## 媒体质量与归档导入合并

- 每个已归档媒体的质量写在同目录 `<文件>.q`（`raw`/`video` > `img` > `thumb`；`inferred` 为推断压缩图）。同步脚本在 Java 侧读取 `.q`：已经是最高质量且文件存在的媒体不再生成 shell 探测行，只对较低质量/缺失媒体生成检查源图并升级的命令。
- 导出群归档 `.zip` 除了 `manifest.json`、`profile.json`、`group.json`、媒体/头像外，还包含 `media-index.json`（文件、md5、quality、size、kind）和 `sync-log.txt`。
- 导入时先读入归档的 `media-index.json` / `group.json` 和本地旧 `group.json` / `.q`，按 basename 比较质量：缺失补入；归档更高才覆盖并写 `.q`；相同或更低跳过。消息按消息 id 合并后，再把图片/视频段的 quality 校正为两边最高质量。跨账号 `ensureFiles` 也读取对方 `.q`，只有更高画质才覆盖并同步 sidecar。

## 调试日志

- 设置项 `debugLog`（默认 false）。开启后：同步日志额外记录平台、设置、媒体质量统计和异常堆栈；`SyncEngine.run()` 结束后把本次日志追加到 `vault/debug/sync-history.log`（保留末尾约 300KB 字符）；`LocalServer` 的 `/api/client-log` 记录前端 error/unhandledrejection 到 `debug/client-errors.log`；`MainActivity` 的未捕获异常处理器把 Java 崩溃堆栈写入 `debug/crash.log`。
- 设置里「导出调试日志」通过 SAF 生成 zip：`debug-info.txt`（版本/设备/QQ 版本/路径/设置/各 profile 群与媒体统计）、`settings.json`、`profiles.json`、`last-sync.log`、`sync-history.log`，以及存在时的 `client-errors.log`、`crash.log`。不包含聊天内容、数据库密钥或 QQ 缓存文件。
