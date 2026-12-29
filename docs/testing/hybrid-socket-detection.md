# 双模控制通道快速断链检测策略（R11-03）

## 结论

双模本地/预连接控制通道现在只在 `markAdmitted()` 后启用更快的断链检测：心跳 `1s`、读空闲 `4s`、写阻塞 `3s`；未准入前仍是心跳 `2s`、读空闲 `8s`、写阻塞 `5s`，并保留 `10s` 准入截止。默认/标准路径（主线、纯本地群组，以及所有未显式传策略的 `GroupSocketHost`、`GroupSocketClient`、`GroupSocketChannel`、`GroupNetworkRuntime`）保持原阈值不变。

本轮真实回环对照中，双模已准入通道的单向静默关闭从约 `8s` 降到约 `4s`，写阻塞关闭从约 `5s` 降到约 `3s`；`2–2.5s` 短抖动仍恢复且不关闭，`1s` 心跳不会掩盖断链，已准入通道仍可跨过 `10s` 准入截止。协议、TCP `8890`、4 字节大端 framing、PAKE/`SecureGroupChannel`、`GroupControl`/`GroupMessage` 载荷、准入语义与 R10 切云时序均未改动。

## 基线、候选与接线位置

- 基线：`9c335dcbd606c9ac0aca6f7ca4ba76dcdffe80ca`（含 R10、R11-01、R11-02）。
- 分支/工作区：`codex/r11-detection` / `../r11-detection`。
- 候选 commit：本文件所在的 `codex/r11-detection` 原子提交（实际 SHA 以 `[HANDOFF]` 为准）。

策略定义与接入：

| 文件 | 变更 |
| --- | --- |
| `GroupSocketTransport.kt` | 新增小型可配置数据类 `GroupSocketDetectionPolicy`，内置 `Standard` 与 `HybridAdmitted`；`GroupSocketChannel`、`GroupSocketHost`、`GroupSocketClient` 增加带标准默认值的尾随策略参数 |
| `GroupNetworkRuntime.kt` | 构造参数增加默认为 `Standard` 的 `socketPolicy`，并原样传给该类创建的所有 `GroupSocketHost`/`GroupSocketClient` |
| `GroupHybridRuntime.kt` | 仅本地控制网络和预连接控制网络创建 `GroupNetworkRuntime` 时显式传入 `HybridAdmitted`；自定义 `localNetworkFactory` 注入路径不受影响 |
| `SocketFaultHarness.kt` | 仅增加可选 `policy` 参数，默认 `Standard`，同时传给夹具的宿主与客户端 |

`GroupRuntime` 没有传入策略，纯本地群组不会持双模策略。

## 策略表

| 状态 | 心跳 | 读空闲 | 写阻塞 | 准入截止 | watchdog |
| --- | --- | --- | --- | --- | --- |
| 默认/标准策略（主线、纯本地、未传策略调用方） | `2s` | `8s` | `5s` | `10s` | `100ms` |
| 双模策略、通道未 `markAdmitted()` | `2s`（标准） | `8s`（标准） | `5s`（标准） | `10s` | `100ms` |
| 双模策略、通道已 `markAdmitted()` | `1s` | `4s` | `3s` | 沿用原语义豁免 | `100ms` |

实现要点：

- watchdog 每次检查先读取一次 `admitted`，未准入时读/写阈值强制取 `Standard`；准入后才使用通道策略中的 `4s/3s`。
- 双模通道进入准入后，在 `timerLock` 保护下递增心跳代际、取消旧的 `2s` 定时任务，再按 `1s` 周期重排心跳。旧任务即使已在执行，也会因代际不匹配而不能继续发心跳。
- `close()` 递增代际并取消 watchdog 与心跳，避免切换或关闭后遗留旧定时任务。
- 读循环 `socket.soTimeout = 8_000` 未改；已准入双模通道的 `4s` 读空闲由 `100ms` watchdog 判定并关闭 Socket，从而唤醒阻塞中的读循环。
- `sendFinal` 的 `1s` 兜底、写队列、PAKE、加密、帧格式与准入事件均未改。

## 默认真实回环复跑与双模对照

夹具沿用 R11-02 的真实本机回环 TCP 三层结构：`GroupSocketHost`、`GroupSocketClient` 与可独立暂停两个方向的 `LoopbackFaultProxy`。认证、`Join`/`Roster` 准入、心跳、读循环和 watchdog 全部走生产代码。R11-02 的 `GroupSocketFaultInjectionTest` 文件与 5 个断言原样保留。

全量门禁中的本轮实测（毫秒为测试标准输出原始值；双模侧使用 `SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)`）：

| 观测项 | 改造前 R11-02 文档值（`9c335dc`） | 本轮默认策略复跑 | 本轮双模已准入策略 |
| --- | --- | --- | --- |
| 2.6s 窗口单方向心跳 | `1` 帧 / `29` 字节 | `1` 帧 / `29` 字节（双向） | `2` 帧 / `58` 字节（双向） |
| 单向静默关闭（宿主→客户端暂停） | `7_951ms` | `7_950ms` | `3_953ms` |
| 写阻塞关闭（真实回环反压） | `5_055ms` | `5_064ms` | `3_050ms` |
| 双向静默关闭 | 宿主/客户端均 `7_898ms` | 宿主/客户端均 `7_896ms` | 宿主/客户端均 `3_875ms` |
| 已准入后跨过 `10s` 准入截止 | `10_606ms` 仍存活 | `10_606ms` 仍存活 | `10_607ms` 仍存活 |

补充对照：

- 默认策略短抖动：三个 `3s` 停顿（两个单向 + 一个双向）均恢复，通道不关闭，恢复后双向 `Notice` 可收发。
- 双模策略短抖动：`2.2s` 宿主→客户端、`2.4s` 双向、`2.0s` 客户端→宿主三次停顿均恢复且不关闭，恢复后双向 `Notice` 可收发。
- 长静默下双模 `1s` 心跳：`2.6s` 时双方仍在线，随后均在约 `3.9s` 因读空闲关闭；暂停期间双向转发字节为 `0`，说明心跳只写入本地缓冲，不能证明对端存活。
- 单向静默期间反向 `Notice` 仍可送达；写阻塞、单向静默和双向静默的暂停方向转发字节均为 `0`，未见字节泄漏。
- 关闭断言窗口：双模读空闲 `3.5–5.0s`，双模写阻塞 `2.5–4.0s`；实测略早于理论 `4s` 来自 100ms watchdog 粒度以及暂停时最后一次成功读的观测相位。

## 可控时钟与调度单测

`GroupSocketTransportTest` 新增 7 个用例，使用可控 `nowMs` 时钟与可记录定时任务的调度器验证：

- 策略默认值为 `2s/8s/5s`，双模已准入策略为 `1s/4s/3s`。
- 默认策略在时钟 `7_999ms` 仍存活、`8_000ms` 读空闲关闭；写阻塞在 `4_999ms` 仍存活、`5_000ms` 关闭。
- 双模策略未准入时读空闲仍在 `8s`、写阻塞仍在 `5s` 关闭；`markAdmitted()` 后才分别在 `4s`、`3s` 关闭。
- 未准入双模真实回环通道在持续刷新读活动的情况下存活至 `10s`，时钟到 `10_000ms` 才因准入截止关闭。
- `markAdmitted()` 后旧的 `2s` 心跳 Future 被取消、新 `1s` 心跳生效、watchdog 不受影响；`close()` 后 watchdog 与心跳均取消，调度器可正常终止。

## 状态机理论预算（非端到端首帧实测）

在正常调度、公网在线且持续断链的前提下，按 R10 既有状态机模型估算：

- 成员：约 `4s` 底层检测（`T0`）+ `5s` 断链截止 + `≤1s` Tick 错相，理论约 `≤10s` 才发出整组切云请求。
- 宿主：约 `4s` 底层检测（`T0`）+ `7s` 该成员截止 + `≤1s` Tick 错相，理论约 `≤12s` 才发出整组切云请求。

以上是检测加状态机的组合预算，**不是**端到端首帧恢复实测；未计入控制面请求往返、`CLOUD` 快照、本地媒体排空、Volc RTC 建连、ICE/DTLS、远端首帧解码和蓝牙/扬声器输出。底层检测与状态机事件仍可能因真实调度而偏移，不能把阈值简单相加后当作真机恢复时间保证。

## 全量验证与统计

| 命令 | 结果 | 关键统计 |
| --- | --- | --- |
| `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` | PASS（`5m45s`，76 个任务执行） | `testGroupPreviewUnitTest`：52 suites / 372 tests / 0 failures / 0 errors / 0 skipped；`testGroupPreviewReleaseUnitTest`：1 suite / 1 test 通过（既有构建过滤仅含 `GroupReleaseCloudPolicyTest`）；两套 lint 与 `assembleGroupPreview` 通过 |
| `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | PASS（`29s`，39 个任务执行） | 产出 groupPreview AndroidTest APK |

关键类 XML 统计：

- `GroupSocketTransportTest`：13/13 通过。
- `GroupSocketFaultHybridPolicyTest`：5/5 通过（新增）。
- `GroupSocketFaultInjectionTest`：5/5 通过（R11-02 原样基线）。
- `GroupHybridFallbackContinuityTest`：13/13 通过（R10 无回归）。
- `GroupHybridMemberAdmissionTest`：3/3、`GroupHybridSessionOrchestratorTest`：32/32 通过（R11-01 无回归）。
- `GroupHybridRuntimeMutualExclusionTest`：5/5、`GroupNetworkReleaseTest`：2/2 通过。

定向复跑（`--rerun-tasks`）也实际执行了 `GroupSocketTransportTest`、`GroupSocketFaultHybridPolicyTest` 与 `GroupSocketFaultInjectionTest`，结果与上述一致。

## 未验项与遗留风险

- 本机 `adb devices -l` 输出为空，没有真机或模拟器，因此 `connectedGroupPreviewAndroidTest` 未执行，也无设备型号/API 可记录。
- 未验证真机 Wi-Fi Direct / 局域网上的弱网抖动、丢包、乱序、半开连接、射频复位、后台限制、Doze、锁屏省电和蓝牙路由对 `1s` 心跳及 `4s/3s` 检测的实际影响。
- 未验证双机真机双模切云/回切体验与端到端可听首帧时延；本报告的毫秒值是回环 Socket 与可控时钟观测，不等同于道路/弱网实测。
- 现有 `testGroupPreviewReleaseUnitTest` 的构建过滤只运行 `GroupReleaseCloudPolicyTest`，本单不改构建文件；新增群组控制面单测只在 `testGroupPreviewUnitTest` 范围执行。

## 回滚方式

使双模策略回退到标准默认即可，无需协议或数据迁移：

1. 在 `GroupHybridRuntime.kt` 的两处本地/预连接 `GroupNetworkRuntime(...)` 调用中移除 `socketPolicy = GroupSocketDetectionPolicy.HybridAdmitted`，或显式改为 `socketPolicy = GroupSocketDetectionPolicy.Standard`。
2. 保留 `GroupSocketDetectionPolicy` 的默认 `Standard` 定义；所有未传策略的调用方立即回到 `2s/8s/5s`，`GroupSocketChannel` 也不会在 `markAdmitted()` 后重排心跳。
3. 若需完全恢复 R11-02 状态，可整体 revert 本原子提交；R11-02 基线测试与夹具默认行为不受影响。
