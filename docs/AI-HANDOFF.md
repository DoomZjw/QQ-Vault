# AI 接手说明（QQVault / 群藏）

这份文档写给其它 AI（或换一台机器后的自己）：怎么拿到代码、怎么构建、改哪里、怎么验证、哪些不能碰。

## 仓库与访问

- 仓库：`https://github.com/DoomZjw/QQ-Vault`（GitHub，默认分支 `main`）。
- 请勿提交：`vault/`（QQ 数据与聊天内容）、`qqvault.keystore`、本地 APK 与任何个人测试数据。`.gitignore` 之外也请自查 `git status`。
- 多个 AI 并行时各自开分支（例如 `ui/...`、`logic/...`），提交前跑构建与相关测试，更新 `docs/TESTING.md`；合并前由仓库所有者看 diff。

## 项目是什么

Android 应用 `com.qqvault.app`：在已 root 的 Android 手机上只读复制 QQ 的 SQLCipher 数据库并解密，解析群聊/合并转发/图片视频，归档到 App 私有目录，再用本地 HTTP + WebView 提供聊天和图墙界面。App 不联网上传数据；运行时需要 root 读取 QQ 数据库与缓存。

当前 APK 构建约 95KB，不依赖 Gradle；JDK 17 + Android SDK platform/android-29 + build-tools d8/dx 相关工具 + 系统 aapt/v1 + apksigner。

## 构建与安装

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 产物：app/build/qqvault.apk
```

安装到已 root 的测试机后可用以下 adb/shell 命令快速更新与验证：

```sh
adb install -r app/build/qqvault.apk
# 触发一次同步：
adb shell am force-stop com.qqvault.app
adb shell am start -n com.qqvault.app/.MainActivity --ez sync true
```

- 构建不需要联网；签名 keystore 在本机、不入库；更新安装必须同签名。
- 目标 SDK 29，只能用 ≤ API 29 的接口（`minSdk 26`，构建脚本用 `android-29` 平台包）。
- 需要真机验证时：手机已 root + QQ 已登录 + 目标会话在 QQ 中加载过媒体（QQ 数据库路径常量在 `SyncEngine` 顶部）。
- 运行时产物在 `/data/user/0/com.qqvault.app/files/vault/`：`profiles/<uin>/groups/*.json`、`media/`、`index.json`、`last-sync.log`、`debug/*.log`；不要在改动中删除用户已有 vault。

## 代码地图

- `app/java/com/qqvault/app/`
  - `MainActivity.java`：WebView、本地服务和 JS bridge；SAF 导出归档/调试日志、导入归档；返回键处理；崩溃日志注册。
  - `LocalServer.java`：127.0.0.1 随机端口 + token cookie，接口 `/api/status`、`/api/settings`、`/api/sync`、`/api/discover-groups`、`/api/select-groups`、`/api/reverse-cache`、`/api/cleanup-inferred`、`/api/client-log`；vault 静态文件。
  - `SyncEngine.java`：复制/解密/解析流程、媒体复制脚本生成、质量 sidecar、头像、合并写归档、跨账号补齐、嵌套推断、状态/日志/调试历史。
  - `QqParser.java`：protobuf 解析（`ProtoReader`）；图片/视频/转发/旧版转发；`collectAllReferencedImageMd5s` 扫描 nt_msg.db 各聊天表用于推断排除。
  - `SqlCipherDecrypt.java`：SQLCipher 解密与 WAL 重放（纯 Java）。
  - `ArchiveZip.java`：单群导出/导入；`media-index.json` 与质量感知合并。
  - `ArchiveOps.java`：删除/永久删除/清理推断；`MediaSaver.java`；`CacheName.java`（QQ 缓存名）；`SyncScheduler`/`AutoSyncJobService`/`BootReceiver`：后台同步；`DebugReport.java`：调试 zip。
- `app/assets/web/`：无框架前端；`index.html`、`style.css`、`app.js`、`themes/`。UI 需求主要改这里（注意 `app.js` 很长，先搜函数名：`renderChat`、`renderGallery`、`openSettings`、`openLightbox`、`doSync`、`pollSync`、`overlayPush` 等）。
- `docs/`：`ARCHITECTURE.md`（数据流/扩展点）、`DATA-MODEL.md`（JSON 模型）、`TESTING.md`（真机与 JVM 记录）。改行为请同步更新。

## 验证清单

- 通用：`ANDROID_SDK=/opt/android-sdk bash app/build.sh` + `node --check app/assets/web/app.js`。
- 逻辑：同步后看 `files/vault/last-sync.log` 的耗时/计数/错误；设置 → 导出调试日志 zip 含 `last-sync.log`、`sync-history.log`；嵌套/排除/质量升级等改动最好写 JVM 临时桩测试（stub `android.content.Context`、`android.database.Cursor`、`android.database.sqlite.SQLiteDatabase`、`android.os.Process/Build`，加 org.json 78KB jar），跑完删除 `/tmp` 测试目录。
- 前端：真机或本地预览验证，改完清理临时测试文件。
- 不要在输出中记录 QQ 数据库密钥/解密 token；不要外传用户聊天内容；调试日志已明确不含密钥。

## 已知空缺（可以继续做）

- 增量同步：目前每次完整复制/解密/解析数据库（约 0.2 秒），可加“数据库未变化跳过整轮”的检测。
- 嵌套推断排除：`guild_msg.db`（频道）、`collection.db`（收藏）、QQ空间尚未纳入；查看原图 chatraw 的嵌套推断按用户要求暂搁置。
- 跨账号质量升级只编译未真机/JVM 验证；导入 SAF 选择流程未真机点测；JS 错误/崩溃日志未制造真实错误点测。
- 真机双账号跨账号补齐仍未点验（JVM 测过部分）。
- 自动同步 JobService 在 Android 16 的实际调度/耗电仍需验证。
- 广告/隐私/字体/主题扩展见 README「主题扩展」。
