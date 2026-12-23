# qq-vault（QQ 群聊镜像 App）

- 目的：把用户 QQ 群聊（含合并转发、图片、头像/头像框）只读镜像进独立 Android App 私密存储，提供聊天/图墙视图与可扩展主题。
- 入口：浏览器预览 `scripts/dev_server.py`（服务 `app/assets/web` 与 `data/preview`）；Android 构建 `app/build.sh`；核心后端在 `app/java/com/qqvault/app/`。
- 产出位置：APK 放 `<output-dir>/`；数据只读副本在 `data/raw/`（不入 git）。
- 禁止事项：不删除/改写 QQ 原始缓存与数据库；不把用户聊天数据/密钥提交进 git；不把媒体放进系统相册。
