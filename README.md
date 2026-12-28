# 群藏 (QQVault)

将 Android 手机 QQ 的**群聊与私聊记录**（文字、图片、视频与封面、合并转发、表情表态与头像）只读归档至独立 App 私有目录的本地备份工具。归档媒体不进入系统相册，日常同步不删改 QQ 原始数据。

> 个人本地备份工具，非 QQ 官方客户端。所有聊天与媒体数据仅在本机处理和存储，不上传任何服务器（仅头像拉取、手动检查更新时发起对应只读请求）。

## 核心特性

- **只读同步与大库优化**：通过 root 权限流式多线程解密 QQ NT 数据库（支持 4 GB+ 大库、零额外密文拷贝与损坏页容错），按所选会话增量扫描，支持单机多账号与群聊/私聊自由勾选。
- **共享媒体池与跨设备合并**：所有账号与同群归档共用按 MD5 索引的共享媒体池（`vault/media/`），自动保留最高画质，不重复占位；跨手机导入同群 `.zip` 归档包时自动识别并直接合并至现有同群。
- **聊天浏览与精准检索**：支持回复引用直达、消息贴表情、拍一拍灰条、QQ 经典表情/收藏表情、合并转发与嵌套转发递归展开；支持关键词搜索、按日期跳转、按成员筛选。
- **媒体图墙与查看器**：统一收录图片与视频，合并转发（含嵌套转发图片与视频封面）按记录堆叠；支持排序、3/4 列切换、收藏、保存到相册、软删除/永久忽略，以及手势灯箱与外部视频播放器调用（兼容 H.265/HEVC）。
- **多形态离线导出与维护**：支持 `.zip` 归档包导出/导入、**单文件离线 HTML 阅读包**导出（内嵌去重图片、搜索与深色模式）、一键去重与孤儿清理、以及实验性 QQ 缺失缓存补回与重复反补清理（所有耗时操作均带实时进度提示）。
- **三套主题与后台同步**：内置 QQ 风格、类原生 Material You、Telegram 风格及深色模式；支持基于数据库指纹的后台定时增量同步。

## 环境要求

- Android 8.0+（`minSdk 26`），已获取 root 权限（Magisk / KernelSU / SukiSU 等）
- 已登录目标账号的手机 QQ（已基于 Android 13–16、QQ 9.3.x 验证）

## 快速上手

1. 从 [Releases](https://github.com/DoomZjw/QQ-Vault/releases) 下载安装最新 `QQVault-v*.apk`。
2. 打开 App，在首页或左侧边栏点击「同步」，授予 root 权限后勾选需要归档的群聊或私聊即可完成首次同步。
3. 顶栏切换「聊天 / 图墙」、搜索或按日期跳转；左边缘右滑打开侧边栏可切换账号、会话、主题或进入设置。
4. 在「设置」中按功能分组管理同步策略、备份导出、空间整理、QQ 缓存工具、调试诊断与版本更新。

## 从源码构建

项目不依赖 Gradle，仅需 JDK 17 与 Android SDK（`android-29` 平台包、`build-tools`、`aapt`、`apksigner`）：

```bash
ANDROID_SDK=/opt/android-sdk bash app/build.sh
# 输出：app/build/qqvault.apk
```

签名密钥 `app/qqvault.keystore` 仅存于本地且已加入 `.gitignore`，首次构建时自动生成。

## 局限与说明

- **root 依赖与版本适配**：读取 QQ 私有数据库与缓存目录需要 root 权限；QQ 后续大版本若调整数据库 schema 或缓存规则，可能需要跟进适配。
- **仅限本地已有缓存**：QQ 中未加载或已过期的图片、未下载播放的完整视频无法还原；本地数据库无子消息明细的多层嵌套转发仅能展示摘要。
- **未完整支持的消息类型**：语音、文件、红包等暂仅显示占位；未本地缓存的商城/收藏表情仅显示文字标签。
- **QQ 缓存工具（实验性）**：补回缓存仅写入 QQ 缺失的图片，不修改 QQ 数据库，但不保证所有 QQ 版本均能立即识别。

## 致谢

- [QQBackup/QQDecrypt](https://github.com/QQBackup/QQDecrypt) — 数据库结构与缓存命名规则参考
- [QQBackup/nt_msg_db_util](https://github.com/QQBackup/nt_msg_db_util) — 解密参数与消息字段研究
- [QQBackup/QQ-History-Backup](https://github.com/QQBackup/QQ-History-Backup) — 导出格式参考
- [minortex/QQHistoryExport](https://github.com/minortex/QQHistoryExport) — Android 端实现参考
