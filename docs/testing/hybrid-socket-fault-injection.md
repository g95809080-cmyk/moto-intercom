# 群组双模 Socket 故障注入基线（R11-02）

这是一套完全离线、可重复的真实回环 Socket 故障注入夹具，用来给双模群组控制通道的断链感知留一份可对比的“改造前基线”。本单不改生产代码，也不改任何超时常量；下面所有数字都是当前基线在 65873fa 上的观测值，不代表已优化结果。

## 先跑起来

只跑这组新测试（真实等待约 42 秒）：

```powershell
.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest `
  --tests "com.kuma.motointercom.group.hybrid.GroupSocketFaultInjectionTest" `
  --rerun-tasks
```

群组预览端全量门禁：

```powershell
.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview
.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest
```

原始观测值会打印在测试标准输出里，也会进 `app/build/test-results/testGroupPreviewUnitTest/TEST-com.kuma.motointercom.group.hybrid.GroupSocketFaultInjectionTest.xml`。

## 基线锚点

- 基线提交：`65873fa7a5047edadde07436c9beb3a9d8053dbf`（含 R10、R11-01）。
- 测试代码（仅测试侧新增）：
  - `app/src/testGroupPreview/java/com/kuma/motointercom/group/SocketFaultHarness.kt`
  - `app/src/testGroupPreview/java/com/kuma/motointercom/group/hybrid/GroupSocketFaultInjectionTest.kt`
- 本次锁定的当前基线，仅观测、不调整：

| 机制 | 当前基线 | 实现位置 |
| --- | --- | --- |
| 心跳 | 每 2s 写一个加密的心跳帧（明文 1 字节 `0`） | `GroupSocketChannel.startTimers` |
| 读空闲 | 读循环 `socket.soTimeout = 8_000`；看门狗每 100ms 检查 `now - lastRead >= 8_000` | `GroupSocketChannel.readLoop` / `startTimers` |
| 写阻塞 | 看门狗每 100ms 检查 `writeStarted != 0 && now - writeStarted >= 5_000` | `GroupSocketChannel.write` / `startTimers` |
| 准入超时 | 未准入通道在创建后 10s 关闭；`markAdmitted()` 豁免 | `GroupSocketChannel.startTimers` / `markAdmitted` |
| 终态落盘踢出 | `sendFinal` 后 1s 兜底关闭 | `GroupSocketChannel.sendFinal`（本基线未单独注入，保持不变） |

## 夹具长什么样

整套夹具只用本机回环地址和真实 TCP Socket，分三层：

1. `GroupSocketHost` 监听回环临时端口。
2. `LoopbackFaultProxy` 监听另一个回环临时端口，客户端连它，它再连宿主。代理对两个方向各起一个转发线程，只转发原始字节，不解析、不解密、不改帧。
3. `GroupSocketClient` 连代理。J-PAKE 认证、`Join`/`Roster` 准入、`markAdmitted()`、2s 心跳、8s 读空闲、5s 写阻塞与 10s 准入看门狗全部走生产代码。

准入走的是 R11-01 修复后的正常语义：

- 客户端认证成功后发 `GroupControl.Join`；
- 宿主收到 `Join` 后 `markAdmitted()`，回 `GroupControl.Roster`（成员状态为 `ADMITTED`）；
- 客户端收到合法 `Roster` 后才 `markAdmitted()`。

`SocketFaultHarness` 记录双侧通道引用、关闭时间戳、解码后的 `GroupControl` 收件箱、代理双向字节计数和失败次数；测试里不打印载荷、邀请码、token 或设备标识。

### 故障怎么注入

| 场景 | 注入手法 | 真实性边界 |
| --- | --- | --- |
| 单向静默 | 代理暂停一个方向的转发线程：在读取源 Socket 前先等在门闩上，暂停期间不消费、不转发任何字节，TCP 连接保持打开 | 等价于“TCP 还在、对端不再送心跳/控制帧”的网络黑洞；反向仍通 |
| 双向静默 | 同时暂停两个方向 | 模拟两端互不可达；双方本地心跳仍会写入内核缓冲，但谁都收不到 |
| 写阻塞 | 暂停客户端→宿主方向，并把客户端 `SO_SNDBUF` 和代理监听侧 `SO_RCVBUF` 调到约 8KB，再让客户端发送 60 条合法的大号 `GroupControl.Signal`（每条 SDP 约 49KB，合计约 2.9MB），真实内核发送缓冲被填满，生产写线程阻塞在 `DataOutputStream.write/flush` | 不是伪造输出流，是真实回环 TCP 反压；若系统忽略小缓冲，2.9MB 仍足以填满默认窗口，且 60 条低于写队列容量 64，避免因队列拒绝而提前关闭 |
| 短时抖动 | 暂停 3s 后恢复，不关闭连接 | 低于 8s 读空闲和 5s 写阻塞；3s 内至少跨过 1 次心跳节拍 |
| 连续停顿 | 依次做单向东→西 3s、单向西→东 3s、双向 3s，每次恢复后双向各发一条控制消息 | 验证每次恢复后字节流顺序完整、通道未关闭 |

暂停操作会等到转发线程确实停在门闩上（上限 2s）才返回，避免“暂停后还漏一帧”。恢复后排空内核积压的字节，再做控制消息往返。

## 场景与原始观测

两轮真实执行的 `testGroupPreviewUnitTest` 结果一致（下表的毫秒数取首轮，括号内为第二轮；两轮均 5/5 通过）：

| # | 用例 | 注入与起点 | 观测结果 |
| --- | --- | --- | --- |
| 1 | `admittedLoopbackChannelsStayAlivePastAdmissionDeadlineWithHeartbeatsAndBidirectionalControl` | 已准入后静置 2.6s，再等到准入后 10.6s，期间双向收发 `Notice` | 10.6s 后双侧仍存活（10_606ms / 10_605ms）；2.6s 窗口内每个方向各收到 1 个心跳转发帧，共 29 字节/方向；双向控制消息正常解码 |
| 2 | `oneWaySilenceClosesReceivingChannelAroundEightSecondsWhileReverseTrafficStillSucceeds` | 宿主→客户端暂停，暂停时刻为 0ms；期间客户端仍发 `Notice` 给宿主 | 客户端在 **7_951ms**（7_939ms）关闭；宿主持久在线并收到客户端 2 次新 `Notice`；暂停期间宿主→客户端转发字节为 **0**；客户端关闭后代理收尾，宿主随后关闭 |
| 3 | `blockedOutputClosesChannelNearFiveSecondsWithRealLoopbackBackpressure` | 客户端→宿主暂停并灌入 60 条大控制帧，灌入时刻为 0ms | 1.5s 时仍打开；客户端在 **5_055ms**（5_055ms）关闭；暂停期间客户端→宿主转发字节为 **0** |
| 4 | `repeatedShortOneWayAndBidirectionalJitterRecoversWithoutClosing` | 三次 3s 停顿（单向 ×2 + 双向 ×1），每次恢复后双向 `Notice` | 全程双侧未关闭；每次恢复后双向控制消息都能收到；失败计数 0 |
| 5 | `longBidirectionalSilenceClosesBothChannelsDespiteTwoSecondHeartbeats` | 双向暂停，暂停时刻为 0ms | 6s 时双侧仍打开（排除 5s 写阻塞误触发）；宿主在 **7_898ms**（7_890ms）、客户端在 **7_898ms**（7_890ms）关闭；暂停期间双向转发字节均为 **0** |

首轮 `--rerun-tasks` 的各用例耗时分别为 10.629s、8.031s、5.136s、9.342s、8.285s，全类总计 41.426s；全量门禁中该类的用例耗时为 10.625s、8.019s、5.126s、9.33s、8.039s，全类总计 41.139s，与注入设计一致。

### 阈值与误差说明

- 读空闲目标为 8s，两轮实测落在 **7.89–7.95s**，比 8s 略早约 50–110ms。原因有三层：`socket.soTimeout = 8_000` 是在上一次成功读之后重新计时的，而暂停操作最多要等一个代理轮询周期（转发线程 `soTimeout = 50ms`）才真正停住，起点可能比“最后一次成功读”晚几十毫秒；看门狗本身是 100ms 固定周期，最坏多等一个 tick；Windows 下 Socket 超时与线程唤醒还有约 100ms 级别的定时器粒度与调度抖动。
- 写阻塞目标为 5s，两轮实测均为 **5.055s**。起点取“开始灌入大帧”的时刻，真正阻塞发生在首帧或前几帧写入内核缓冲时（毫秒级），因此观测值 ≈ 5s 看门狗 + 约 100ms tick/调度误差。
- 心跳周期是 2s；2.6s 静置窗口内每个方向恰好转发 1 帧、每帧 29 字节（4 字节长度 + 8 字节 AEAD 序号 + 1 字节明文 + 16 字节 GCM tag），说明心跳确实在真实 Socket 上双向流动。
- 判定边界刻意留了余量（读空闲断言 7–10s，写阻塞 3.5–7.5s），避免 CI 负载造成假失败；文档记录的是原始观测值，不是把断言收窄成“性能结论”。

### 关键负向验证

- **2s 心跳不会掩盖断链**：场景 5 双向停顿时，双方心跳调度器仍按 2s 写入本地内核缓冲，但 6s 时双方都没触发 5s 写阻塞；同时没有字节被转发（计数为 0），最终双方都在约 7.9s 因读空闲关闭。心跳只证明“本地还能写”，证明不了“对端还活着”。
- **本地可写不会被误判成对端健康**：场景 2 宿主→客户端静默期间，客户端仍成功把两条 `Notice` 送到宿主，说明它的出向链路真实可用；但它的入向没有新字节，于是仍在约 8s 因读空闲关闭。
- **R11-01 正常路径**：场景 1 通过真实认证、`Join`/`Roster` 与 `markAdmitted()`，通道跨过 10s 准入截止后仍在线并能双向收发控制消息。

## 隔离、清理与耗时

- 只用 `127.0.0.1` 回环 Socket 与临时端口；不访问公网、生产控制面、真实密钥、真实用户数据。
- 测试数据全部是固定合成的 UUID 和测试用 6 位码；测试输出与报告只写毫秒数、字节数与状态，不写邀请码、token、设备标识或明文载荷。
- 每个用例都在 `finally` 中调用 `harness.close()`：关闭客户端/宿主（内部关闭 Socket、写线程、调度器），关闭代理并中断、`join(500ms)` 其线程；关闭后等待双侧关闭锁存器，避免遗留后台任务。
- 所有等待都有上限（认证/准入 20s，收发 5s，关闭 2s，代理暂停 2s），单个用例 5–11s，整类约 41–42s；这是真实基线等待，未用假时钟缩短。

## 测试统计

- 针对性执行（`--rerun-tasks`）：本类 5 tests / 0 failures / 0 errors / 0 skipped，XML `time="41.426"`。
- 全量门禁 `:app:testGroupPreviewUnitTest` 真实执行（非 UP-TO-DATE）：全任务 51 suites / 360 tests / 0 failures / 0 errors / 0 skipped；本类 5/5 通过，XML `time="41.139"`。
- `:app:testGroupPreviewReleaseUnitTest` 通过，但 `app/build.gradle.kts` 的既有测试过滤只 `include("**/GroupReleaseCloudPolicyTest.class")`，因此该任务只跑 1 个用例（1 suite / 1 test），不会选中本类；本类只在 `testGroupPreviewUnitTest` 的 include 范围内运行。本单禁止改构建文件，故保持现状并如实记录。
- `:app:lintGroupPreview`、`:app:lintGroupPreviewRelease`、`:app:assembleGroupPreview`、`:app:assembleGroupPreviewAndroidTest` 均 PASS；完整命令与耗时见交卷报告。

## 无真机导致的未验项

以下内容未本机验证，只能等真机/模拟器补跑：

- 真机 Wi-Fi Direct / 局域网下的无线丢包、抖动、乱序、半开连接与射频复位；本夹具只覆盖回环 TCP 的确定顺序字节流。
- Android 后台限制、Doze、屏幕熄灭、Wi-Fi 休眠对 2s 心跳与 8s/5s 看门狗的实际调度影响。
- `connectedGroupPreviewAndroidTest` 与真实双机双模切换、切云、回切时序（R10 行为未在本单改动，也未新增真机验证）。
- 本机 `adb devices -l` 设备列表为空，没有可用真机或模拟器，因此未执行 `connectedGroupPreviewAndroidTest`，也没有设备型号/API 可记录；不用单测冒充仪器测试。
- `sendFinal` 的 1s 兜底踢出本基线未注入；它保持不变，如需对照应在 R11-03 单列场景。

## 给 R11-03 的对照接口与步骤

`SocketFaultHarness` 可直接复用，不需要改生产代码：

- `start()` / `awaitAdmitted()`：建立真实认证且已准入的回环双端。
- `pauseHostToClient()`、`pauseClientToHost()`、`pauseBoth()` 及对应 `resume*()`：按方向注入静默，暂停在字节消费前生效。
- `bytesHostToClient()`、`bytesClientToHost()`、`resetProxyCounters()`：核对暂停期间是否有字节泄漏/转发。
- `hostClosedAtNanos`、`clientClosedAtNanos`、`awaitHostClosed()`、`awaitClientClosed()`：计算关闭延迟。
- `sendHostNotice()`、`sendClientNotice()`、`awaitHostInbox()`、`awaitClientInbox()`：恢复后做双向控制消息对照。
- `floodClientWithLargeSignals(count, payloadChars)`：制造真实回环写阻塞；按需调整 `SocketFaultHarness(sendBufferSize = ...)`。

R11-03 建议步骤：

1. 在修改生产逻辑前，用同一提交的夹具记录一次基线（本文件的 5 个场景与原始毫秒数）。
2. 在 R11-03 的 Allowlist 内实现分级断链检测；保留 2s 心跳、8s 读空闲、5s 写阻塞等常量或按新设计显式调整，并记录变更。
3. 用同一夹具重跑五个场景，采集：单向静默关闭毫秒数、双向静默双侧关闭毫秒数、写阻塞关闭毫秒数、短抖动是否存活、已准入通道是否跨过 10s、暂停期间转发字节数、恢复后控制消息是否往返。
4. 对照时区分“更早发现断链”和“误杀短抖动”：理想结果是单向/双向静默与写阻塞的可观测延迟下降，同时 3s 短抖动仍 0 关闭、已准入通道仍跨过 10s、暂停期间转发字节为 0。
5. 若 R11-03 新增阈值/分级状态，直接用测试里的关闭时间戳差值做前后对比；不要修改本基线文件里的观测常量来伪造对照，应保留本文件作为 65873fa 基线记录，另写新阈值测试或更新文档说明差异。
