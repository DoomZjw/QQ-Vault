# 群藏 (QQVault)

把 QQ 群聊（文字、图片、合并转发里的图、发送者头像）**只读**镜像进一个独立 Android App 的私有目录。系统相册看不到这些图片，也不删改 QQ 自己的缓存。

> 个人备份工具，不是 QQ 官方客户端。数据只存在本机；解码逻辑参考了公开的 QQ NT 数据库研究（见文末）。

## 已实现（v1 目标）

- root 只读采集 QQ NT 数据库 + 媒体；**不修改/删除 QQ 缓存**
- SQLCipher 4 数据库解密（含 WAL 重放），纯 Java 实现，无原生依赖
- 解析群聊文字、图片、视频/文件占位、系统消息、**合并转发（含嵌套转发的提示与图片）**
- 发送者头像（QQ 号在线拉取缓存）、群主/管理员标识；**头像框**：本地 QQ 数据库没有存挂件/头像框信息（公开文档 `profile_info_v6` 仅有头像链接 `20004`），QQ 的装扮页需要登录 cookie。模型已预留 `frame` 字段，UI 会自动尝试加载 `avatars/frame_<QQ号>.png` 作为头像框覆盖层（把挂件 PNG 放进归档的 avatars 目录即可生效，无需改代码）。
- 聊天视图 + 图墙/收藏视图切换；点击看大图、收藏
- 三套主题（QQ / 类原生 / Telegram），CSS 变量即可扩展新主题
- 图片查看：左右滑动切换、长按菜单（保存到相册 / 删除 / 永久删除）、图片加载中用原图质量、返回手势先关灯箱/面板而不是退出 App
- 图墙按图片 MD5 堆叠同一张图，右下角显示堆叠数量；可回到底部的悬浮按钮（不在最底部时才显示）
- 首次同步先列出 QQ 里检测到的群，让你勾选要镜像哪些群（之后可在设置里重新选择）
- 图片缺失时提示“先在 QQ 里点开加载一次再同步；也可能已过期”
- 长按删除（下次同步可恢复）与永久删除（写入忽略清单，之后同步不再同步这张图，红色确认提示；QQ 缓存不受影响）
- 实验性：跨账号同群补齐（默认开）：同群号的不同 QQ 账号归档自动合并缺失消息、并用另一账号归档里的同 MD5 图片补齐
- 实验性：反向补 QQ 缓存（默认关）：把归档图片按 CRC64 缓存命名写回 QQ 缓存目录（只补缺失、不删，保留原消息时间戳）
- 手动同步 + 定时后台同步（JobScheduler，可开关）
- 「同步撤回」可开关：开启后源库消失的消息标记为已撤回，关闭则旧记录保留
- 多账号（不同 QQ 号各自一个 profile 目录），可切换
- 群归档导出/导入 `.zip`（消息 JSON + 媒体文件，顺序与时间戳不变）
- 数据全部在 `/data/user/0/com.qqvault.app/files/vault/`，相册不可见

## 预留 hook

- 视频：解析 `contentType=5`，同步时若存在 `shortvideo/<md5>/<md5>.mp4` 与封面则一并归档；否则显示占位
- 语音 `contentType=4`、表情包 `contentType=11`、红包/通话：占位卡片，数据字段已解析
- 头像框：成员/消息模型有 `frame` 字段，UI 会渲染 `avatar-frame` 覆盖层；QQ 侧挂件数据源尚未接入

## 已知限制

- QQ 已经过期且缓存被清理的图片无法恢复（只能镜像本机仍存在的 `chatraw`/`chatimg`/`chatthumb`）
- 旧版合并转发（contentType=16）与嵌套转发通常只有摘要/预览行，没有明细：本地 QQ 数据库不保存嵌套转发的子消息列表（需登录后在线拉取），目前无法离线还原
- 群聊里刚发但还没在 QQ 里点开过的图片不在本地缓存，App 不会联网下载；先在 QQ 里点开一次再同步
- 合并转发里来自其他会话的图片，若 QQ 没缓存则显示「已过期 / 未缓存」
- QQ 版本升级可能改变数据库结构/密钥规则；v1 在 QQ 9.3.5 / Android 16 上验证
- 首次运行调用 `su` 时需要在 SukiSU / KernelSU 里给「群藏」授权 root

## 使用

1. 安装 `群藏.apk`，打开。
2. 右上角 ⚙ → 同步 → 点「同步」。首次会先让你勾选要读取的群，随后弹 root 授权，请允许（可记住）。
3. 等同步完成后即可浏览群聊；顶部「图墙 / 聊天」切换视图，顶部账号与群头像可切换。
4. 设置里可开自动同步、调整间隔、切换主题、导出/导入归档。
5. 调试：同步日志写在 App 私有目录 `files/vault/last-sync.log`（带各阶段耗时）；`am start -n com.qqvault.app/.MainActivity --ez sync true` 可在启动时直接触发一次同步。若 QQ 媒体目录读不到，媒体脚本会依次尝试 `/data/media/0/Android/data/com.tencent.mobileqq/...`（应用挂载命名空间下通常只有这个路径可见）和 `/sdcard/Android/data/...` 两个路径。

## 目录

- `app/` Android 工程（不依赖 Gradle）
  - `java/com/qqvault/app/`：`MainActivity`、`LocalServer`、`SyncEngine`、`SqlCipherDecrypt`、`ProtoReader`、`QqParser`、`ArchiveZip`、`SyncScheduler`、`AutoSyncJobService`、`ArchiveOps`、`MediaSaver`
  - `assets/web/`：界面（HTML/CSS/JS）与主题
  - `res/`：清单资源
  - `build.sh`：手动 APK 构建脚本（JDK + Android SDK build-tools/platform）
- `tools/extract_preview.py`：Python 参考解析器（开发/验证用，不进 APK）
- `scripts/dev_server.py`：本地预览服务
- `docs/DATA-MODEL.md`：数据格式；`docs/ARCHITECTURE.md`：架构与扩展点

## 构建

需要 JDK 17、Android SDK 的 `platforms/android-29/android.jar`（以及 `build-tools/36.0.0` 里的 d8），系统装 `aapt`、`zipalign`、`apksigner`（Debian/Ubuntu 有 arm64 包）。在 arm64 主机上官方 build-tools 的 aapt2 是 x86_64，跑不了，所以 `build.sh` 用系统的 aapt(v1) + android-29 platform jar 打包，`targetSdk=29`，只用 API ≤ 29 的接口；签名用 apksigner(v2/v3)。

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
```

APK 输出 `app/build/qqvault.apk`。（签名用的 `qqvault.keystore` 不入库；换机器更新安装需用它签名。）

## 主题扩展

在 `app/assets/web/themes/` 增加一个 `.css`（覆盖 `:root` 里的 `--bg/--panel/--accent/--bubble-*` 等变量和少量类），再在 `themes/index.json` 里加 `{"id":"mytheme","name":"我的主题","file":"mytheme.css"}` 即可。

## 致谢与参考

- [QQBackup/QQDecrypt](https://github.com/QQBackup/QQDecrypt) — 数据库格式与缓存路径规则
- [QQBackup/nt_msg_db_util](https://github.com/QQBackup/nt_msg_db_util) — 解密参数与消息字段研究
- [QQBackup/QQ-History-Backup](https://github.com/QQBackup/QQ-History-Backup) — 导出工具参考
- [minortex/QQHistoryExport](https://github.com/minortex/QQHistoryExport) — 安卓版参考实现
