# 应用内更新下载走加速镜像（源级联）实现计划

**Goal:** 应用内下载更新包按「gh-proxy.com → ghfast.top → 官方直连」自动级联；某源报错、尚未出数据即停滞约 20s、或下载内容与官方校验和不符，即换下一个源；校验与安装链路不变。

**Architecture:** 纯函数层（`UpdateDownloadSources` / `UpdateSourceSwitchPolicy` / `UpdateStallDetector`）承载全部判定；`UpdateDownloader` 负责按源构造地址、按源落盘、成功后改名归位；`UpdateViewModel` 只做编排（换源 + 会话世代令牌 + 源下标持久化）。

**Spec:** `docs/superpowers/specs/2026-11-24-update-download-mirrors-design.md`

## 全局约束

- 公开仓：文档、注释、测试夹具一律不得出现真实设备型号、adb 序列号、私有仓路径。
- 单测命令（GBK 覆盖姿势，与构建分开跑，绝不合并）：
  `./gradlew -Dorg.gradle.jvmargs="-Xmx4g -Dfile.encoding=GBK" :app:testDebugUnitTest --console=plain`
- 检查链路（`UpdateRepository.check`）、`NvSha256`、弹窗、`openBrowser` / `copyLink` 零改动。
- 不新增用户可见界面文案（无界面 i18n 改动）；隐私政策 `policy_p3_p6` 属事实修订，五语言同步。

## T1 下载源与地址构造（纯函数）

文件：`app/src/main/java/com/novax/app/data/update/UpdateDownloadSources.kt`
测试：`app/src/test/java/com/novax/app/data/update/UpdateDownloadSourcesTest.kt`

- `DEFAULT = listOf("https://gh-proxy.com", "https://ghfast.top", "")`（顺序防呆用例钉死）。
- `normalize(source)`：空/空白 → `""`；去尾斜杠补一个 `/`。
- `urlFor(source, officialUrl)`：仅当 `officialUrl` 以 `https://github.com/` 开头才套镜像。
- `forUrl(officialUrl, sources)`：GitHub 地址 → `sources`；其余 → `listOf("")`。
- `attemptFileName(assetName, sourceIndex)`：`"<资产名>.s<下标>"`。

## T2 换源判定与停滞检测（纯逻辑）

文件：`app/src/main/java/com/novax/app/data/update/UpdateSourceSwitchPolicy.kt`（含 `UpdateStallDetector`）
测试：`UpdateSourceSwitchPolicyTest.kt`、`UpdateStallDetectorTest.kt`

- `shouldSwitch(state, stalled, stuck)`（`stalled` = ≥20s 无新字节，`stuck` = ≥5 分钟无新字节）：
  - `STATUS_FAILED` → true（不论进度）；
  - 状态不属于「进行中 / 等重试（`PAUSED`+`PAUSED_WAITING_TO_RETRY`）」→ false
    （`PENDING` 排队——离线时任务不启动会一直停在排队、等网络、等 Wi-Fi、省电、未知暂停）；
  - `bytesSoFar == 0` → `stalled`；`bytesSoFar > 0` → `stuck`。
- `UpdateStallDetector(thresholdMs).onPoll(bytesSoFar, nowMs)`：字节有变化即刷新进度时刻并返回 false；
  无变化且距上次进度 ≥ 阈值 → true。ViewModel 每拍读一次时钟、同拍喂两只检测器。

## T3 下载器按源落盘

文件：`UpdateDownloader.kt`、`UpdatePrefs.kt`
测试：`UpdateDownloaderTest.kt`（Robolectric + ShadowDownloadManager）

- `UpdateDmState` 增 `reason`（`COLUMN_REASON`，默认 0；列缺失的 ROM 按 0，不让轮询整体失败）。
- `enqueue(asset, versionName, source, sourceIndex)`：地址 = `urlFor(source, asset.url)`；
  请求头 `User-Agent: NovaX-Player`（不带机型/构建号）；落盘 `update/<attemptFileName>`；
  入队前删除本次落盘残留与旧待装包残留 `update/<资产名>`。
- 新增 `completedFile(state, assetName)`：本次文件改名为资产原名（先删同名旧文件）；本次文件已不在而原名已在 →
  返回原名文件（重入）；两者皆无 → null。
- 新增键 `KEY_UPDATE_DOWNLOAD_SOURCE`（Int）；`cleanup` 清键分支一并清。

## T4 状态机接线

文件：`UpdateViewModel.kt`
测试：`UpdateViewModelStateMachineTest.kt`（fake：`enqueue` 记录实际地址且各次 id 互异、`completedFile` 恒等）

- 构造注入 `sourceCascade`、单调钟 `nowMs`、轮询间隔 `pollIntervalMs`。
- `startDownload`：置 `Downloading(0)`、世代 +1、从源 0 入队。
- 轮询：先判成功；再判「还有下一源且 `shouldSwitch`」→ 换源；再判失败 → `DownloadFailed`。
- `settleSuccessful` 校验失败：删文件；「文件在、期望哈希也在、对不上」且非末源 → `switchSource` 续级联；
  其余（末源、期望哈希缺失、文件拿不到）→ 清键 + `VerifyFailed`。
- `switchSource`：取消当前下载；无下一源 → 清 downloadId 键 + `DownloadFailed`；有 → 置下载态（恢复模式首拍即失败时
  状态还是 Idle）→（恢复模式先 `fetchCheckFor`）以下一源入队。
- `enqueueFrom`：世代三节点核对（入队前 / 入队后落键前 / 落键后）；过期即撤回刚入队的下载，
  落键后过期的另按 id 条件清键（不误清新一轮的键）。
- `onAboutEnter`：恢复时读 `KEY_UPDATE_DOWNLOAD_SOURCE`（负值夹到 0）。

状态机用例：
1. 首源失败 → 次源入队 → 成功待装；入队地址 = 镜像①、镜像② 的前缀 + 官方地址。
2. 三源全失败 → `DownloadFailed`，入队三次（镜像①、镜像②、直连）。
3. 尚未出数据、停滞 ≥ 阈值 → 换源；未到阈值不换。
4. 已有进度后短暂停滞（含等重试暂停）→ 不换；满 5 分钟无进展 → 换；未满 → 不换；已有进度但报失败 → 仍换。
5. 末源停滞 → 不换源，维持 `Downloading`，随后成功照常待装。
6. 等网络（`PAUSED`+`WAITING_FOR_NETWORK`）停滞超过阈值 → 不换源；离线时 `PENDING` 排队 → 不换源。
7. 非末源下载完成但哈希不符 → 续级联到下一源；期望哈希缺失 → 不续级联；三源内容均不符 → `VerifyFailed`。
8. 恢复模式 + 持久化源下标=1：失败后只入队直连，不回头重试镜像。
9. 恢复模式首拍即失败：换源期间为下载态，行点击不触发检查。
10. 换源入队阻塞期间用户取消 → 该次入队的 id 被撤回，状态保持 `Idle`。
11. 过期入队撤回时不写键、不动新一轮下载已写入的键。
12. 资产地址非 GitHub（夹具 `example.com`）→ 仅直连，行为与改动前一致。

## T5 文档

- `README.md` / `README.en.md`：下载安装一节补一句——应用内下载更新包自动优先走加速镜像，
  失败/停滞/内容不符自动换源，最后回退官方直连；每个包按官方 SHA-256 校验。
- 隐私政策 `policy_p3_p6`（`values` / `values-zh-rCN` / `values-zh-rTW` / `values-ja` / `values-ko` 的 `strings_policy.xml`）：
  原文「从 GitHub 下载服务器获取安装包、不传输任何用户数据」不再属实，改为如实表述
  （经第三方加速镜像、对方可见 IP、校验不过不装）；第三节标题与引语改为「网络连接与数据去向」口径
  （原文「由您主动配置的网络功能」对 GitHub 与镜像不成立）；`NvPolicyText.LAST_UPDATED` 改为 2026-11-30。
  政策版本号是否 +1 当时挂起——**2026-11-30 项目所有者拍板：升 4**（全文完成后落地于 NvPolicyText.VERSION，
  老用户下次启动重新征求同意；见 spec §7-7）。

## T6 验证

- 全量单测绿；`gitleaks` 零泄漏。
- 模拟器冒烟（真实系统下载器）：临时把级联前三个源指向本机假服务——「恒 404」（报错换源）、
  「黑洞」（停滞换源）、「200 非 APK」（校验失败换源）——冒烟后还原；随后用生产源表跑通
  真实镜像下载 → SHA-256 校验通过 → 系统安装器拉起。
- 独立子代理复审 diff。
