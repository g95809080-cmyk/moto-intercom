# 双模连接稳定性与断链感知验收汇总（R11-01~R11-05）

## 结论

R11 批次在集成基线 `2cbbbfa453bfdac18bd8397ca061539b752ebc8c` 上通过离线验收：双模已准入控制通道在近阈值短抖动下不误关，抖动升级为长静默后按约 `4s` 读空闲关闭一次且不复活；准入、默认策略、R10 切云时序与 R11-04 媒体失败兜底均无回归。

本验收只基于真实本机回环 TCP 与虚拟时钟，不代表真机、蓝牙、Doze、真实无线或双机 RTC 首帧结果。R11-05 不修改任何生产行为、阈值或契约。

## 提交与改动汇总

| 任务 | 提交/集成点 | 分支 | 改动摘要 | 主要证据 |
| --- | --- | --- | --- | --- |
| R11-01 | `65873fa7a5047edadde07436c9beb3a9d8053dbf` | `codex/r11-admission` | 双模成员收到宿主授权 `Welcome`/`Roster` 后发出 `AdmitLocalChannel`/`AdmitPreconnectChannel`；伪造/未授权 roster 不准入，`10s` 准入超时与 `markAdmitted()` 语义不变 | 虚拟时钟编排器测试 + 真实回环 `GroupHybridMemberAdmissionTest` 3/3：授权后通道跨过 `14s` 存活；未准入通道在持续读活动下仍于 `10s` 关闭；`GroupSocketTransportTest` 追加真实回环 `10.6s` 存活用例 |
| R11-02 | `9c335dcbd606c9ac0aca6f7ca4ba76dcdffe80ca` | `codex/r11-socket-fault` | 新增离线真实回环 `SocketFaultHarness`/`LoopbackFaultProxy` 与 `GroupSocketFaultInjectionTest`，仅观测 `65873fa` 基线，不改生产 | 默认策略真实回环 5/5：单向静默 `7_951ms`、双向静默双侧 `7_898ms`、写阻塞 `5_055ms`、暂停方向 `0` 字节；`2.6s` 窗口每方向 `1` 心跳帧/`29` 字节 |
| R11-03 | `4393be340dad44f239eec16455af1faa728ada2d` | `codex/r11-detection` | 新增默认 `Standard` 与双模 `HybridAdmitted` 策略；仅 `GroupHybridRuntime` 的本地/预连接控制网络在 `markAdmitted()` 后使用 `1s` 心跳、`4s` 读空闲、`3s` 写阻塞；未准入仍为 `2s/8s/5s` + `10s` 准入截止 | 真实回环对照：双模单向静默 `3_953ms`、写阻塞 `3_050ms`、双向静默 `3_875ms`；`2.6s` 窗口每方向 `2` 帧/`58` 字节；`2.2/2.4/2.0s` 抖动恢复；`GroupSocketTransportTest` 新增 7 项可控时钟/调度用例；`GroupSocketFaultHybridPolicyTest` 5/5 |
| R11-04 | `2cbbbfa453bfdac18bd8397ca061539b752ebc8c` | `codex/r11-media-recovery` | 控制通道健康但本地媒体在 `10s` 内第 `3` 次失败耗尽预算时，通过既有 `SwitchTransport(CLOUD, LOCAL_LINK_LOST)` 安全升级一次；前 `2` 次仍原地恢复，离线不切、公网恢复重判、健康恢复清理预算、过期 lease 忽略 | `GroupHybridMediaRecoveryTest` 12/12 虚拟时钟：host/client 第 3 次升级、在途去重、离线、恢复重臂、stale/旧 epoch/旧 channel、`RestartLink`；`GroupHybridSessionOrchestratorTest` 32/32、`GroupHybridFallbackContinuityTest` 13/13、`GroupHybridFallbackMediaBarrierTest` 2/2 |
| R11-05 | 本文件所在的 `codex/r11-acceptance` 原子提交（SHA 见 `[HANDOFF]`） | `codex/r11-acceptance` | 仅追加 3 个真实回环近阈值弱网测试与本文档；不改既有 5 个测试/断言、不改夹具或生产代码 | 新增 `GroupSocketFaultHybridPolicyTest` 用例：近阈值抖动 `3.1/3.2/3.0s` 恢复；`2.4s` 中等负荷写停顿恢复并送达 8 帧；抖动后长静默双侧约 `3.88–3.96s` 关闭一次、`0` 字节转发、不复活 |

契约变更：无。协议、TCP `8890`、4 字节大端 framing、PAKE/`SecureGroupChannel`、`GroupControl`/`GroupMessage`、云快照字段、`FALLBACK_TRANSPORT_REASONS`、默认策略 `2s/8s/5s`、双模已准入 `1s/4s/3s` 与 `10s` 准入截止均未改。

## R11-05 近阈值弱网实测

全部用例基于现有真实回环 `SocketFaultHarness(policy = GroupSocketDetectionPolicy.HybridAdmitted)`，认证、`Join`/`Roster`、准入、心跳、读循环、看门狗和 TCP 反压均为生产代码；每个用例在 `finally` 调用 `harness.close()`，有界超时，不输出敏感载荷。

定向重跑（`--rerun-tasks`）与全量门禁中 `GroupSocketFaultHybridPolicyTest` 均为 **8/8 通过**（5 个既有 + 3 个新增）。原始标准输出观测值：

| 新增用例 | 注入 | 实测结果 |
| --- | --- | --- |
| `admittedHybridNearThresholdJitterAtThreeSecondsRecoversWithoutClosing` | 每次停顿前先双向交换 `Notice` 保证读活动新鲜，再依次暂停 `3.1s` 宿主→客户端、`3.2s` 客户端→宿主、`3.0s` 双向，每次恢复后双向收发 `Notice` | 三轮均未关闭、恢复后双向控制消息可收发、`failures=0`；未触发 `4s` 读空闲误切 |
| `admittedHybridShortWritePauseWithModerateLoadRecoversAndDeliversFrames` | 暂停客户端→宿主 `2.4s`（低于 `3s` 写阻塞），期间灌入 `8` 条合法大号 `GroupControl.Signal`（每条约 49KB 载荷，真实回环 TCP 反压），随后恢复 | `2.4s` 时双侧未关闭、暂停方向转发 `0` 字节；恢复后 `8` 帧全部被宿主解码为 `GroupControl.Signal`，双向 `Notice` 正常，双侧保持打开 |
| `admittedHybridJitterThenLongSilenceClosesBothOnceWithoutRevival` | 先 `2.5s` 双向、`2.8s` 宿主→客户端短抖动并恢复，再双向长静默 | 短抖动恢复；长静默 `2.6s` 时双侧仍开、转发 `0` 字节；随后双侧按约 `4s` 读空闲关闭（定向跑 `3_958ms/3_958ms`，全量跑 `3_878ms/3_878ms`，断言窗口 `3.5–5.0s`）；关闭后 `600ms` 仍关闭、关闭时间戳不变、无新字节转发，不能复活 |

同类既有双模策略用例（R11-03，未改动）在同两次运行中也通过：心跳 `2` 帧/`58` 字节/方向、已准入跨过 `10.6s`、单向静默约 `3.95–4.06s`、写阻塞约 `3.03–3.06s`、双向静默约 `3.88–3.90s`，暂停方向转发均为 `0` 字节。

### 弱网边界结论

- **近阈值短抖动**：在停顿前存在新鲜读活动（本次为双向 `Notice`）的条件下，`3.0–3.2s` 单向/双向停顿均可恢复且不关闭。读空闲按“距最近一次成功读取”计时，若停顿恰好落在两次 `1s` 心跳之间，实际静默观测值会再叠加最多约 `1s` 相位；因此不能把“任意相位下 `3.3s` 停顿都安全”外推为无线保证。
- **写停顿/中等负荷**：`2.4s` 写暂停叠加 8 条合法大帧的真实 TCP 反压可恢复，消息最终可达；该场景只验证回环确定顺序字节流，不等价于真实无线的丢包、乱序、重传或半开连接。
- **长静默**：`1s` 心跳不会掩盖双向断链；暂停方向转发为 `0` 字节，双侧均按读空闲关闭一次，未出现单侧写阻塞提前误判或关闭后复活。
- **判定余量**：关闭断言窗口为读空闲 `3.5–5.0s`、写阻塞 `2.5–4.0s`，实测 `3.88–4.06s`；调度误差主要来自 `100ms` 看门狗与 Windows 线程唤醒粒度。

## 组合层级预算（非端到端保证）

以下是各层在离线测试中的理论/实测边界，层与层之间存在并行、错相与未测环节，**不能把 `4s`、`5s`、`7s` 相加当作端到端恢复时间保证**。

| 层级 | 已测边界 | 未测/不可外推项 |
| --- | --- | --- |
| 1. 控制通道断链检测 | 双模已准入读空闲 `4s`（真实回环实测约 `3.88–4.06s`）、写阻塞 `3s`（约 `3.03–3.06s`）；`100ms` 看门狗；`1s` 心跳 | 真实 Wi-Fi Direct/局域网丢包、乱序、半开连接、射频复位、后台调度/Doze 对定时器的影响；物理断链到首个确认事件的真实时延 |
| 2. 双模状态机切云请求 | 成员从确认断链 `T0` 起 `5s` 截止 + `≤1s` Tick 错相（虚拟时钟实测 `T0+5.000..5.999s`）；宿主对单成员 `7s` 截止 + `≤1s` Tick（实测 `T0+7.000..7.999s`）；同一 epoch 去重 | 真实主线程阻塞/回调延迟；云端控制面请求与响应往返；真实调度下的 Tick 抖动 |
| 3. `CLOUD` 快照与媒体排空 | 编排器与 Robolectric 假运行时已验证顺序：`SwitchTransport` → 权威 `CLOUD` 快照 → `StopLocalTransportAndMedia` → `LocalTransportDisposed` → `JoinRtc`；释放失败保持 `BARRIER_FAILED`，不提前启动 RTC | 真实控制面签发快照耗时；真实本地音频平台/网络释放耗时与失败率；公网切换期间的丢包与重试 |
| 4. RTC 建连与首帧 | 仅测到 `JoinRtc` 调用边界与运行时 `rtc.join()` 假实现 | Volc RTC 注册、ICE/DTLS、远端路由、抖动缓冲、首帧解码、扬声器/蓝牙 HFP/SCO/A2DP 路由、可听首帧时延；双机实测完全未做 |

媒体失败兜底（R11-04）与断链检测（R11-03）是两条独立触发路径：控制通道正常时由媒体第 `3` 次失败触发一次切云；控制通道断开时由 `4s` 检测 + `5s/7s` 状态机触发。两者共用既有 `CLOUD` 快照与排空屏障，但都没有真机端到端首帧实测。

## 本单实跑验证

| 命令 | 结果 | 关键统计 |
| --- | --- | --- |
| `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest --tests "com.kuma.motointercom.group.hybrid.GroupSocketFaultHybridPolicyTest" --rerun-tasks` | PASS | 8/8 通过（5 既有 + 3 新增），XML `time="54.173"` |
| `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` | PASS（`5m42s`） | 106 tasks：71 executed、35 up-to-date；`testGroupPreviewUnitTest` 53 suites / 387 tests / 0 failures / 0 errors / 0 skipped；`testGroupPreviewReleaseUnitTest` 1 suite / 1 test（既有构建过滤仅含 `GroupReleaseCloudPolicyTest`）；两项 lint 与 `assembleGroupPreview` 通过 |
| `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest` | PASS（`28s`） | 64 tasks：39 executed、25 up-to-date；产出 groupPreview AndroidTest APK |
| `adb devices -l` | 无设备 | 仅输出 `List of devices attached`，`connectedGroupPreviewAndroidTest` 未执行 |

全量门禁关键套件 XML：`GroupSocketFaultHybridPolicyTest` 8/8、`GroupSocketFaultInjectionTest` 5/5、`GroupSocketTransportTest` 13/13、`GroupHybridMediaRecoveryTest` 12/12、`GroupHybridSessionOrchestratorTest` 32/32、`GroupHybridFallbackContinuityTest` 13/13、`GroupHybridFallbackMediaBarrierTest` 2/2、`GroupHybridMemberAdmissionTest` 3/3、`GroupHybridRuntimeMutualExclusionTest` 5/5、`GroupNetworkReleaseTest` 2/2，均 0 失败/0 错误/0 跳过。

## 未验项与遗留风险

- 本机无真机/模拟器，`connectedGroupPreviewAndroidTest` 未执行，无设备型号与 API 级别可记录。
- 未验证真机 Wi-Fi Direct/局域网弱网（丢包、乱序、重传、半开连接、射频复位）、蓝牙路由、Doze/锁屏/省电限制对 `1s` 心跳与 `4s/3s` 检测的实际影响。
- 未验证双机真机切云/回切体验、云端控制面往返、真实 RTC ICE/DTLS 与双机可听首帧时延；本报告毫秒值均为回环 Socket 或虚拟时钟观测。
- 未验证真实双路音频互斥听感；该语义仅由既有 `CLOUD` 快照 + 排空屏障单测/Robolectric 顺序断言覆盖。
- `testGroupPreviewReleaseUnitTest` 受既有构建过滤限制仅运行 `GroupReleaseCloudPolicyTest`；未执行 `assembleGroupPreviewRelease`（正式签名不在本单范围）。
- 若真实 WebRTC 持续失效但既不回调 `MediaFailed` 也不产生任何健康/新 epoch/新通道事件，编排器无法凭空观测；该边界仍依赖既有事件契约。

## 回滚路径

R11-05 仅测试与文档，回滚只需 revert 本原子提交或不合入，不影响生产行为。R11 批次整体或分项回滚均无协议/数据迁移：

1. **优先回滚双模快速检测（R11-03）**：在 `GroupHybridRuntime.kt` 两处本地/预连接 `GroupNetworkRuntime(...)` 调用中移除 `socketPolicy = GroupSocketDetectionPolicy.HybridAdmitted`（或改为 `Standard`），所有通道立即回到 `2s` 心跳、`8s` 读空闲、`5s` 写阻塞；`GroupSocketDetectionPolicy` 与 `10s` 准入截止保留。
2. **回滚媒体失败兜底（R11-04）**：revert `2cbbbfa`，恢复原媒体预算行为；需同时恢复被更新的 `GroupHybridSessionOrchestratorTest` 旧断言并移除 `GroupHybridMediaRecoveryTest` 与对应文档。
3. **回滚准入修复（R11-01）**：revert `65873fa` 会重新暴露双模成员通道约 `10s` 被误关问题，仅在确认可接受该回归时使用。
4. **测试与文档（R11-02/R11-05）**：`SocketFaultHarness`、故障注入/双模策略测试与验收文档均为测试资产，可直接保留或随提交移除，不改变运行时。
5. 若整体回退到 R10 收口点，应 revert R11-04 → R11-03 → R11-02 → R11-01 及本单提交；R10 的成员 `5s`/宿主 `7s` 状态机与媒体互斥屏障不受 R11 改动影响。
