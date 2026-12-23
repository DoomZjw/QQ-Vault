# 群藏 (QQVault)

把 QQ 群聊（文字、图片、视频/封面、合并转发里的图、发送者头像）**只读**镜像进一个独立 Android App 的私有目录。系统相册看不到这些图片，也不删改 QQ 自己的缓存。

> 个人备份工具，不是 QQ 官方客户端。数据只存在本机；解码逻辑参考了公开的 QQ NT 数据库研究（见文末）。

## 功能

- root 只读采集 QQ NT 数据库 + 媒体；**不修改/删除 QQ 缓存**
- SQLCipher 4 数据库解密（含 WAL 重放），纯 Java 实现，无原生依赖
- 群选择：同步前先列出 QQ 里检测到的群，勾选要镜像的群；设置里可重新选择
- 解析群聊文字、图片、视频/文件占位、系统消息、**合并转发**（内嵌明细；嵌套转发本地只有摘要，支持按缓存时间反推图片）
- 视频：归档 QQ 本地已缓存的视频文件和封面缩略图；只有封面时显示封面与“未缓存”提示，都没有则显示占位
- 发送者头像（QQ 号在线拉取缓存）、群主/管理员标识；**头像框**：本地 QQ 数据库没有存挂件信息，模型预留 `frame` 字段，UI 会自动加载 `avatars/frame_<QQ号>.png` 作为头像框覆盖层
- 聊天视图 + 图墙/收藏视图；**图墙按合并转发记录堆叠**：同一条转发里的多张图堆成一个格子，显示第一张与堆叠数量，点开是子图墙弹窗
- **嵌套转发图片反推（实验性，默认关）**：设置里可开「补嵌套聊天记录图」。不再按预览里的图片张数猜测，而是按时间：把 QQ `chatimg` 未被任何引用占用的缓存修改时间与嵌套转发自身的发送时间、外层转发消息时间比较（候选池用排除法：当前读取群、已归档群、本 App 所有账号归档，以及 QQ 数据库里所有群聊/私聊/讨论组等消息表引用到的图片缓存都排除；其它聊天里未被数据库引用的嵌套/已删除图片仍可能混入），默认精确到秒，也可用同一行的「时间匹配范围」滑条调到最多 ±3 天（0–72 小时）。命中的才复制进归档并标注 `inferred`。本地数据库没有嵌套内消息的时间，缓存时间也更多是下载/缓存时间，因此经常匹配不到，范围内也可能带上其他聊天的图。图墙里相关转发堆叠显示黄底黑字「含嵌套转发（可能有误）」角标；子图墙和嵌套转发弹窗会标出「推断」图片。设置里还有「删除全部嵌套推断图片」按钮，可一次清掉所有账号的推断图片
- 图片查看器：静止只显示当前图；单指拖动时带出相邻图片，滑动过半或速度够快即切换；双击放大，双指缩放并可随手平移；放大状态下按返回先缩小复位，再按返回才关闭查看器；返回手势逐层关闭查看器/面板而不是退出 App
- 长按图片：定位到聊天 / 保存到相册 / 删除（下次同步可能恢复） / 永久删除（删除后之后同步不再同步这张图，红色确认并提示，不影响 QQ 缓存；推断图同样适用）。操作菜单是独立弹层，在聊天、转发或嵌套转发弹窗里删除后只更新当前图片格，不会关闭弹窗、跳到最底部或重新加载页面
- 保存到相册：写入系统相册 `Pictures/QQVault/`（归档里最好的版本）
- 图片质量升级：每个媒体记录当前质量（raw/img/thumb/video）。如果之前只归档了压缩图，后来你在 QQ 里点开「查看原图」让 QQ 缓存了原图，下次同步会自动用原图覆盖压缩图并更新质量标记，保存到相册也会得到原图
- 聊天流回到底部悬浮按钮（只在不在底部时显示），图片懒加载后保持贴底
- 缺图提示“图片未缓存：先在 QQ 里点开加载一次再同步；也可能已过期”
- 三套主题（QQ / 类原生 / Telegram），CSS 变量即可扩展新主题
- 手动同步 + 定时后台同步（JobScheduler，可开关）
- 同步读取指示：同步过程中顶部显示旋转加载动画、当前阶段（读取数据库、解密、解析、复制媒体、补嵌套图…）和最后一条日志，并带循环进度条；后台/自动同步也会通过 `/api/status` 显示
- 同步提速：已有 raw/video 或视频封面质量标记且文件存在时，媒体检查直接在 Java 侧跳过该文件的 shell 探测；本机同步从约 10 秒降到约 1.1–2.1 秒（仍会完整读库、解密、解析，约 0.2 秒）
- 调试日志开关：「调试日志」开启后，同步记录环境/设置/媒体质量统计/异常堆栈，并把每次同步追加到 `files/vault/debug/sync-history.log`；前端 JS 错误进 `client-errors.log`，Java 崩溃进 `crash.log`。设置里「导出调试日志」生成 zip（环境/版本/路径/设置/账号与群摘要 + last-sync.log + 上述日志）；含账号号与路径，不含聊天内容和数据库密钥
- 「同步撤回」可开关：开启后源库消失的消息标记为已撤回，关闭则旧记录保留
- 多账号（不同 QQ 号各自一个 profile 目录），可切换
- 群归档导出/导入 `.zip`（消息 JSON + 媒体文件 + `media-index.json` 质量索引 + `sync-log.txt`，顺序与时间戳不变）；导入按 MD5 + 质量合并：缺失补、高画质升级（raw>img>thumb>inferred），**不会用低画质覆盖已有的高画质**；导入后同样会自动跨账号检测补齐
- **跨账号同群补齐**（实验性，默认开）：同群号的不同账号归档自动合并缺失消息/成员，并按 MD5 从另一个账号归档复制图片补齐；同步和导入归档时都会执行；补齐时也读两边 `.q` 质量标记，只有对方画质更高才覆盖，并同步复制质量标记
- **补回 QQ 缓存**（实验性按钮）：把归档图片按 QQ CRC64 缓存命名写回 QQ 缓存目录（只补缺失、不删，保留原消息时间）；QQ 是否识别不保证
- 数据全部在 `/data/user/0/com.qqvault.app/files/vault/`，相册不可见

## 已知限制

- QQ 没有缓存（刚发没在 QQ 点开）或已过期清理的图片无法恢复，只能先在 QQ 里点开加载一次再同步
- 嵌套转发/旧版转发本地只有摘要和预览行：`40900` 里只存子消息摘要与 resid，完整子消息需要联网拉取；本地数据库只有消息发送时间，没有嵌套内各条消息的时间，也没有单独的缓存保存时间字段。推断用的 QQ 缓存文件 mtime 是 QQ 写入缓存的时间（实测不少与消息时间相差很多），只能和嵌套转发时间/外层转发消息时间做精确或范围匹配；不按张数猜；推断图是压缩版 webp 而非原图；没有本地缓存就推不出来。你在 QQ 里点过「查看原图」的嵌套图，其 chatraw 缓存 mtime 通常是你点开原图的时间，本地又没有它属于哪条嵌套转发的映射，所以基本无法按转发时间匹配（这些文件本身在缓存里能扫到，但当前不纳入时间推断，避免和 chatimg 重复；按你的要求这块暂时搁置）
- 顶层就是「旧版合并转发」且没有明细的消息暂不参与图片反推（只标注转载摘要）
- 视频多数在 QQ 本地只缓存缩略图；完整视频只有点开下载/播放过才有
- 合并转发里来自其他会话的图片，若 QQ 没缓存则显示缺图
- 补 QQ 缓存是实验性功能，只写不删，QQ 可能不认
- 跨账号补齐会在每个账号的归档里各存一份媒体；同群消息以消息 id 去重合并，跨账号补入的消息不会被同步撤回误标
- QQ 版本升级可能改变数据库结构/密钥规则；当前在 QQ 9.3.5 / Android 16 验证
- 首次运行调用 `su` 时需要在 SukiSU / KernelSU 里给「群藏」授权 root

## 使用

1. 安装 `群藏.apk`，打开。
2. 右上角 ⚙ → 同步 → 点「同步」。首次会先让你勾选要读取的群，随后弹 root 授权，请允许（可记住）。
3. 同步完成后即可浏览群聊；顶部「图墙 / 聊天」切换视图，顶部账号与群头像可切换。
4. 图墙里点堆叠的转发格子会打开子图墙；长按图片有定位聊天/保存/删除；点开图片可左右滑、双击或双指缩放。
5. 设置里可开自动同步、调整间隔、切换主题、重新选群、导出/导入归档、点「补缓存」写回 QQ 缓存。
6. 调试：同步日志写在 App 私有目录 `files/vault/last-sync.log`（带各阶段耗时）；设置里打开「调试日志」后会记录详细日志并保留 `files/vault/debug/sync-history.log`，可用「导出调试日志」导出 zip 发给 AI 定位问题。`am start -n com.qqvault.app/.MainActivity --ez sync true` 可在启动时直接触发一次同步。QQ 媒体目录优先用 `/data/media/0/Android/data/com.tencent.mobileqq/...`（应用挂载命名空间下通常只有这个路径可见），并保留 `/sdcard/Android/data/...` 回退。

## 目录

- `app/` Android 工程（不依赖 Gradle）
  - `java/com/qqvault/app/`：`MainActivity`、`LocalServer`、`SyncEngine`、`SqlCipherDecrypt`、`ProtoReader`、`QqParser`、`ArchiveZip`、`DebugReport`、`SyncScheduler`、`AutoSyncJobService`、`ArchiveOps`、`MediaSaver`、`CacheName`
  - `assets/web/`：界面（HTML/CSS/JS）与主题
  - `res/`：清单资源
  - `build.sh`：手动 APK 构建脚本（JDK + Android SDK build-tools/platform）
- `tools/extract_preview.py`：Python 参考解析器（开发/验证用，不进 APK）
- `scripts/dev_server.py`：本地预览服务
- `docs/DATA-MODEL.md`：数据格式；`docs/ARCHITECTURE.md`：架构与扩展点；`docs/TESTING.md`：测试与验证记录；`docs/AI-HANDOFF.md`：给其它 AI 的接手说明（访问方式、构建、改哪里）

## 构建

需要 JDK 17、Android SDK 的 `platforms/android-29/android.jar`（以及 `build-tools/36.0.0` 里的 d8），系统装 `aapt`、`zipalign`、`apksigner`（Debian/Ubuntu 有 arm64 包）。在 arm64 主机上官方 build-tools 的 aapt2 是 x86_64，跑不了，所以 `build.sh` 用系统的 aapt(v1) + android-29 platform jar 打包，`targetSdk=29`，只用 API ≤ 29 的接口；签名用 apksigner(v2/v3)。

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
```

APK 输出 `app/build/qqvault.apk`。（签名用的 `qqvault.keystore` 不入库；换机器更新安装需用它签名。）

## 让其它 AI 接手/协作

仓库在 GitHub 私有库 `https://github.com/DoomZjw/QQ-Vault`。其它 AI 要读/改，常见做法：

1. **在 GitHub 加协作者**：Settings → Collaborators 添加另一个 GitHub 账号，对方 AI 用自己的 GitHub 凭据 clone / 开分支提交。
2. **临时给 token**：生成只授权该仓库的 fine-grained PAT 给可信的 AI 运行环境（可随时撤销）。
3. **改成公开仓库 / 公开镜像**：任何能联网的 AI 都能读；要写仍需写权限或 PR。仓库不入库 keystore、QQ 数据、数据库密钥；若公开前仍建议检查一遍历史里的个人路径/账号信息。
4. **本机交接**：AI 运行在这台手机/主机上时，直接给它仓库路径 `<repo-dir>`（或导出的 zip），不需要 GitHub 权限；多人/多 AI 并行用分支避免互相覆盖。

给外部 AI 的完整交接说明（构建命令、架构入口、UI/逻辑修改范围、隐私红线、验证清单）见 [docs/AI-HANDOFF.md](docs/AI-HANDOFF.md)。建议前端 AI 只改 `app/assets/web/`、逻辑 AI 改 `app/java/`，各自开分支、改完跑构建并更新 `docs/TESTING.md`。

## 主题扩展

在 `app/assets/web/themes/` 增加一个 `.css`（覆盖 `:root` 里的 `--bg/--panel/--accent/--bubble-*` 等变量和少量类），再在 `themes/index.json` 里加 `{"id":"mytheme","name":"我的主题","file":"mytheme.css"}` 即可。

## 致谢与参考

- [QQBackup/QQDecrypt](https://github.com/QQBackup/QQDecrypt) — 数据库格式与缓存路径规则
- [QQBackup/nt_msg_db_util](https://github.com/QQBackup/nt_msg_db_util) — 解密参数与消息字段研究
- [QQBackup/QQ-History-Backup](https://github.com/QQBackup/QQ-History-Backup) — 导出工具参考
- [minortex/QQHistoryExport](https://github.com/minortex/QQHistoryExport) — 安卓版参考实现
