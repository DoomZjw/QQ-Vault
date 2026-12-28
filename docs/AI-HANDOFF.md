# AI / 开发者接手指南（群藏 / QQVault）

本文档面向参与审查、二次开发或维护本项目的开发者与 AI 助手，说明架构设计、代码地图、关键约束与验证方式。

## 项目概览

- **包名**：`com.qqvault.app`（`minSdk 26`，`targetSdk 29`，不依赖 Gradle）
- **定位**：在已 root 的 Android 设备上，以只读方式流式解密 QQ NT SQLCipher 数据库并归档选定群聊/私聊与媒体至 App 私有目录，通过内置 `127.0.0.1` HTTP 服务 + WebView 提供聊天、媒体图墙、成员视图与多形态导出。
- **数据边界**：不上传聊天与媒体数据；仅头像拉取与用户主动触发检查更新时产生对应只读网络请求；不修改 QQ 原始数据库（仅实验性 QQ 缓存工具可按需操作 `chatpic/`）。

## 构建与运行

需要 JDK 17、Android SDK（`platforms/android-29/android.jar`、`build-tools`、`d8`、`zipalign`、`apksigner`）及系统 `aapt`：

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 产物：app/build/qqvault.apk（首次构建自动生成本地 app/qqvault.keystore，已加入 .gitignore）
```

真机覆盖安装与调试：

```sh
adb install -r app/build/qqvault.apk
adb shell am force-stop com.qqvault.app
adb shell am start -n com.qqvault.app/.MainActivity --ez sync true
```

## 运行时目录结构

所有归档位于 `/data/user/0/com.qqvault.app/files/vault/`：

- `media/`：**全局共享媒体池**（按 MD5 命名 `<md5>.<ext>`、`<md5>_thumb.<ext>` 及画质标记 `<file>.q`，多账号与跨设备同群共用单份最高画质媒体）
- `profiles/<uin>/groups/<gid>.json`：会话消息与成员 JSON
- `profiles/<uin>/index.json` / `avatars/`：会话索引与头像
- `profiles.json` / `settings.json`：账号列表与全局配置
- `last-sync.log`：最近一次同步日志（覆盖写）
- `debug/`：开启调试开关时记录 `sync-history.log`、`task-history.log`、`client-errors.log`、`crash.log`（单文件硬上限 300 KB 滚动裁切，关闭开关即停写）

## 代码地图

### Android / Java (`app/java/com/qqvault/app/`)

- `MainActivity.java`：WebView 容器、系统栏着色、`QQVaultBridge` JS 桥（SAF 导入导出、相册保存、外部视频播放、更新包安装、剪贴板）、返回键委托 `window.qqvaultBack()`、崩溃日志捕获。
- `LocalServer.java`：本地随机端口 HTTP 服务（cookie token 鉴权、Range/ETag 流式媒体、透明回退读取共享媒体池 `vault/media/`）：
  - 同步与会话：`/api/status`、`/api/sync`、`/api/discover-groups`、`/api/discover-status`、`/api/select-groups`
  - 配置与统计：`/api/settings`、`/api/stats`、`/api/ignored-media`
  - 异步任务与维护：`/api/task-status`、`/api/cleanup-inferred`、`/api/reverse-cache`、`/api/dedup-qq-cache`
  - 诊断与更新：`/api/client-log`、`/api/debug-clear`、`/api/app-info`、`/api/check-update`、`/api/download-update`、`/api/update-status`
- `SyncEngine.java`：
  - 多源 UID 发现与零额外密文拷贝流式解密（8 分钟 `sync_plain_cache` 复用避免选群→同步二次解密）
  - 单根路径探测媒体拷贝脚本（`sync_media.sh` 流式回报进度）+ 8 线程并发头像下载
  - 统一任务进度通道（`beginTask`/`updateTask`/`endTask`）
  - 共享媒体池提升（`promoteMediaToShared`）、无拷贝跨账号合并（`crossSync`）
  - 异步整理去重（按本机 QQ 账号 > 活跃账号 > 消息数优先级合并并清理重复群档与旧版分账号媒体）、防重补回 QQ 缓存与精准清理重复反补缓存
- `SqlCipherDecrypt.java`：纯 Java 4 线程并行 512 KB 分块流式 SQLCipher 解密与 WAL 重放，支持零页/锁冲突页旁路。
- `QqParser.java` / `ProtoReader.java`：SQL 侧按选定会话过滤的 `rowid` 分块扫描（无操作 `DatabaseErrorHandler` 容忍单页 `SQLITE_CORRUPT`）；按需嵌套转发还原（避免大库 OOM）；解析回复套框、贴表情、戳一戳灰条、收藏表情与视频。
- `ArchiveZip.java`：`.zip` 归档包流式导入导出（带 `ProgressCb`）；写入共享 `vault/media/`，导入他机同群自动合并至本机现有同群并重算 `self` 方向。
- `HtmlExporter.java`：单文件离线 HTML 阅读包生成器（图片去重分块 Base64 内嵌 + `ProgressCb`）。
- `ArchiveOps.java` / `MediaSaver.java` / `VaultFileProvider.java` / `CacheName.java`：软删与永久忽略（跨账号引用检查）、系统相册导出、外部视频播放器/更新包 `ContentProvider`、QQ `Cache_` CRC64 文件名计算。
- `DebugReport.java`：脱敏诊断 zip（环境、剩余空间、JVM 堆内存、共享媒体与会话统计、日志快照，统一正则脱敏 `u_***` UID）。
- `AppUpdater.java` / `SyncScheduler.java` / `AutoSyncJobService.java` / `BootReceiver.java`：按需 GitHub Releases 更新检查与下载、基于 DB 指纹的后台定时增量同步。

### Web UI (`app/assets/web/`)

- `index.html` / `style.css` / `app.js` / `themes/{qq,native,telegram}.css`：无框架单页前端。
- 关键模块：聊天流（增量分页加载）、媒体图墙（`groupTiles` 统一堆叠合并转发/嵌套转发的图片与视频封面、`openStackPopup` 图文混排）、手势灯箱、分组设置子页（支持返回键逐层回到设置主页）、统一任务进度弹窗（`qqvaultWatchTask`）。

## 关键约束与踩坑记录（修改前必读）

1. **Android SQLite 限制**：
   - 执行 `PRAGMA` 必须用 `rawQuery` 并关闭 `Cursor`，调用 `execSQL("PRAGMA ...")` 在 Android 上会直接抛异常。
   - 打开解密后的 `nt_msg.db` 必须传入空操作 `DatabaseErrorHandler`（`db -> {}`），防止默认处理器在遇到单个坏页时直接删除数据库文件。
   - 查询大表必须使用 `WHERE rowid > ? ORDER BY rowid LIMIT N` 分页并限制 blob 长度，避免 `SQLiteCursor` 触发全表计数或 `CursorWindow` OOM。
2. **大库内存边界**：切勿将未选中会话的 `40900` 转发体全量加载到内存，必须按需检索解析。
3. **QQ 缓存大小写并存**：QQ 9.3.x 同时存在小写与大写 MD5 计算的 `CacheName` 路径；所有读取、补回与去重逻辑都必须同时覆盖大小写路径。
4. **隐私与安全**：切勿提交 `vault/`、keystore、APK 或真实测试账号/群号；任何新日志输出路径都需遵守 `debugEnabled` 开关、大小滚动上限与 UID 脱敏。

## 修改后验证清单

- `node --check app/assets/web/app.js` 与 CSS 括号配对校验
- `ANDROID_SDK=/opt/android-sdk bash app/build.sh` 编译通过，并用 `apksigner verify`、`aapt dump badging` 核对签名与版本号
- 若改动 shell 脚本（`sync_media.sh` / `reverse_cache.sh` / `dedup_qq_cache.sh`），须在 `/tmp` 下用 POSIX `sh` 做边界用例回归测试并清理临时目录
- 提交前检查 `git status` 与 `git diff`，确认无密钥、无真实账号或个人路径泄漏
