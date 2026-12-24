# NovaX 发版流程文档（三期 §3.4 固化首版）

> 本文档固化 2026-11-03 三期安全整改 §3.4「发版 R8 冒烟清单」（出处 spec 在私有仓归档，公开仓不含内部文档）。
> **§3.4 验收 = 下方清单逐项打勾。** 后续发版沿用本清单；增补条目时在本文件追加并注明来源 spec/任务。

发版主干流程（既有惯例，不在本清单重复展开）：
版本号/版本码定档（nvVersionBase/nvReleaseIndex）→ 核对 README → 双变体构建 → `aapt dump badging` 核验 versionCode/Name → 归档 `_release/`（gitignored）+ SHA256SUMS → 写升级说明 → 安全终审 + gitleaks（README 和升级说明一起审）→ push + tag → `gh release`（走代理）。
- push main + tag 后盯 CI（main 与 tag 两跑）双绿才算发版完成——v1.0.0.17 教训固化；CI 红禁止发 Release。
发布前红线速查：严禁 `git push --tags`；拷贝文件后 `git update-index --chmod=+x gradlew`；终审必须在 push 之前做。

### SHA256SUMS 双文件约定（2026-11-04 起，v1.0.0.19 补丁实证）

每个 Release **必须同时上传两份校验和文件**（内容相同、命名不同）：

1. `SHA256SUMS-<版本>.txt`（带版本号）——本仓归档惯例，人类可辨；
2. `SHA256SUMS.txt`（固定名）——**旧版本 app 的应用内更新器依赖它**：v1.0.0.18 及更早的更新器
   精确匹配固定名（v1.0.0.19 起更新器双口径兼容，见 UpdateRepository.isSumsAsset）。
   缺固定名 → 旧 app「无法获取校验文件，不提供应用内安装」（v1.0.0.19 发版当日 vivo 实证）。

生成：`sha256sum NovaX-<版本>-*.apk > SHA256SUMS-<版本>.txt && cp SHA256SUMS-<版本>.txt SHA256SUMS.txt`，
`gh release create/upload` 时两份都带上。

### Release body 双段约定（2026-11-04 定稿，**自 v1.0.0.21 起执行**；v1.0.0.20 有意不带围栏）

Release 说明正文 = **markdown 列表说明 + 末尾 ```sha256 围栏**（不使用 ```changelog 围栏）：

- markdown 说明段：GitHub 网页正常渲染；应用内弹窗走 extractor 回退路径（v1.0.0.20 起
  stripMarkdown 跳围栏内容，哈希行不透出弹窗；v1.0.0.19 及更早弹窗会一次性看到哈希行）。
- ```sha256 围栏：内容逐行 `<64hex> *<apk文件名>`，**文件名必须与 APK 资产名逐字一致**
  （更新器按文件名键查 sums；v1.0.0.20 起更新器在 sums 资产取不到时回退解析此围栏——
  文件下载域名被墙而 api.github.com 可达的场景，校验和随 release JSON 零额外请求下发）。
- 两份 SHA256SUMS 资产照常上传（旧版本 app 只走资产通道）。
- **时点说明**：v1.0.0.20 发布时曾带围栏，当日用户实测 ≤1.0.0.19 旧弹窗透出 3 行哈希观感
  不可接受 → 020 body 围栏已撤（服务端编辑，016→020 应用内安装走资产通道不受影响）；
  围栏自 021 起进入 body——届时仅 ≤019 未更新用户见一次性哈希行，随更新消失。

### 发布说明写短（2026-12-08 起，v1.0.0.26 弹窗挤掉按钮实证）

应用内更新弹窗的说明文字直接取 Release body 的非空行，**v1.0.0.26 及更早版本的弹窗正文不能滚动**，
行数一多「立即下载安装」等按钮就被顶出弹窗、点不到（真机实测：12 条折成 21 行即溢出）。
写发布说明时逐条对照：

1. **最多 5 条**。v1.0.0.27 起弹窗同样只显示前 5 条（`NvChangelogExtractor.DEFAULT_LIMIT`），
   其余靠「查看完整说明」；取 5 而不是 6 是因为系统字号放大后每条会折成 2 行，6 条在最大字号下旧弹窗仍会溢出。
2. **每条一行**：含弹窗序号在内约 17 个汉字宽以内（360dp 宽手机标准字号下弹窗正文每行约 18.8 个汉字宽）。
3. **只写列表项**。除 `#` 标题、表格行和围栏内容外，body 里的每个非空行在旧版弹窗里都占一条编号——
   不写「改进与修复」这类分组小标题行，也不写「升级说明」引导行。
4. 细节不进 Release body（提交历史可查）；大版本用一句话概括一个功能，不逐条罗列。
5. 末尾 ```sha256 围栏与两份 SHA256SUMS 资产照旧（见上节）。

v1.0.0.27 起弹窗的说明区可滚动、动作按钮固定在下方，写超了只会折叠显示、不再挤掉按钮；
但只要还有用户停在旧版，这条标准就得守。校验办法：把 body 存成文件，按弹窗取行规则数一遍非空行数与各条宽度
（规则见 `NvChangelogExtractor.stripMarkdown`）。

### README 跟着发版一起过（2026-12-08 起）

每次发版看一遍 README.md 和 README.en.md：这次改的功能写进去了没有，写得对不对，截图过时了没有。
要改就跟版本号一起提交，一起过发布终审。

### 升级说明先审后发（2026-12-08 起）

Release 的标题和正文写好后，先交给独立的审核子代理看，通过了才发。看四样：

- 说的是不是这次真改了的，对着提交记录和 diff 核对；
- 条数和长度合不合上面「写短」的标准；
- 有没有 AI 腔，是不是正常人说的话；
- 版本号、格式名、数字有没有写错。

### 上传和发完的核对

- 上传分三路：先用 `gh release create <tag> --draft` 建草稿（必须带 `--draft`，不带的话 gh 建出来的是直接上线的
  正式版），先不带附件；三个 APK 各开一个 `gh release upload` 进程同时传，两份校验和文件随后传。
  代理下单个连接只有 20KB/s 上下，串行要两个半小时，并行一个小时左右。
- gh 的上传会假活：连接还在，几十分钟却没有写入。传的时候盯着 gh 进程的 IO 写入速率
  （PowerShell 性能计数器 `\Process(gh)\IO Write Bytes/sec`），一直是 0 就把那一路断掉重传。
- 五个附件都传完后下载回来逐个算 sha256，和本地对得上，再等 main 和 tag 两次 CI 都绿，才把草稿转正：
  `gh release edit <tag> --draft=false --latest`。
- 转正后用 `gh release list` 确认两件事：那一行没有 Draft 字样，标着 Latest。v1.0.0.26 那次建完一直是 Draft，
  直到查 `gh release list` 才发现。
- 标题写成 `v1.0.0.XX — 中文标题`，版本号在前。

---

## 设备测试发版前手动跑（2026-12-24 起）

`app/src/androidTest` 里放的是只能在真机或模拟器上验的用例，不进 CI，发版前在本机跑一遍。

| 类 | 验什么 |
|---|---|
| `com.novax.app.player.EndedReplayDeviceTest` | 视频播到头以后按播放能不能从头重播。依据是 ExoPlayer 播完后 `play()` 不回头，要 `seekTo(0)` 再 `play()` |
| `com.novax.app.player.MinimalBarsDeviceTest` | 极简样式「进度条在底部」开关：进度条、按钮条、⋯菜单落在屏幕哪一头，换位后还点不点得到 |

跑法（手机或模拟器都行。下面按 x86_64 模拟器写，手机把 abi 换成 arm64-v8a）：

```
gradlew :app:assembleDebug :app:assembleDebugAndroidTest
adb install -r app/build/outputs/apk/debug/app-x86_64-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w \
  -e class com.novax.app.player.EndedReplayDeviceTest,com.novax.app.player.MinimalBarsDeviceTest \
  com.novax.app.test/androidx.test.runner.AndroidJUnitRunner
```

- 装的是 debug 包，和正式包签名不同。手机上装着正式版会报签名不一致，这类用例用模拟器跑。
- 用 `-e class` 点名叫的类。不带的话目录里的 `PinchZoomInjectTest` 也会跑，它是 2026-09-20 留下的手势注入工具，不是测试。
- 无头模拟器自带的 H.264 硬解器跳转后会卡死，`EndedReplayDeviceTest` 里优先用软解绕开了。
  播放器中途报错时用例会直接失败并带上错误信息，不会干等超时。

---

## Release R8 真机冒烟清单

以下各项在 **release 变体**（minify+shrinkResources 开启的真机包）上逐项验证，预期表现逐条对照。
历版发版实际一直在做这些验证，本节将其固化为成文清单（2026-11-03 首版，出处三期 §3.4）。

| # | 冒烟项 | 预期表现 |
|---|---|---|
| 1 | ExoPlayer 硬解起播（本地源 + NAS 远程源各一） | 主播放器正常起播，画面声音同步；MP4/MKV 等硬解格式无黑屏、无冻帧 |
| 2 | VLC 兜底页起播（AVI / RMVB 路由） | 命中 FALLBACK_EXTENSIONS 的文件进入兜底播放器正常渲染；RMVB 经代理拉流播放连续、可拖动 |
| 3 | FFmpeg 音轨（老编码 AVI 出声） | 老编码 AVI 在主播放器起播后有声音（AC3/DTS/TrueHD 等 FFmpeg 软解音轨），视频轨正常 |
| 4 | DLNA 投屏发现与推送 | 设备列表能发现局域网 DLNA 渲染器；选中后推送片源，渲染器正常起播，停止/断开不残留播放 |
| 5 | SMB / SFTP / WebDAV 三协议源起播 | 三类 NAS 源各自完成目录浏览并起播至少一个视频；SFTP 首连出现主机指纹确认提示 |
| 6 | Room 迁移（旧版本覆盖装数据保留） | 用旧版本升级覆盖安装后首启，媒体库/源配置/播放记录均在，无崩溃、无空库 |
| 7 | release 包日志剥除核验 | `adb logcat \| grep "com.novax.app"` 应用侧无 Log.v/Log.d 输出（I/W/E 不在本项核验范围，出现不算失败）——R8 `-assumenosideeffects` 剥除生效（二期挂账 §10-1 销账项） |

### 历版实证备注（承接 AGENTS.md 既有记录）

- #7 在 v1.0.0.15 / v1.0.0.16 发版冒烟中已实证剥除有效（proguard 规则 `-assumenosideeffects android.util.Log.v/d`）。
- #2/#3 的路由与软解行为由 v1.0.0.13 / v1.0.0.14 发版回归覆盖（AVI 整体路由兜底页、VLC opensles 音频输出）。
- #5 的 SFTP 信任链（首连指纹/编辑保留/删源重置）由一期整改模拟器端到端冒烟覆盖（`_emutest/smoke_p1sec/`）。
