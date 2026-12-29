# Android 双模切云连续性与时序验证（R10-02）

## 结论

- **专项验证结论：PASS。** R10-01 基线为 `596468a6937fe17bb33fb75dc517350049b94cc2`，验证候选为 `55887d1335b3196ff907f6b89587c839666bb119`。新增的 15 个离线专项用例全部通过，未发现需要修改生产实现的偏差。
- **验证范围：** 已建立 `LOCAL` 会话后，从第一个确认的断链事件 `T0` 到状态机发出切云请求、收到 `CLOUD` 快照后进入排空、旧媒体完全释放后才发出 `JoinRtc` 的顺序与互斥屏障。
- **不在本结论内：** 物理断链到 `T0` 的检测耗时、公网/控制面实际往返、Volc RTC SDK 建连、远端首帧解码和真机可听音频恢复。虚拟时钟结果不能当作双机首帧恢复实测。
- **生产与契约：** 未修改生产实现、既有测试、协议、权限、席位、计费、epoch/CAS、错误码、手动切换或首次入房策略。

## 分层时序模型

### 1. 底层断链检测（实际断链 → `T0`）

`GroupSocketTransport.kt` 的 `GroupSocketChannel` 在 `startTimers()` 中并行运行以下机制，不能把常量直接相加成固定检测时间：

- `GroupSocketTransport.kt:54-58`：watchdog 每 `100 ms` 检查一次；已认证且读空闲达到 `8 s`，或一次写操作阻塞达到 `5 s` 时关闭控制通道。
- `GroupSocketTransport.kt:59-63`：每 `2 s` 排队发送一次单字节心跳；心跳成功写入与收到对端心跳都会影响后续读写状态。
- `GroupSocketTransport.kt:113`：读循环的 `socket.soTimeout = 8_000`，超时同样导致通道关闭。

因此，`T0` 是首个实际送达编排器的确认断链事件时间（成员侧的 `LocalChannelClosed`/`LocalNetworkLost`，宿主侧的 `LocalChannelClosed`）。它已包含 socket/网络栈和调度延迟，不等于拔线或关闭 Wi-Fi Direct 的物理时刻。`2 s` 心跳、`8 s` 读空闲和 `5 s` 写阻塞是并行条件；写阻塞只在有写操作进行时计时，读空闲按最近一次成功读取计时。

### 2. 状态机切云请求（`T0` → `SwitchTransport`）

- `GroupHybridRuntime.kt:117-123`：运行中每 `1 s` 发送一次 `GroupSessionEvent.Tick`。
- `GroupHybridSessionOrchestrator` 还支持在有效处理事件末尾评估截止时间。持续断链、公网在线且调度正常时：
  - 成员从首个确认断链事件 `T0` 起算 `5 s` 截止，在截止时刻或之后的首个 Tick/有效事件发出 `SwitchTransport(CLOUD)`；1 s Tick 错相的最坏界限为不晚于 `T0+6 s`。
  - 宿主对每个已入席且有本地控制通道丢失的成员 `T0` 单独起算 `7 s` 截止，在首个到期的 Tick/有效事件发出整组切云请求；最坏界限为不晚于该成员 `T0+8 s`。两端分别计时，不相加。
- 同一 transport epoch 仅允许一个在途自动请求。收到权威 `CLOUD` 快照后不再请求；失败回调允许后续合规重试，且不会在同一次分派内立刻重复生成请求。
- 切云请求本身只发出 `GroupHybridEffect.SwitchTransport`，不会提前停止仍在工作的本地链路或本地媒体。

### 3. 云媒体启动屏障（确认切云 → `JoinRtc` → 可播放首帧）

收到权威 `CLOUD` 快照后，顺序必须为：

1. `applyAuthoritativeSnapshot` 将当前传输代际切到 `CLOUD`，编排器进入 `DRAINING_LOCAL` 并发出 `StopLocalTransportAndMedia(oldEpoch)`。
2. `GroupHybridRuntime.stopLocalTransportAndMedia` 关闭本地音频平台并停止本地网络；只有本地音频 lifetime 已确认释放、本地网络停止完成且未发生释放失败时，才上报 `LocalTransportDisposed(oldEpoch)`。
3. 编排器收到匹配的 `LocalTransportDisposed` 后清除 `DRAINING_LOCAL`，随后在 `CLOUD` 状态生成一次 `JoinRtc(attemptId)`。
4. `GroupHybridRuntime.joinRtc` 在确认本地音频/网络均已清空后创建并调用真实 RTC 媒体。

本报告测试到第 3 步的 `JoinRtc` 调用及运行时假媒体的 `join()` 边界。真实 RTC 的注册、ICE/DTLS、远端路由、抖动缓冲、首帧解码与扬声器/蓝牙输出不在离线虚拟时钟范围内，也不是第 2 步或第 3 步的耗时。

## 场景与观测结果

以下时间均为测试单调虚拟时钟相对 `T0` 的偏移，不是真机墙钟或音频时延。8 个 Tick 相位为 `0/1/137/333/500/777/998/999 ms`，覆盖 Tick 刚过、刚前和中间相位。

| 场景 | 触发事件 | 虚拟时钟首次请求/状态结果 | 媒体启动顺序与断言 |
| --- | --- | --- | --- |
| 成员持续断链，Tick 错相 | 已建立成员的 `LocalChannelClosed` 或 `LocalNetworkLost` | 8 相位均在 `T0+5.000..5.999 s` 内请求；`phase=1` 观测到最晚 `+5.999 s`，上限断言 `<= T0+6 s` | 请求时仍为 `LOCAL_ACTIVE`，无 `StopLocalTransportAndMedia`；继续 Tick 和重复断链/关通道回调仍只有 1 个在途请求 |
| 宿主单成员持续失联，Tick 错相 | 宿主收到该成员 `LocalChannelClosed` | 8 相位均在 `T0+7.000..7.999 s` 内请求；`phase=1` 观测到最晚 `+7.999 s`，上限断言 `<= T0+8 s` | 请求时 `LOCAL_ACTIVE`，不提前排空；重复关闭同一通道与继续 Tick 不产生第二个请求 |
| 四人中一人丢失 | 宿主（4 人）收到其中一名成员控制通道关闭 | `+7.500 s`（相位 500）发出 1 次整组切云；四人名单中的成员侧同场景于 `+5.667 s`（相位 333）请求 | 仅关闭丢失成员对应的 `CloseLocalMedia`，另外两条健康成员链和本地媒体保持；确认前无 `StopLocalTransportAndMedia`、无 `CloseLocalChannel` |
| 成员先报 | 成员在 `T0` 先感知断链，宿主 `T0+0.2 s` 后才感知 | 成员于 `T0+5.863 s` 请求；宿主在 `T0+6.5 s` 先收到 `CLOUD` 快照，全程 0 次请求 | 快照前双方 `LOCAL_ACTIVE`；快照后双方各 1 次 `StopLocalTransportAndMedia`，无 `JoinRtc` |
| 宿主先报 | 宿主在 `T0` 先感知，成员 `T0+3 s` 后才感知 | 宿主于 `T0+7.5 s` 请求；成员在 `T0+7.51 s` 收到 `CLOUD` 快照，早于其 `T0+8 s` 截止，全程 0 次请求 | 快照前双方 `LOCAL_ACTIVE`；快照后双方各 1 次本地排空，无重复请求、无 `JoinRtc` |
| 短断恢复后再次丢失 | 成员在 `T0+3.5 s` 恢复新通道；宿主在 `T0+3.5 s` 重新入席 | 越过原截止后不切云；下一次丢失分别在成员 `+5.750 s`、宿主 `+7.700 s` 重新计时并请求 | 恢复后时间窗内无继续自救或切云；旧通道、旧 epoch 与不匹配 attempt 回调不触发中断；新丢失只产生 1 个请求 |
| 公网中断及恢复 | `PollFailed(NETWORK_ERROR)` 后持续 Tick，再注入 `Resumed` | 成员和宿主离线期间越过 `T0+5 s`/`T0+7 s` 均 0 次请求；成员本地持续重连超过 3 次；`T0+9.5 s` 公网恢复且仍断链时，在同一 `Resumed` 分派内立即请求 | 离线不排空健康本地媒体；若本地在恢复前已重连，则恢复后不请求；恢复后请求仍不提前拆健康链路 |
| 旧回调与新会话隔离 | 旧会话离房后新会话使用 epoch 10；注入旧 operation/epoch/通道/attempt、旧快照、旧 `SwitchTransport` 结果、旧 `ActionFailed` 和旧 RTC 回调 | 旧回调全部忽略；新会话断链后于 `T0+5.300 s` 请求且 `expectedTransportEpoch=10` | 旧 `ActionFailed` 不释放新会话在途保护；旧 `CLOUD` 快照不排空新会话；只有新 `CLOUD` 快照触发 `StopLocalTransportAndMedia(10)`、`DRAINING_LOCAL`，释放前无 `JoinRtc` |
| 失败后合规重试 | 首次自动请求后注入 `ActionFailed(NETWORK_ERROR)`，随后注入 `TRANSPORT_CONFLICT` | 失败所在分派不立刻重复；下一次 Tick 各重试 1 次；在途期间继续 Tick 不重复 | 本地始终 `LOCAL_ACTIVE`，无提前排空或 RTC 启动 |
| 延迟快照、延迟释放 | 请求后 5 s 内不送快照，随后 `request+6.5 s` 才送 `CLOUD` 快照，`request+9.5 s` 才送 `LocalTransportDisposed` | 请求后 5 s 仍只有原请求，无重复；快照后进入 `DRAINING_LOCAL`；释放后才生成 `JoinRtc` | 顺序：`SwitchTransport` → `StopLocalTransportAndMedia(1)` →（无回调期间保持排空）→ `LocalTransportDisposed(1)` → `JoinRtc` 1 次；重复 `LocalTransportDisposed` 和重复快照不产生第二次 `JoinRtc` |
| 释放失败保持阻断 | `DRAINING_LOCAL` 中注入 `LocalMediaDisposeFailed`，再注入迟到释放、云快照、RTC 回调和 Tick | 立即进入 `BARRIER_FAILED` 并终止为 `FAILED`；后续回调全部不能生成 `JoinRtc` | 从未创建云 RTC；本地媒体未被错误地视为释放成功，阻断状态不回退 |
| 运行时延迟确认、双释放屏障 | 假 API 阻塞 `switchTransport` 返回；返回 `CLOUD` 后延迟音频 lifetime 与本地网络完成 | 确认前 `LOCAL_ACTIVE`，无 `audio.close`/`network.stop`/RTC；确认后排空，只有两者都释放才调用 `rtc.join` | 记录顺序：`audio.close` → `network.stop` → `network.done` → `audio.disposed` → `rtc.join`；仅网络先完成时仍无 RTC；RTC 启动 1 次且本地/云并发计数最大为 1；重复释放不二次启动 |
| 运行时异步/同步释放失败 | 假本地音频分别以 `disposeFailed` 异步失败和 `close()` 同步抛错 | 两种模式均进入 `BARRIER_FAILED`、`FAILED`、`IDLE`，服务释放完成但运行时所有权保持锁定 | RTC `join` 计数始终为 0；迟到 `LocalTransportDisposed`、`Rtc(Joined)`、Tick 均不能越过屏障 |

## 自动化证据

- 专项定向测试：`GroupHybridFallbackContinuityTest` 13/13、`GroupHybridFallbackMediaBarrierTest` 2/2，共 15/15，失败/错误/跳过均为 0。
- 定向测试文件：`app/src/testGroupPreview/java/com/kuma/motointercom/group/hybrid/GroupHybridFallbackContinuityTest.kt`。
- 测试全程离线：编排器使用可控 `nowMs` 虚拟时钟和事件注入；运行时屏障测试使用 Robolectric API 35 假网络、假本地音频、假 RTC 与可控 API 阻塞，不连接公网、不读取真实密钥、不访问生产数据。
- `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`：PASS（3m41s）。Debug 单测 349/349，Release 单测 1/1；两项 Lint 均为 0 error（各有 98 条既有 warning）；`assembleGroupPreview` 产出 Debug APK。
- `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`：PASS（28s）。
- `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:connectedGroupPreviewAndroidTest`：在 `medium_phone(AVD)` / Android 16 / API 36（`sdk_gphone64_x86_64`）上已实际执行但未通过。XML 统计 58 项中 52 通过、2 失败、4 跳过。失败项为 `GroupPreviewR4DeviceSmokeTest.kt:54`（节点无 Scroll 语义父布局）与 `LauncherActivityContractTest.kt:27`（期望 `MainActivity`，实际为群组预览的 `GroupActivity`）；两者均为本单未修改的既有设备 UI/清单测试，与本单 Allowlist 无交集，未修改或绕过。当前 `androidTest`/`androidTestGroupPreview` 中没有 R10 混合直连失联后自动切云的专用场景；该套件不构成 R10-02 时序或双机首帧的实测证据。

## 遗留风险与未验项

- 虚拟时钟假定主线程调度正常；真实设备上的后台限制、Doze、线程阻塞和系统音频焦点切换可能推迟 Tick、回调或音频释放。
- `2 s` 心跳、`8 s` 读空闲和 `5 s` 写阻塞的组合没有纳入 `T0`；真机从物理断链到首个切云请求的总时间必须在检测时间上另加状态机耗时及控制面往返，不能直接把阈值相加或沿用本报告的 `+6 s/+8 s` 作为端到端保证。
- Robolectric 运行时测试验证的是调用顺序和互斥屏障，不包含真实 WebRTC/Volc RTC 的注册、ICE/DTLS、首帧解码、蓝牙 HFP/SCO/A2DP 切换或声学回声。
- 尚未在本任务中测得“旧链最后可播放帧 → 新链首个可播放帧”的双机真机时延；必须按下一节补测后才能给出该指标。

## 后续双机实测步骤

### 准备与测量夹具

1. 使用两台安装同一候选 APK 的 Android 真机（四人场景使用四台），记录型号、Android/API、Wi-Fi Direct 支持、音频路由和公网类型。为减轻后台调度偏差，测试期间保持亮屏、关闭省电限制，但不要把结果外推为常态锁屏行为。
2. 在接收端耳机/听筒输出串联有线分线器，将实际输出接入 PC 48 kHz 录音接口；发送端麦克风由 PC 注入可对齐的确定性标记音（例如 100 ms 周期内带序号特征的短促多频 chirp，中间保留短静音间隙）。若无法接入麦克风，可在发送端输出和接收端输出各占一个硬件录音通道，以同一录音接口时钟对齐。
3. 先做直连校准：记录设备处理和录音夹具的固定延迟与丢帧，保存原始 WAV；分析时使用已知 chirp 互相关或能量阈值定位每个可播放 burst，不能只凭主观听感或屏幕动画截图。
4. 可选同步采集 `adb logcat -v monotonic` 中应用公开状态或外部屏幕录像只用于标注断链操作时刻；严禁采集/提交邀请码、token、昵称、设备标识或原始解密诊断。

### 场景执行

1. **成员侧持续失联：** 两机已建立 HYBRID `LOCAL` 且双向可听。保持成员公网（蜂窝数据或另一可用上行）在线，仅切断 Wi-Fi Direct/本地链路；在多个 1 s Tick 相位重复至少 3 次。持续失联时应看到一次整组 `CLOUD` 过渡，不应出现重复控制请求或两路同时发声。
2. **宿主侧持续失联：** 保持公网在线，仅让宿主本地网络/成员控制通道失效；接收端从本地音频进入排空，再进入云 RTC。分别对每个测试成员重复，验证宿主按成员各自 `T0` 计时。
3. **四人中一人丢失：** 四机建立本地通话，仅断开其中一台成员的本地链路；其余成员持续接收，云端快照应只切一次，不得因提前拆链出现两路音频或重复 RTC 启动。
4. **短断恢复：** 成员断链后在 `T0+5 s` 前恢复，宿主对单成员断链在 `T0+7 s` 前恢复，分别重复多次；确认没有发起切云、没有重建 RTC，恢复后仍为本地可播放音频。
5. **公网中断与恢复：** 在路由器/测试防火墙阻断控制面与 RTC 上行而保留本地直连（或使用可控实验网络）超过各截止时间；确认没有自动切云，本地自救持续。随后在“本地仍断链”和“本地已恢复”两种状态下恢复公网，分别确认前者按当前状态切云、后者不切云。

### 指标记录与判定

- 在接收端录音上定义 `t_last_playable_old` 为断链前最后一个成功解码并可输出的旧链 burst 起点/终点，`t_first_playable_new` 为切换后云 RTC 新链第一个成功解码并可输出的 burst；报告 `gap = t_first_playable_new - t_last_playable_old`。
- 同时分别记录：物理故障注入时刻、确认断链 `T0`、首次 `SwitchTransport`、`CLOUD` 快照、`StopLocalTransportAndMedia`、`LocalTransportDisposed`、`JoinRtc`、RTC `Joined` 与首帧。这样可把底层检测、状态机等待、排空/释放、RTC 建连和首帧解码拆开，避免把其中任何一段误称为整链恢复时间。
- 每个场景至少记录 3 次原始结果，报告中位数、最大值及异常；同时注明音频路由、是否经过蓝牙缓冲、是否有系统省电/热限制。若因为无第二台真机、无可用公网或无法接入线路音频而未执行，应明确标记“未验”，不得用 Robolectric 或虚拟时钟数字替代双机首帧结果。
