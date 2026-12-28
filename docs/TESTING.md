# 测试与验证记录（群藏 / QQVault）

## 验证环境

- Android 13–16（SDK 33–36）/ QQ 9.3.x / root
- 本地构建：JDK 17 + Android SDK `android-29` + `build-tools 36.0.0` + `aapt` + `apksigner`

## 版本验证摘要

- **v1.3.4**
  - 设置页整合为 6 个功能子页（同步策略与自动同步、备份与导出、空间整理与忽略管理、QQ 缓存工具、调试与诊断、关于群藏），验证子页按返回键逐层回到设置主页、关闭自动同步自动置灰间隔、关闭调试日志停发 `/api/client-log` 及清空历史日志接口。
  - 公开仓库全历史隐私审计与镜像克隆复核 0 泄漏。
- **v1.3.3**
  - 实现全局共享媒体池 `vault/media/`、导入他机同群自动直合并、按优先级合并去重清理（本机 QQ 账号 > 活跃账号 > 消息数 > 更新时间），并把清理/补缓存/QQ 重复反补清理统一接入进度弹窗。
  - POSIX `sh` 单元测试覆盖 `dedup_one`（大小写并存、保留唯一补回图、跨画质重复、同尺寸防重、`nt_data/Pic/Ori` 已有原图）与 `add_one`（已有小写缓存跳过、缺失正常补回）全部通过。
- **v1.3.2**
  - 媒体拷贝重写为单根路径探测 + 每文件单次 `cp -f` + 结尾批量权限收敛，头像改为 8 线程并发拉取，消息扫描直走 SQL 过滤 `rowid` 分块通道。
  - 修复图墙中合并转发与嵌套转发视频/视频封面独立散落未堆叠问题，Node 单元测试覆盖图文混排堆叠、纯视频堆叠与独立视频；补齐导入导出统一进度弹窗与调试报告环境/堆内存/分画质统计及 UID 脱敏。
- **v1.3.1**
  - 异步选群发现与进度条（`/api/discover-groups` + `/api/discover-status`）、8 分钟 `sync_plain_cache` 复用、快速 `GROUP BY` 摘要与按需嵌套转发索引（解决 4 GB+ 大库 OOM）。
- **v1.3.0**
  - 移植 4 线程并行流式 `SqlCipherDecrypt`、零额外密文拷贝流式解密、多源 UID 识别、坏页容错 `rowid` 扫描、`VaultFileProvider` 外部视频播放器、应用内更新检查与下载。
- **v1.1.0 – v1.2.2**
  - 私聊归档、独立离线 HTML 阅读包、后台定时指纹增量检测、群头像刷新、Lightbox 横竖图双击居中缩放与四向平移、多层嵌套 `40900` / `m_resid` 精确关联、跨机同群 `seq` 去重与画质感知合并、消息贴表情/拍一拍灰条/回复套框/收藏表情解析与三套主题深色模式。

## 常规回归项

- 前端：`node --check app/assets/web/app.js`、CSS 括号平衡检查、`python3 -m py_compile scripts/dev_server.py`
- 构建与签名：`ANDROID_SDK=/opt/android-sdk bash app/build.sh`、`apksigner verify`、`aapt dump badging`
- 脚本回归：媒体归档、防重反补与精准去重脚本的 POSIX `sh` 沙盒测试（临时目录位于 `/tmp`，跑完清理）
