<div align="center">

<img src=".github/assets/icon.svg" width="144" alt="NovaX 图标"/>

# NovaX Player

**本地与 NAS 的影片库，随点随看**

[![GitHub Release](https://img.shields.io/github/v/release/liuyouwu1999/NovaX-Player)](https://github.com/liuyouwu1999/NovaX-Player/releases)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-blue.svg)](LICENSE)
![Platform](https://img.shields.io/badge/platform-Android-lightgrey)
![Min API](https://img.shields.io/badge/Android-8.0%2B%20(API%2026)-green)

中文 | [English](README.en.md)

Android 本地与网络视频播放器。支持 SMB、SFTP、WebDAV、Jellyfin 和本地存储，ExoPlayer 与 libVLC 双内核，带 DLNA 投屏，数据全部保存在设备本地。NAS 上的文件可以直接在应用里改名、删除、移动，常用的文件和文件夹能收藏。

[下载安装](#下载安装) · [功能](#功能) · [操作手势](#操作手势) · [界面预览](#界面预览) · [从源码构建](#从源码构建) · [参与贡献](#参与贡献) · [许可证](#许可证)

</div>

## 下载安装

前往 [Releases](https://github.com/liuyouwu1999/NovaX-Player/releases) 页面下载最新 APK。安装包按架构拆分，减小体积：

| 文件 | 适用设备 |
|---|---|
| `NovaX-<版本>-arm64-v8a.apk` | 近年的手机和平板，不确定就选这个 |
| `NovaX-<版本>-armeabi-v7a.apk` | 较老的 32 位设备 |
| `NovaX-<版本>-x86_64.apk` | 模拟器、Chromebook |

系统要求 Android 8.0（API 26）及以上。每个 Release 附有 SHA-256 校验和，下载后可以比对。

中国大陆网络环境访问 GitHub 可能需要自行解决可达性。应用内下载更新包会自动优先走 GitHub 加速镜像（gh-proxy.com → ghfast.top），某个源失败、长时间无进度或下载内容与官方校验和不符时自动换下一个，最后回退官方直连；每个包都按官方 SHA-256 校验，校验不过不会安装。

注意：应用内检查更新依赖 Release 资产命名 `NovaX-<版本>-<架构>.apk` 与 tag `v<版本>`，请勿变更。

## 功能

媒体源：

- 支持 SMB、SFTP、WebDAV、Jellyfin 和本地存储，添加一次长期使用
- 文件页能扫描局域网，自动发现 SMB 和 WebDAV 设备
- NAS 口令经 Android Keystore（AES-256-GCM）加密后保存，不存明文（极少数机型 Keystore 不可用时除外）
- SFTP 第一次连接时会记下主机指纹，以后每次连接都核对，指纹变了会拦下来提醒
- 只想浏览、不想扫进媒体库的源，可以存成「仅作文件源」

文件管理：

- 可以直接在 SMB、SFTP、WebDAV 和本地源里改名、删除、移动文件，新建文件夹，也能多选批量操作；Jellyfin 源只读
- 顶栏有「多选」按钮，进去以后自己勾选，不会预先选中任何文件
- 得用有写权限的账号。遇到同名条目会拒绝，不会覆盖已有的文件；删文件夹前会再确认一次
- 文件页可以搜索、排序、按类型筛选，图片、GIF、文本、PDF、字幕文件都能直接打开看，SMI、SAMI 字幕也按文本打开

收藏：

- 文件和文件夹都能收藏，首页有收藏区，也有单独的收藏页
- 收藏页可以搜索，可以按收藏时间或名称排序，点文件夹直接进目录
- 文件改名或移动以后，收藏和继续观看记录跟着走

播放：

- 双内核：ExoPlayer（Media3）为主，RM、RMVB、AVI、WMV、ASF 这些格式自动切到 libVLC
- FFmpeg 音频软解：AC3、E-AC3（JOC）、DTS（DTS-HD）、TrueHD 无声时自动降级软解并记住选择
- 字幕：内嵌字幕和同目录下的外挂字幕（SRT、ASS、SSA、VTT）自动匹配，字幕轨、音轨随时能换；SUB/IDX 图形字幕只有走 libVLC 时才能用
- 播放控制有三套样式：经典、极简、长视频，在「设置 → 播放器」里换。极简样式还有个「极简进度条在底部」开关（选了极简才会显示），打开后进度条和按钮条上下对调
- 播放记忆、倍速、音画偏移、字幕偏移、画面比例、AB 循环、睡眠定时、卡顿自动恢复、断线重连
- RM、RMVB、AVI 等走 libVLC 的格式播完会自动播下一集（「自动连播下一集」设置可以关）；文件不完整或网络中途断开会提示，点重试从停下的位置接着播
- 播放中途出错点重试，从出错的位置继续；切到流量网络（蜂窝、热点）时自动暂停，每个视频只暂停一次
- Jellyfin 源可以切清晰度

投屏：

- 内置 DLNA / UPnP 渲染器发现与推流，本地和 NAS 里的视频可以推到电视上放

隐私：

- 隐私锁：给文件夹或整个源上锁，4 位 PIN，可以加指纹解锁。锁住的观看记录和收藏加密保存，离开应用会自动上锁
- 无痕模式：不写观看记录

其他：

- 缩略图缓存、文件夹海报墙、TMDB 刮削（API Key 自己在设置里填）。同一文件夹里的多集会自动归成一个剧集，有单独的观看历史页
- 画中画、后台播放、通知栏控制和切集、横竖屏跟随系统
- 浅色和深色主题，可以跟随系统，也可以手动选
- 多语言界面：简体中文、繁体中文、English、한국어、日本語，跟随系统语言，也可在 App 内「设置 → 界面 → 语言」手动切换
- 应用内检查更新（设置 → 关于），支持应用内下载（含 SHA-256 校验）、忽略某个版本或跳转浏览器下载
- 「设置 → 关于」可以导出诊断日志，反馈问题时附上。里面是应用版本、设备型号和系统版本、设置项、几组数量和崩溃记录，不含服务器地址、文件路径和账号

本应用不接入统计、广告或上报 SDK，媒体库、播放记录和源配置只存在设备本地。

## 操作手势

播放操作按大众常用视频应用的交互逻辑设计，用过主流视频 App 就能直接上手，每个参数都能在「设置 → 播放器」里调整：

- 双击快进快退：屏幕左 1/5 双击快退，右 1/5 双击快进，默认 ±15 秒，可选 10、15、25、30 秒，连击累加；中部双击播放暂停
- 长按倍速：按住提速，默认 2x，0.5 到 3x 六档可调，松手恢复原速；长按期间下滑锁定倍速，拖进度条不会中断。3x 自动静音默认关闭，可在设置中开启。设置里还有「左半屏慢放」，打开后左半屏按住是 0.5x 慢放，右半屏才是提速
- 竖向滑动：左半屏调亮度，右半屏调音量
- 双指捏合缩放画面，可以平移看细节
- 横向滑动调进度，按片长百分比计算（默认整屏 10%），长视频不跳变
- 单击呼出或收起控制层；锁形按钮防误触，点一下先半锁（手势还能用），再点一下全部锁住，双击锁图标解锁
- 另有 AB 循环、睡眠定时、音画和字幕偏移微调

接键盘时（平板、电脑外接键盘、带键盘的遥控器）有快捷键：

| 按键 | 作用 |
|---|---|
| 空格、回车 | 播放 / 暂停；播完后按一下从头重播 |
| ←、→ | 快退、快进，秒数同双击设置 |
| `[`、`]` | 倍速减、加 0.1 |
| `\` | 倍速回到 1x |
| F | 切换画面比例 |
| Esc | 先关面板或菜单，都没有时退出播放器 |

全锁状态下除了 Esc 都不响应。按实体音量键显示的是播放器自己的音量条，不弹系统面板。

## 界面预览

| 首页 | 媒体库 | 搜索页 | 深色主题 |
|:---:|:---:|:---:|:---:|
| ![首页](screenshots/home-light.jpg) | ![媒体库](screenshots/library.jpg) | ![搜索页](screenshots/search.jpg) | ![深色主题](screenshots/home.jpg) |
| ![收藏页](screenshots/favorites.jpg) |  |  |  |

播放器（经典样式）：

![播放器](screenshots/player.jpg)

播放菜单：

![播放菜单](screenshots/player-menu.jpg)

播放器（极简样式）：

![极简样式](screenshots/player-minimal.jpg)

截图里有浅色和深色两种主题。

## 从源码构建

需要 Android Studio 与 Android Gradle 插件 9.1+、JDK 17+、Android SDK（compileSdk 37）和 NDK / CMake，最低支持 Android 8.0。跑单元测试需要 JDK 21（Robolectric 的测试运行时要求）。

```bash
git clone https://github.com/liuyouwu1999/NovaX-Player.git
cd NovaX-Player
# Android Studio 打开自动生成 local.properties，或者命令行：
./gradlew :app:assembleDebug
```

FFmpeg 扩展的头文件和各 ABI 预编译静态库已随仓库分发，克隆下来就能构建。要重编 FFmpeg 本体，参考 [FFmpeg 官方文档](https://ffmpeg.org/documentation.html) 自行准备源码树。

debug 构建的演示模式会播放 `app/src/debug/assets/sample.mp4`，想换片子就放一个任意 MP4 改成这个名字。

## 参与贡献

欢迎提 Issue 反馈 bug 和功能建议。PR 请先开 Issue 讨论方案，提交信息建议遵循 [Conventional Commits](https://www.conventionalcommits.org/zh-hans/)。

## 完全免费，禁止倒卖

NovaX Player 完全免费，官方发布渠道只有本仓库和仓库的 [Releases](https://github.com/liuyouwu1999/NovaX-Player/releases) 页面。

任何应用商店、网站或个人以付费形式销售、捆绑或变相收费分发本软件，都是冒用开发者名义的诈骗，与开发者无关。请不要付费下载；遇到了欢迎向发布渠道举报，或者提 [Issue](https://github.com/liuyouwu1999/NovaX-Player/issues) 告知。

## 免责声明

本软件按「现状」提供，不附带任何明示或默示的担保。在法律允许的最大范围内，开发者不对您因使用或无法使用本软件造成的任何直接或间接损失承担责任。

本软件只提供本地和局域网文件的播放能力，不提供、不存储、不推荐任何内容。播放内容的来源和合法性由您自行负责，请遵守所在地区的法律法规。

## 第三方组件

| 组件 | 用途 | 许可证 |
|---|---|---|
| [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) | 主播放内核 | Apache-2.0 |
| [libVLC](https://code.videolan.org/videolan/libvlc-android)（VLC 4 EAP） | RM/RMVB 等格式的兜底内核 | LGPL-2.1+ |
| [FFmpeg](https://ffmpeg.org) | 音频软解 | LGPL-2.1+（预编译库随仓库分发） |
| [jcifs-ng](https://github.com/AgNO3/jcifs-ng) / [smbj](https://github.com/hierynomus/smbj) | SMB 客户端 | LGPL-2.1 / Apache-2.0 |
| [sshj](https://github.com/hierynomus/sshj) | SFTP 客户端 | Apache-2.0 |
| [Jetty](https://github.com/jetty/jetty.project) | 投屏流服务 | Apache-2.0 / EPL |
| [jUPnP](https://github.com/jUPnP/jUPnP) | DLNA / UPnP | CDDL-1.0 |
| [OkHttp](https://github.com/square/okhttp)、[Coil](https://github.com/coil-kt/coil)（含 coil-gif）、[Haze](https://github.com/chrisbanes/haze)、pinyin4j、SLF4J、AndroidX Biometric 及 Jetpack / AndroidX 组件 | 网络与 UI 基础 | Apache-2.0 / BSD / MIT |

以上组件的版权归各自作者所有，感谢开源社区。

## 许可证

本项目以 [GNU GPL v3](LICENSE) 协议开源。衍生作品需要以同协议开源并保留版权声明。

Copyright © 2026 NovaX Dev
