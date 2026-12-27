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
| R8-ISOLATION | codex/r8-isolation / ../r8-isolation | 解决基线 Beta 门禁泄漏 | 仅下列非 AGC 测试夹具 | 其余全部 | 不改生产与测试环境 | Android 两端全量 | 独立 | 执行中 |
| R8-CAPTURE | codex/r8-capture / ../r8-capture | 恢复采集验证 | NativeAudioIoGateInstrumentationTest.kt | 其余全部 | 不改断言及超时 | Android 两端全量和原生采集 | 无 | 执行中 |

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

[TASK] R8-ISOLATION | 分支: codex/r8-isolation | 基线: f2fc0ec
目标:
- 排除阻塞本批的既有 Robolectric Beta SQLite 跨测试泄漏。本次基线 914 中 3 失败，PRAGMA journal_mode=WAL SQLITE_CANTOPEN。
验收标准:
- 依据可核查根因，仅修复必要测试夹具的资源所有权和生命周期，防止后台任务越过测试边界。保持全部断言及覆盖，Debug/Beta 全量通过。小范围修改，无法满足先报 BLOCKED。
Allowlist（仅允许修改）:
- app/src/test/java/com/kuma/motointercom/*RobolectricTest.kt、PairingRepositoryTest.kt、PairingTestFixture.kt（后两者同目录）
Denylist（严禁触碰）:
- 其他全部，含 AGC、生产、构建、治理、版本与测试环境。
锁定契约:
- 禁止换数据库模式、改环境或 Runner、吞异常、删减断言、绕过生产行为、sleep 或放宽超时。
必跑验证:
- 与 R8-AGC 相同的三条 Gradle 全量命令；无需使用模拟器。与音频独立，合并前总控复核组合结果。

[TASK] R8-CAPTURE | 分支: codex/r8-capture | 基线: e160b4d
目标:
- 总控 API36 同机复现旧版 R7 和 R8 的 NativeAudioIoGateInstrumentationTest:219 失败，判断非零采集探针是否被实际风噪滤波清除。
验收标准:
- 有证据证明属于夹具输入问题才修改，保留生产音频链，使用能通过滤波的确定性音频测试录音重启；如发现生产回归先报告。不删改断言、帧数、超时，不改环境。
Allowlist（仅允许修改）:
- app/src/androidTest/java/com/kuma/motointercom/NativeAudioIoGateInstrumentationTest.kt
Denylist（严禁触碰）:
- 其余全部，含生产与治理、构建、版本。
锁定契约:
- 暂停旧帧隔离与恢复真实非零 PCM，超时、帧数、原始断言不变。
必跑验证:
- R8-AGC 三条 Gradle 命令、API36 NativeAudioIoGateInstrumentationTest。独立任务，模拟器独占，验证后释放。

## R8-AGC 补充复审（2026-12-28）
- b556220 同轮 11 场景通过，但无语音预热期 preApmWarmupCrc32 为 2581633916（旧版 468417883）。弱起音证据可能误置持续状态。
- 沿用 R8-AGC 同一 Owner、Worktree、Allowlist、锁定契约与全量命令，补交建立在 b556220 上。强抑制的激活需更可靠的持续语音证据，单帧轻声保护仍须立即生效，首次/再次轻声逐字节直通，语前风噪预热 CRC 与 R7 一致，原语后目标不变。不可硬编码夹具、减弱既有测量或语音断言。
- 模拟器待 R8-CAPTURE 释放后由总控分配。主线、群组与 11 场景组合重验。
