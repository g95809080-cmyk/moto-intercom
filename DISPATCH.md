# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：R7 降噪优化：解决常开麦风噪与 WebRTC AGC 语后/连续流噪声回升（泵浦）问题
- 集成基线：`main` @ `cc26329`
- 收口条件：Allowlist 合规、Diff 审核通过、JVM 与群组预览全量通过、API 36 模拟器音频回归 15/15 + AGC 抗泵浦对照实测达标；Beta 既有 SQLite 隔离异常如实记录
- 批次状态：执行中

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R7-OPENMIC-AGC | codex/r7-openmic-agc / ../r7-openmic-agc | 见展开 | RiderAudioEngine.kt、Wind*/Agc*.kt（main/test）、VoxVoiceEvidence.kt、NativeNoiseGain/AgcWind androidTest、agc-wind-report.md | 其余全部（含 VoxGate/Breath、Gradle、版本、治理） | 保留 AEC/AGC 语音增益、VOX 状态机、RNNoise 顺序与纯 APM 基准契约 | 主线与群组预览全量 + 新增单测 + androidTest 编译（总控另跑 API36 模拟器） | 无 | 执行中 |

## 依赖与串行约束
- 依赖关系：无（单写共享热点 `RiderAudioEngine.kt`）
- 并行前提：各任务 Allowlist 互不相交；共享热点文件单写串行。
- 共享热点文件默认单写串行：`IntercomService`、`IntercomStateMachine`、`SessionOrchestrator`、`SignalingProtocol`、transport adapters、Gradle 文件、数据库 schema 等（完整清单见 `CONSTITUTION.md`）。

## 派单展开
[TASK] R7-OPENMIC-AGC | 分支: codex/r7-openmic-agc | 基线: cc26329
目标：解耦常开麦（`voxEnabled = false`）前级风噪/呼吸抑制，并在送入 WebRTC AGC 前增加无逐帧分配的残余风噪软压制，消除常开麦风噪直通与语后 AGC 噪声回升（泵浦），同时保护低沉男声与正常语音增益。
验收标准：
- 常开麦解耦：`RiderAudioEngine` 在 `!muted` 时无论 `voxEnabled` 为 `true` 或 `false` 均执行 `WindNoiseFilter -> BreathPopSuppressor -> VoxVoiceEvidence`；提供默认 `true` 的 internal 构造开关（如 `preFilterEnabled: Boolean = true`），仅在纯 APM 基准夹具 `NativeNoiseGainInstrumentationTest`（以及 `AgcWindInteractionInstrumentationTest` 的 `raw_*` 对照）中传 `false` 以保留纯 APM 输入 CRC 契约，不得削弱既有断言。
- AGC 抗噪声回升：在 `WindNoiseFilter -> BreathPopSuppressor -> VoxVoiceEvidence` 之后、WebRTC APM 之前，新增无逐帧对象分配、零整帧延迟的连续流残余风噪软压制器（如 `AgcWindFloorGuard.kt` / `WindResidualDucker.kt`）；在连续发送态（常开麦或 VOX `OPEN`/`HANGOVER`）当多特征证据判定当前帧为纯风噪/非人声时平滑衰减残余风噪（软衰减不硬切静音，避免抽吸咔哒），检测到语音特征时快速恢复（≤5 ms 无损放行）；静音/VOX 关门/线程或 revision 切换/关闭时隔离状态，仅处理 `position..limit` 有效窗口。
- 量化达标：
  - 纯 JVM 单测覆盖常开麦风噪压制、纯风噪残余额外软衰减（≥10 dB）、110 Hz 低男声/宽带/短促/混风语音无损保留（语音衰减 ≤1 dB 且不延迟 VOX 开麦）、静音/窗口边界/线程与 revision 隔离、`preFilterEnabled = false` 逐字节直通；既有 `WindNoiseFilterTest`、`VoxGateTest`、`VoxVoiceEvidenceTest`、`BreathPopSuppressorTest` 全部无回归。
  - `AgcWindInteractionInstrumentationTest` 补齐常开麦生产路径（`prod_openmic_ns_on`）对比（可选补测 AGC1 vs AGC2 组合；仅在有实测数据证明不损语音且更低泵浦时才改 AGC 约束，否则保留原 AGC 开关）；常开麦生产路径在 AGC ON 下语后回落噪声相对 `raw_ns_on_agc_on` 至少再降 ≥6 dB 且语后 SNR 明显提升、语音段不明显变轻；更新 `docs/testing/agc-wind-report.md`。
Allowlist：
- `app/src/main/java/com/kuma/motointercom/RiderAudioEngine.kt`
- `app/src/main/java/com/kuma/motointercom/Wind*.kt`（可新增，不得破坏既有 `WindNoiseFilterTest` 指标）
- `app/src/main/java/com/kuma/motointercom/Agc*.kt`（可新增）
- `app/src/main/java/com/kuma/motointercom/VoxVoiceEvidence.kt`（仅如需补充只读证据或常开麦判定，不得破坏 `VoxVoiceEvidenceTest`）
- `app/src/test/java/com/kuma/motointercom/Agc*.kt`、`app/src/test/java/com/kuma/motointercom/Wind*.kt`（新增测试或补充用例，不得削弱既有断言）
- `app/src/androidTest/java/com/kuma/motointercom/NativeNoiseGainInstrumentationTest.kt`（仅传 `preFilterEnabled = false` 保持纯 APM 基准，不得削弱断言）
- `app/src/androidTest/java/com/kuma/motointercom/AgcWindInteractionInstrumentationTest.kt`
- `docs/testing/agc-wind-report.md`
Denylist：其余全部（含 `VoxGate.kt`、`BreathPopSuppressor.kt`、既有 `VoxGateTest.kt`/`VoxVoiceEvidenceTest.kt`/`BreathPopSuppressorTest.kt`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、依赖）
锁定契约：PCM16/采样率/声道游标、VOX 状态机与门限、RNNoise 顺序与重置、AEC、线程所有权、跨端协议及既有 15 项音频集成回归契约不变。
必跑验证：定向单测（新增测试 + `WindNoiseFilterTest` + `VoxGateTest` + `VoxVoiceEvidenceTest` + `BreathPopSuppressorTest`）；主线全量 `.\gradlew.bat --no-daemon testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta --continue`（既有 Beta SQLite 隔离异常如实记录，不反复重试/不改环境）；群组预览全量 `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview` 与 `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`。总控另在 API36 模拟器跑 15 项音频回归 + `AgcWindInteractionInstrumentationTest`。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
