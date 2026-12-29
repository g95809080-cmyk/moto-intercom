# 双模本地媒体连续失败恢复（R11-04）

## 结论

控制通道（TCP/心跳）仍健康、但本地 WebRTC 媒体在 `10s` 内连续失败耗尽原地重启预算时，双模会话不再静默停在无声状态：

- 公网在线时，当前有效 lease 前 `2` 次失败仍原地 `RestartLink`，不切云；第 `3` 次耗尽预算后通过既有 `requestAutomaticFallback` 发一笔 `SwitchTransport(CLOUD)`（reason=`LOCAL_LINK_LOST`，既有合法值），同一分派内生效，同 epoch 去重、在途不重复。
- 发出切云请求时不会提前 `StopLocalTransportAndMedia`，仍由既有 `CLOUD` 快照 + 排空屏障（释放成功才启动 RTC）保证无双路音频。
- `cloudOffline == true` 时第 `3` 次失败不切云、不再原地重启；前 `2` 次本地重启仍可用。公网恢复（`BatchReceived` / `Resumed`）后同一分派内重判：媒体仍耗尽则补发一次兜底；媒体已先恢复则不触发。
- 媒体健康恢复时（`LocalAudioAvailable(true)`、充分 `LocalVoiceEvidence` / `LinkConfirmed`、新 local epoch、新本地通道、或重建出新的有效 lease）清除耗尽状态与预算，后续一次失败重新从预算第 `1` 次开始。
- 过期 lease、旧 epoch、旧 channel、伪造/错成员的 `LocalMediaFailed` 在消耗预算前即被忽略，不会误切云。
- host 与 client 两侧一致；host 收到成员 `RestartLink` 也走同一预算与耗尽升级路径。

协议、framing、PAKE、`GroupControl` / `GroupMessage`、云快照字段与 `FALLBACK_TRANSPORT_REASONS` 均未改动；未新增 reason 或 wire 字段，未触碰运行时事件模型。

## 基线、候选与改动范围

- 基线：`4393be340dad44f239eec16455af1faa728ada2d`（含 R10、R11-01、R11-02、R11-03）。
- 分支/工作区：`codex/r11-media-recovery` / `../r11-media-recovery`。
- 候选 commit：本文件所在的 R11-04 原子提交（实际 SHA 以 `[HANDOFF]` 为准）。
- 改动文件：

| 文件 | 变更摘要 |
| --- | --- |
| `GroupHybridSessionOrchestrator.kt` | 增加媒体失败耗尽状态、有效 lease 门禁、重复回调去重、恢复清理与离线恢复重判；保持既有 reason 与切云/排空流程 |
| `GroupHybridSessionOrchestratorTest.kt` | 将原 host 第 3 次失败“无任何 effect”的旧断言更新为新语义，保留 7s 断链去重覆盖；其余回归原样保留 |
| `GroupHybridMediaRecoveryTest.kt`（新增） | 虚拟时钟覆盖 host/client 第 3 次升级、前 2 次不切云、在途去重、离线、恢复重臂、stale/old epoch/旧 channel、RestartLink 路径 |
| `docs/testing/hybrid-media-recovery.md`（新增） | 记录基线复现、修复策略、实跑统计与未验项 |

契约变更：无。未改协议、字段、reason、准入语义、R10 5s/7s 时序与媒体互斥屏障。

## 基线复现（4393be3）

基线 `handleLocalMediaFailed` 先调用 `canRestartLocalMediaPair(pair, nowMs())`：同一 pair 在 `10s` 窗口内最多原地重启 `2` 次；第 `3` 次返回 `false` 后直接 `return`，既不再重建媒体，也不触发自动切云。控制 TCP 心跳仍健康，因此 R10 的 `5s/7s` 断链兜底不会发生，会话会停在无声状态。

在基线代码上先用虚拟时钟运行新增 `GroupHybridMediaRecoveryTest` 的 host/client 两条第 3 次失败用例：

- 运行命令：
  `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest --tests "com.kuma.motointercom.group.hybrid.GroupHybridMediaRecoveryTest.hostThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia" --tests "com.kuma.motointercom.group.hybrid.GroupHybridMediaRecoveryTest.clientThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia"`
- 结果：`BUILD FAILED`，`2 tests completed, 2 failed`；两条用例的前两次原地恢复断言均通过，随后第 3 次在读取 `SwitchTransport` 时抛出 `NoSuchElementException: List is empty`（`GroupHybridMediaRecoveryTest.kt:265` / `:621`）。
- 对应 XML 摘要：`tests="2" failures="2" errors="0" skipped="0"`。
- 复现语义：host 前两次各产生一笔 `OpenLocalMedia`（新 link generation）；client 前两次各产生一笔 `RestartLink` 控制信号；第 3 次均没有 `OpenLocalMedia`、`CloseLocalMedia`、`SwitchTransport` 或 `StopLocalTransportAndMedia`。

## 修复策略与状态机

### 状态字段

| 字段 | 作用 |
| --- | --- |
| `localMediaRestartTimestamps: Map<GroupPair, ArrayDeque<Long>>` | 沿用既有 `10s` 窗口、最多 `2` 次原地重启预算 |
| `localMediaExhaustedLinks: Map<GroupPair, GroupLinkLease>` | 记录耗尽时的当前 link lease；一旦存在即不再原地重启，直到恢复/新 link/新 epoch/新通道 |
| `lastLocalMediaFailedLink: Map<GroupPair, GroupLinkLease>` | 忽略同一 lease 的重复/迟到 `LocalMediaFailed`，防止重复回调消耗预算 |

三个状态在 `finish()`、`beginDrainLocal()`、`startLocalTransportEpoch()`、`promotePreconnectToLocal()` 与新通道/健康恢复时统一清理。

### 有效 lease 门禁（先校验，再消耗预算）

`LocalMediaFailed` 必须同时满足以下条件才进入预算判定：

1. `mediaPhase == HybridMediaPhase.LOCAL_ACTIVE` 且 `event.epoch == activeLocalEpoch`；
2. `lease.local.deviceId == endpoint.deviceId`（本端 lease）；
3. `openedLocalLeases[lease.peer.deviceId] == lease`（当前实际打开的媒体 lease）；
4. `lease.matches(effectiveLocalView(), participation)`（成员状态、channel、incarnation 与当前 link 仍有效）。

不满足即直接返回：不写预算、不写耗尽状态、不发切云。之后若同一 link 再次上报失败，由 `lastLocalMediaFailedLink` 去重。

### 失败决策

1. 预算窗口内第 `1`、`2` 次：`canRestartLocalMediaPair` 记录时间戳并返回 `true`。
   - host：移除当前 pair 的 `hostLocalLinks`，`reconcileHostLocalAuthority()` 生成新 link generation，`reconcileLocalMedia()` 关闭旧 lease 并 `OpenLocalMedia` 新 lease。
   - client：发既有 `GroupMessage.RestartLink`，等待 host 广播新 roster/link。
2. 第 `3` 次（或耗尽状态已存在）：写入 `localMediaExhaustedLinks[pair] = link`，不重启、不关闭媒体。
3. 每次 `dispatch` 尾部统一执行 `evaluateLocalFallbackDeadlines(now)`：
   - 若 `cloudOffline`，直接返回（不切云、不循环重启）。
   - 否则 `hasExhaustedCurrentLocalMedia()` 检查耗尽 link 是否仍是当前已打开且有效的 lease；满足则调用 `requestAutomaticFallback("LOCAL_LINK_LOST", ...)`。
   - `fallbackRequestedEpoch` 保证同 transport epoch 只发一笔在途请求；重复失败、重复 `Tick`、重复 `BatchReceived` 不会产生第二笔。
   - 不输出 `StopLocalTransportAndMedia`，本地媒体继续保持到 `SnapshotApplied(CLOUD)` 触发 `DRAINING_LOCAL`。

### 离线与公网恢复

- `cloudOffline == true` 期间：前 `2` 次仍可按既有预算本地重启；第 `3` 次标记耗尽后静默保持，不切云、不再重启、不无限风暴。
- `BatchReceived` / `Resumed` 将 `cloudOffline` 置回 `false` 后，同一分派尾部会再次执行 `evaluateLocalFallbackDeadlines`：媒体仍耗尽则补发一笔 `SwitchTransport(CLOUD)`；若媒体已恢复则状态已清空，不触发。
- 离线期间 `LocalAudioAvailable(true)`、充分语音证据或新 epoch/通道仍可恢复并清空耗尽状态。

### 健康恢复清理

| 恢复信号 | 清理范围 |
| --- | --- |
| `LocalAudioAvailable(true)` | 清空全部 pair 的耗尽/预算/去重状态 |
| 充分 `LocalVoiceEvidence`（host 与 client） | 清理对应 pair |
| 收到 `LinkConfirmed` / host 收到 `AudioAvailable(true)` | 清理对应 pair / 对端 pair |
| 新 local epoch（`beginDrainLocal`、`startLocalTransportEpoch`、`promotePreconnectToLocal`） | 清空全部 |
| host 对端接入新通道（替换旧 channel） | 清理该对端相关 pair，并移除旧 `hostLocalLinks` 使旧 lease 失效 |
| client 认证新通道或本地通道关闭 | 清空全部；新通道有旧连接时清空本端 links 并关闭旧媒体 |
| `reconcileLocalMedia` 发现 exhausted 之外的新 link / channel revision 变化 | 清理对应 pair（重启自身产生的新 link 不会触发误清理） |
| `finish()` | 清空全部 |

清理后，下一次有效失败从预算第 `1` 次开始。

### host 成员 `RestartLink` 路径

host 在 `GroupMessage.RestartLink` 分支先校验当前 `hostLocalLinks[pair]?.lease == body.link` 且发送者在 pair 内，再调用同一 `canRestartLocalMediaPair(pair, body.link, nowMs())`：

- 预算未耗尽：沿用原逻辑原地重建；
- 预算耗尽：标记 exhausted，不再重建，由同一分派尾部的 `evaluateLocalFallbackDeadlines` 触发一次切云，避免成员侧已计费而 host 静默死端。

## 测试覆盖与实跑证据

### 新增 `GroupHybridMediaRecoveryTest`（12 条）

| 用例 | 覆盖点 |
| --- | --- |
| `hostThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia` | host 前 2 次原地重启不切云；第 3 次单笔 `SwitchTransport(CLOUD)`、reason=`LOCAL_LINK_LOST`、不提前 drain；重复失败/Tick 去重；随后 CLOUD 快照触发 `StopLocalTransportAndMedia` + `DRAINING_LOCAL` |
| `hostCloudOfflineHoldsExhaustionThenEscalatesOnceAfterPollRecovers` | host 离线前 2 次仍重启、第 3 次不切云不重启；离线重复失败/Tick 无风暴；`BatchReceived` 恢复后单笔切云；后续重复恢复/Tick/失败不重复 |
| `hostMediaHealthRecoveryBeforeCloudReturnsClearsExhaustionAndRearmsBudget` | host 离线耗尽后 `LocalAudioAvailable(true)` 清理；公网恢复不切云；在线后失败从预算 1 重计，第 3 次才切云 |
| `hostVoiceEvidenceBeforeCloudReturnsClearsExhaustion` | host 离线耗尽后充分 `LocalVoiceEvidence` 清理，公网恢复不切云 |
| `hostStaleLeaseOldEpochAndForgedLeaseDoNotConsumeBudgetOrEscalate` | host 旧 generation lease、旧 epoch、伪造 generation、错本地成员 lease 均忽略且不耗预算；第 2 次有效失败仍可重启，第 3 次才切云 |
| `hostNewChannelClearsExhaustionAndStaleOldChannelFailureIsIgnored` | host 对端新通道清理耗尽/预算并生成新 link；旧通道 lease 失败忽略；公网恢复不切云；新 lease 首次失败重新原地重启 |
| `hostNewLocalEpochClearsExhaustionBeforeCloudRecovery` | host 新 local epoch 触发 drain/新 epoch 后清空耗尽，公网恢复不切云 |
| `hostMemberRestartLinkSignalsEscalateAfterBudgetExhausted` | host 收到成员 `RestartLink`：前 2 次重建、过期信号忽略、第 3 次单笔切云、重复耗尽信号不重复 |
| `clientThirdCurrentLeaseFailureEscalatesOnceToCloudWithoutDrainingLocalMedia` | client 前 2 次发 `RestartLink` 不切云；第 3 次不发重启、单笔 `SwitchTransport(CLOUD)`、不提前 drain；重复失败/Tick 去重 |
| `clientCloudOfflineHoldsExhaustionAndMediaRecoveryBeforeResumeClearsAndRearmsBudget` | client 离线耗尽不切云；`LocalAudioAvailable(true)` 后 `Resumed` 不切云；在线后失败从预算 1 重计 |
| `clientCloudOfflineExhaustionEscalatesOnceAfterResume` | client 离线耗尽后 `Resumed` 恢复同一分派单笔切云、不提前 drain、后续不重复 |
| `clientDuplicateStaleLeaseAndOldEpochFailuresDoNotConsumeBudget` | client 同一 lease 迟到重复回调、旧 epoch、新 roster 后旧 lease 均忽略且不耗预算；第 2 次有效失败仍重启，第 3 次才切云 |

### 既有测试调整与回归

`GroupHybridSessionOrchestratorTest` 原 `hostPeerDropGraceIsSevenSecondsAndAudioJitterRestartsInPlaceWithoutSwitchingToCloud` 在第 3 次媒体失败处仍断言无切云，与新语义冲突；已改为 `hostMediaJitterRestartsInPlaceThenEscalatesAfterBudgetExhausted`：仍验证前 2 次原地重启不切云，第 3 次单笔 `SwitchTransport(CLOUD)`，随后 7s 断链 deadline 不重复发第二笔。R10 5s/7s 首次切云覆盖由既有 `hostPeerDropTimersCancelOnRecoveryExitOrGenerationChange`、`hostLegacyPeerDropGraceIsAlsoSevenSeconds`、`memberFastPathRetriesAtZeroTwoFourSecondsAndSwitchesAtFiveSecondDeadline` 等用例保持，未删除覆盖。

最终代码树全量门禁 XML 统计（2026-12-29T15:50Z）：

| 测试集 | Suites | Tests | Failures | Errors | Skipped |
| --- | --- | --- | --- | --- | --- |
| `testGroupPreviewUnitTest` | 53 | 384 | 0 | 0 | 0 |
| `testGroupPreviewReleaseUnitTest` | 1 | 1 | 0 | 0 | 0 |

关键套件：

| 套件 | Tests | Failures |
| --- | --- | --- |
| `GroupHybridMediaRecoveryTest` | 12 | 0 |
| `GroupHybridSessionOrchestratorTest` | 32 | 0 |
| `GroupHybridFallbackContinuityTest` | 13 | 0 |
| `GroupHybridFallbackMediaBarrierTest` | 2 | 0 |
| `GroupHybridMemberAdmissionTest` | 3 | 0 |
| `GroupHybridRuntimeMutualExclusionTest` | 5 | 0 |
| `GroupHybridEndToEndHttpTest` | 1 | 0 |
| `GroupSocketFaultInjectionTest` | 5 | 0 |
| `GroupSocketFaultHybridPolicyTest` | 5 | 0 |

由此确认：

- host/client 第 3 次升级、前 2 次不切云、在途去重、离线不切且恢复重判、媒体先恢复不切、stale 不耗预算、恢复后重计均有虚拟时钟断言；
- R10 切云时序、首入房、手动切换/回切、R11-01 授权后准入、R11-02/03 Socket 故障与检测、媒体互斥屏障与既有 fallback continuity 均未回归。

### 必跑命令实跑

| 命令 | 结果 |
| --- | --- |
| `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` | PASS（`BUILD SUCCESSFUL in 3m 4s`；106 tasks，11 executed、95 up-to-date；debug 384 项、release 1 项全部通过；两套 lint 与 assemble 通过） |
| `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | PASS（`BUILD SUCCESSFUL in 12s`；64 tasks，6 executed、58 up-to-date） |
| `connectedGroupPreviewAndroidTest` | 未执行：`adb devices -l` 仅输出 `List of devices attached`，无可用设备 |

补充：定向重跑 `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest --tests "com.kuma.motointercom.group.hybrid.GroupHybridMediaRecoveryTest"` 为 PASS（12/12），全量门禁中该套件同样真实执行（非 UP-TO-DATE）。

## 理论时序

### 公网在线：host（client 对称，仅本地重启动作不同）

| 时刻/事件 | 行为 | 关键 effect |
| --- | --- | --- |
| `t0` 当前 lease 第 1 次 `LocalMediaFailed` | 预算 1，原地重启 | host：`CloseLocalMedia(old)` + `OpenLocalMedia(new link)`；client：`RestartLink`；无 `SwitchTransport` |
| `t0+2s` 新 lease 第 2 次失败 | 预算 2，原地重启 | 再次新 link；无 `SwitchTransport` |
| `t0+3s` 新 lease 第 3 次失败 | 预算耗尽，标记 exhausted，不重启 | 同一分派尾部 `SwitchTransport(CLOUD, LOCAL_LINK_LOST)`；无 `StopLocalTransportAndMedia`；`mediaPhase` 仍 `LOCAL_ACTIVE` |
| 重复第 3 次失败 / `Tick` | 同 epoch 去重 | 无第二笔 `SwitchTransport` |
| `SnapshotApplied(CLOUD, epoch+1)` | 进入既有排空屏障 | `StopLocalTransportAndMedia(oldEpoch)`；`DRAINING_LOCAL`；待 `LocalTransportDisposed` 后才按既有路径启动 CLOUD RTC |

### 公网离线与恢复

| 时刻/事件 | 行为 |
| --- | --- |
| `PollFailed`（本地活跃） | `cloudOffline = true`，保留本地通话 |
| 离线第 1/2 次失败 | 仍按既有预算原地重启，不切云 |
| 离线第 3 次及后续失败 | 标记 exhausted，不重启不切云不 drain；无重启风暴 |
| 离线期间媒体健康恢复（如 `LocalAudioAvailable(true)`） | 清空 exhausted/预算 |
| `BatchReceived` / `Resumed` 使 `cloudOffline=false` | 同一分派尾部重判：仍 exhausted 且当前 lease 有效 → 单笔 `SwitchTransport(CLOUD, LOCAL_LINK_LOST)`；已恢复 → 无切云 |

## 未验证项与遗留风险

- 本机 `adb devices -l` 无设备，`connectedGroupPreviewAndroidTest` 未执行；无真机双机实测。
- 未验证真实 RTC 首帧、真实 WebRTC ICE/DTLS 断连回调时序与真实网络公网恢复时延；本轮为虚拟时钟 + 编排器事件/既有回环测试夹具验证。
- 未进行蓝牙、实际道路、真实换网/弱网与真实双路音频主观听感验收；云端无双路音频仍依赖既有 `CLOUD` 快照 + 排空屏障测试保证。
- 若底层 WebRTC 持续坏掉但既不回调 `MediaFailed`，也不产生任何健康/新 epoch/新通道事件，编排器无法凭空观测；此时仍只能由 R10 断链或其他连接事件兜底。该边界不在本轮事件契约内。
- 本任务只跑群组预览 `assembleGroupPreview`，未执行 `assembleGroupPreviewRelease`（正式发布签名流程不在本单范围）。
