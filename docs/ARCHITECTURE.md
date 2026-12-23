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
