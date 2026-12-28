# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：R9 降噪优化，解决常开麦语前 AGC 噪声抬升与强抑制误触发问题，保持语后抑制效果与语音响度。
- 集成基线：`main` @ `fa30968`，集成分支 `codex/group-radio-r5`。
- 收口条件：审核 Diff 与 Allowlist、API 36 11 场景回环达标、22 项音频集成回归通过、Android 主线与群组预览全量门禁通过。
- 批次状态：执行中

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R9-AGC-PRE-VOICE | codex/r9-agc / ../r9-agc | 见展开 | `RiderAudioEngine.kt`、`Agc*.kt`（main/test）、`VoxVoiceEvidence.kt`、`AgcWindInteractionInstrumentationTest.kt`、`agc-wind-report.md` | 其余全部 | VOX、静音、窗口、raw CRC、AEC、RNNoise、协议 | Android 主线与群组全量 + API 36 11 场景回环 | 无 | 执行中 |

## 依赖与串行约束
- 依赖关系：无（音频热路径唯一 Owner）。
- 并行前提：共享热点文件 `RiderAudioEngine.kt` 单写串行；API 36 模拟器串行使用，由总控启动并协调移交。

## 派单展开
```text
[TASK] R9-AGC-PRE-VOICE | 分支: codex/r9-agc | 基线: fa30968
目标:
- 解决 R8 遗留的两个核心问题：常开麦语前（首次人声前）AGC ON 相对 OFF 仍有约 +7.0 dB 噪声抬升，以及强抑制状态机在类语音噪声/偶发误检下容易误触发或锁死整段流的风险，同时保持语后降噪与语音响度不回退。
验收标准:
- 语前 AGC 噪声抬升优化：在 API 36 同轮 11 场景回环中，常开麦生产路径（`prod_openmic_ns_on_agc_on`）语前解码噪声相对同轮 R7/R8 AGC ON（约 -71.1 dBFS）至少降低 >= 6.0 dB，语前 AGC ON/OFF 差值收窄至 <= +1.5 dB，语前解码 SNR 相对 R7 AGC ON 提升 >= 6.0 dB；保留真实 AGC OFF 参考，禁止抬高 OFF 对照、关闭 AGC 或硬静音。
- 语后与语音不回退：语后解码噪声不劣于 R8 水平（相对 R7 仍降低 >= 12 dB 且 ON/OFF 差值改善 >= 12 dB），语后 P50 不恶化，语后 SNR 不劣于 R7+12 dB，语音混合电平相对 R7/raw 损失 <= 1.0 dB。允许调整 R8 新增的「R8 preApmWarmupCrc32 == R7」和「preApmInitialNoise.rms == R7」两项旧断言，改为校验语前解码噪声改善、语前 SNR 提升与非零平滑输出，同时保留 `rawWarmupCrc32` 一致及 R7 全部既有断言。
- 强抑制抗误触发与边界保护：重构/强化强抑制的触发与恢复判据（避免单次误检或短暂类语音干扰永久锁死深抑制，或对风噪/非语音置信度设置严格门控与平滑衰减/恢复），保证零整帧延迟、无逐帧对象分配、不硬静音，静音/VOX 关门/线程/格式/revision 切换严格隔离。
- JVM 回归测试：在 `AgcWindFloorGuardTest.kt` 补充专项用例，覆盖（1）语前持续纯风噪/呼吸在 AGC ON 下的平滑深压制与非零输出；（2）类语音干扰（如低频周期轰鸣/窄带风哨/高频非周期气流/周期呼吸爆音）不误触发异常锁死且不误伤随后语音；（3）从语前与语后深抑制状态切入轻声起音、110 Hz 低男声、宽带语音、短促辅音及混风语音时的首帧无损恢复；（4）线程、格式、发送态与 revision 重置隔离。保留既有全部测试通过。
- 文档更新：在 `docs/testing/agc-wind-report.md` 顶部补充 R9 实现机制、API 36 实测对比表与遗留局限（如实标注合成回环边界，不声称内部 AGC 增益为零或替代真实道路听感）。
Allowlist（仅允许修改）:
- app/src/main/java/com/kuma/motointercom/RiderAudioEngine.kt
- app/src/main/java/com/kuma/motointercom/Agc*.kt
- app/src/main/java/com/kuma/motointercom/VoxVoiceEvidence.kt
- app/src/test/java/com/kuma/motointercom/Agc*.kt
- app/src/androidTest/java/com/kuma/motointercom/AgcWindInteractionInstrumentationTest.kt
- docs/testing/agc-wind-report.md
Denylist（严禁触碰）:
- 其余全部，含 `WindNoiseFilter.kt`、`BreathPopSuppressor.kt`、`VoxGate.kt`、既有非 Agc 单测、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、其他分支。
锁定契约:
- VOX 状态机与门限、静音、有效窗口 `position..limit`、raw CRC、AEC/AGC 开启、RNNoise 顺序与重置、线上协议与接口不变。
必跑验证:
- `.\gradlew.bat --no-daemon testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta`
- `.\gradlew.bat --no-daemon :app:testGroupPreviewUnitTest :app:testGroupPreviewReleaseUnitTest :app:lintGroupPreview :app:lintGroupPreviewRelease :app:assembleGroupPreview`
- `.\gradlew.bat --no-daemon -PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`
- API 36 模拟器实跑 `AgcWindInteractionInstrumentationTest`（11 场景，含同轮 R7 对照）；22 项既有音频集成回归由总控在集成前统一复核。
```

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
