# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：R8 降低 Android 常开麦 AGC 语后残余风噪回升，保留小声语音增益。
- 集成基线：`main` @ `2b052e1`，集成分支 `codex/group-radio-r5`。
- 收口条件：审核 Diff、量化回环和主线/群组全量，阻塞项按宪章处理。
- 批次状态：执行中

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R8-AGC | codex/r8-agc / ../r8-agc | 见下 | AGC 与回环、报告，路径见下 | 其余全部 | 语音、VOX、旁路、APM、协议 | Android 两端全量及 API36 | 无 | 执行中 |

## 依赖与串行约束
- 音频任务唯一 Owner。总控独立准备 API36 模拟器并复核旧基线、候选结果及集成门禁。设备串行使用。

## 派单展开
[TASK] R8-AGC | 分支: codex/r8-agc | 基线: 2b052e1
目标:
- 缓解 R7 常开麦语后 AGC ON 相对 OFF 的 +17.10 dB 抬升。
验收标准:
- 同设备同信号同窗口对照 R7 与新生产路径，降低 AGC ON 语后绝对噪声和 ON/OFF 差值（目标均改善至少 6 dB），语后 SNR 提升、P50 不明显恶化，语音混合损失 ≤1 dB。保留真实 OFF 参考，禁止抬高对照、关闭 AGC、硬静音、修改测量口径。记录数字和限制，增加可执行回归断言。
- 只对可信非语音残余做平滑限制，不增加整帧延迟或逐帧分配；验证低男声、轻声/短促、混风、语音恢复、旁路与重置。保留 R7 全部断言。
Allowlist（仅允许修改）:
- app/src/main/java/com/kuma/motointercom/{RiderAudioEngine,Agc*,VoxVoiceEvidence}.kt
- app/src/test/java/com/kuma/motointercom/Agc*.kt
- app/src/androidTest/java/com/kuma/motointercom/AgcWindInteractionInstrumentationTest.kt
- docs/testing/agc-wind-report.md
Denylist（严禁触碰）:
- 其余全部，含治理、构建、版本、其他分支。
锁定契约:
- VOX 状态机、静音、窗口、raw CRC、AEC、RNNoise 顺序、线上协议与接口不变。
必跑验证:
- .\gradlew.bat --no-daemon testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta
- .\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview
- .\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest
- API36 AgcWindInteractionInstrumentationTest，既有音频集成由总控补跑。异常须如实报告。
