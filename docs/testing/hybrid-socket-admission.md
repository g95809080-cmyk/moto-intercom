# 双模控制通道准入与 10 秒超时验证记录（R11-01）

## 结论

双模本地成员与预连接成员此前在收到宿主合法 `Welcome`/`Roster` 后没有发出准入 effect，导致正常控制通道在约 10 秒时被 `GroupSocketChannel` 的准入 watchdog 误关。修复后：

- 本地成员收到宿主授权的 `Welcome`/`Roster` 后发出 `AdmitLocalChannel`。
- 预连接成员收到宿主授权的 `Roster` 后发出 `AdmitPreconnectChannel`。
- 仅完成 TCP/PAKE 认证（`LocalAuthenticated`/`PreconnectAuthenticated`）不会准入。
- 伪造/未授权 roster（非当前宿主、非当前本地房间、self 非 `ADMITTED`）不会准入，未准入通道仍在 10 秒关闭。
- `10_000` 超时常量、`markAdmitted()` 语义、wire/control 消息、双模宿主与纯本地路径未改动。

## 基线复现

基线：`codex/group-radio-r5` @ `4537ad3eb87f674de899813cb3e7caf2e393298c`，仅新增测试、未修改生产代码。

执行命令：

```powershell
.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest `
  --tests 'com.kuma.motointercom.group.hybrid.GroupHybridSessionOrchestratorTest.memberLocalChannelAdmitsOnlyAfterHostAuthorizedWelcomeOrRoster' `
  --tests 'com.kuma.motointercom.group.hybrid.GroupHybridSessionOrchestratorTest.memberPreconnectChannelAdmitsOnlyAfterHostAuthorizedRoster' `
  --tests 'com.kuma.motointercom.group.hybrid.GroupHybridMemberAdmissionTest' `
  --tests 'com.kuma.motointercom.group.GroupSocketTransportTest'
```

基线结果：11 个用例中 4 个失败，均为“授权后未准入”：

- `GroupHybridMemberAdmissionTest#localMemberAdmitsRealLoopbackChannelAfterAuthorizedRosterAndSurvivesPastDeadline`：`The host-authorized roster must admit the local member expected:<1> but was:<0>`。
- `GroupHybridMemberAdmissionTest#preconnectMemberAdmitsRealLoopbackChannelAfterAuthorizedRosterAndSurvivesPastDeadline`：`The host-authorized roster must admit the preconnect member expected:<1> but was:<0>`。
- `GroupHybridSessionOrchestratorTest#memberLocalChannelAdmitsOnlyAfterHostAuthorizedWelcomeOrRoster`：授权 `Roster` 后无 `AdmitLocalChannel`。
- `GroupHybridSessionOrchestratorTest#memberPreconnectChannelAdmitsOnlyAfterHostAuthorizedRoster`：授权 `Roster` 后无 `AdmitPreconnectChannel`。

同批基线中以下用例通过，证明缺口在“成员准入 effect”而非 Socket 本身：

- `GroupSocketTransportTest` 6/6 通过：手动 `markAdmitted()` 的真实回环通道可存活超过 10 秒并收发控制消息；未准入通道在可控时钟 10 秒被关闭。
- `GroupHybridMemberAdmissionTest#unadmittedLoopbackChannelClosesAtDeadlineEvenWhileControlMessagesKeepReadsFresh` 通过：即使持续收发保持读超时新鲜，未准入通道仍在 10 秒被准入 watchdog 关闭。

## 根因

`GroupSocketChannel.startTimers()` 的 watchdog 使用：

```kotlin
!admitted.get() && now - created >= 10_000
```

只有 `markAdmitted()`（由 `GroupNetworkEffects.admit` 触发）能豁免。静态检查与基线测试共同确认：

- 双模宿主路径在收到 `Join` 并校验云端成员资格后已发 `AdmitLocalChannel` / `AdmitPreconnectChannel`；纯本地 `GroupSessionOrchestrator` 也有 `AdmitChannel`。
- 双模成员侧 `handleClientLocalControl` 处理 `Welcome`/`Roster` 时只调用 `applyLocalRosterFromHost`，未发 `AdmitLocalChannel`。
- 预连接成员侧 `handlePreconnectControl` 处理 `Roster` 时只更新 `preconnectLatestRoster` 与就绪状态，未发 `AdmitPreconnectChannel`。

结果：正常成员通道在授权成功后仍保持 `admitted = false`，约 10 秒后被误关，进而触发现有断链自救/回切或切云逻辑。

## 修复

仅修改 `GroupHybridSessionOrchestrator.kt`，未改 `GroupSocketTransport.kt`、`GroupNetworkRuntime.kt`、`SecureGroupChannel.kt` 或运行时直传路径：

- 新增 `hostAuthorizedRoster(roster)` 校验：`roster` 未结束、宿主为当前本地宿主且处于 `ADMITTED`、`roster.key` 为当前本地房间 key、self `deviceId/runtimeId` 在 roster 中且为 `ADMITTED`。
- `handleClientLocalControl`：
  - `Welcome` 校验 `control.member` 为 self 且 roster 含 self 的 `ADMITTED` 条目，并满足 `hostAuthorizedRoster`，之后应用 roster 并发 `AdmitLocalChannel(epoch, channelId)`。
  - `Roster` 仅在满足 `hostAuthorizedRoster` 时应用并发 `AdmitLocalChannel(epoch, channelId)`。
- `handlePreconnectControl`（成员侧 `Roster`）：仅在满足 `hostAuthorizedRoster` 时记录最新 roster、置就绪并发 `AdmitPreconnectChannel(epoch, channel)`。
- 准入仍通过既有 `GroupHybridRuntime` 的 `localNetwork.admit` / `preconnectNetwork.admit` 调用 `markAdmitted()`，1:1 映射语义不变。

授权边界：`LocalAuthenticated` / `PreconnectAuthenticated` 后仍只发送 `Join` 或记录待准入通道；未授权或伪造 roster 不会发出准入 effect，通道继续受 10 秒准入 watchdog 约束。

## 测试覆盖

新增/扩展测试：

- `GroupHybridSessionOrchestratorTest`
  - `memberLocalChannelAdmitsOnlyAfterHostAuthorizedWelcomeOrRoster`：TCP 认证后不准入；self `WAITING`、异宿主 roster 不准入；授权 `Roster` 与 `Welcome` 分别发出 `AdmitLocalChannel`。
  - `memberPreconnectChannelAdmitsOnlyAfterHostAuthorizedRoster`：`PreconnectAuthenticated` 后不准入；self `WAITING` 不准入；授权 `Roster` 发出 `AdmitPreconnectChannel`。
- `GroupHybridMemberAdmissionTest`（新增）
  - 真实回环 Socket + 可控时钟：本地成员仅在授权 `Roster` 后发出 `AdmitLocalChannel` 并由运行时等效执行器调用 `markAdmitted()`；时钟推进至 14 秒、每 2 秒双向收发真实 `GroupControl`，两端通道保持存活且未关闭。
  - 同一套真实回环链路验证预连接成员在授权 `Roster` 后发出 `AdmitPreconnectChannel`、准入并存活超过 10 秒。
  - 未准入回环通道在持续收发保持读新鲜的情况下仍于 10 秒准时关闭。
- `GroupSocketTransportTest`（仅追加已准入存活测试）
  - `admittedLoopbackChannelSurvivesPastAdmissionDeadlineAndExchangesControlMessages`：真实 `GroupSocketHost`/`GroupSocketClient` 完成 PAKE、`Join`、`Roster` 准入后实际等待 10.6 秒，双向收发合法 `GroupControl.Notice` 成功且无失败回调。

## 实跑验证

以下命令均在专属 Worktree `r11-admission`（分支 `codex/r11-admission`）实跑：

| 命令 | 结果 | 关键统计 |
| --- | --- | --- |
| `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` | PASS | BUILD SUCCESSFUL，3m51s；`testGroupPreviewUnitTest` 355/355 通过（0 失败/0 跳过），含 `GroupHybridSessionOrchestratorTest` 32/32、`GroupHybridMemberAdmissionTest` 3/3、`GroupSocketTransportTest` 6/6；`testGroupPreviewReleaseUnitTest` 1/1（仓库配置仅含 `GroupReleaseCloudPolicyTest`）；两个 lint 与 `assembleGroupPreview` 通过 |
| `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | PASS | BUILD SUCCESSFUL，27s，64 tasks |

修复后针对性复跑（同一命令，三组新增测试全部通过）：

- `GroupHybridSessionOrchestratorTest` 新增 2 项通过。
- `GroupHybridMemberAdmissionTest` 3 项通过（含真实回环可控时钟存活）。
- `GroupSocketTransportTest` 6 项通过（含真实回环 10.6 秒存活）。

## 未验证项与遗留风险

- `connectedGroupPreviewAndroidTest` 未执行：本机 `adb devices -l` 输出为空（无真机/模拟器），需在具备设备的环境补跑并记录型号与 API 级别。
- 真机双机 Wi-Fi Direct/蓝牙/道路环境未验证；本次仅以真实本机回环 Socket 与可控/真实时钟覆盖准入与 10 秒超时行为。
- 双模宿主与纯本地 `GroupSessionOrchestrator` 行为未改，由既有 R10 连续性与全量单测回归覆盖；未做额外的跨端真机联调。
