# PROGRESS

仅由 Coordinator 维护。Worker 只读，进展写入交卷报告，由 Coordinator 合并后更新本文件。

## 当前基线
- 分支：`main`
- 版本与发布：以 `version.properties` 与 `docs/releases/versioning.md` 为准

## 已完成批次
- 2026-12-27 R5 降噪改进（`R5-WIND`，实现 `79bd708`，合并 `4111e30`）：`RiderAudioEngine` 接入无逐帧分配的 `WindNoiseFilter`，对低频占优帧做自适应二阶高通，VOX 关闭保持逐字节直通；静音、低强度、VOX 关门、旁路及线程/revision 变化时隔离检测与 IIR 历史，仅处理 `position..limit` 有效 PCM 窗口。合成对照：70 Hz 轰鸣在 8/16/44.1/48 kHz 均衰减约 14.24 dB；70 Hz 混合语音中 70 Hz 保留 18.8%，190 Hz 基频保留 86.6%，380 Hz 保留 98.0%；110 Hz 谐波低男声保留 100% 且正常开麦；常规阵风 RMS 保留 50.3%、峰值 45.63→37.78 且未误开 VOX；强阵风 RMS 保留 43.8% 但仍可能误开 VOX（已记录边界）。总控在候选 `79bd708` 验证：Debug 全量 `testDebugUnitTest` 895/895，主线 `lintDebug`/`lintBeta`/`assembleDebug`/`assembleDebugAndroidTest`/`assembleBeta` 通过，Beta 定向 `WindNoiseFilterTest` 14/14；群组预览 `testGroupPreviewUnitTest` 317/317、`testGroupPreviewReleaseUnitTest` 1/1、双 Lint 0 错误、`assembleGroupPreview` 与 `assembleGroupPreviewAndroidTest` 通过；API36 模拟器音频集成回归 15/15。遗留：Beta 全量 `testBetaUnitTest` 有 3/895 项因 Robolectric/后台 SQLite `unable to open database file` 污染报 `UncaughtExceptionsBeforeTest`（未改基线 `a479137` 同样复现 4 项，属既有测试隔离问题，本次未改测试环境）；道路/双机/强阵风真机听感未验证。
- 2026-12-26 R5 真机体验修复（`R5-NAV-HINT` / `R5-NOTIF-LIMIT`）：合并导航通话播报提示 `629d455`（房间音频面板与设置页提示卡 + Compose 测试）及群组前台通知节流 `a3748b3`（350ms 合并/尾态刷新/内容去重 + 单测）。总控在合并结果上验证：`testGroupPreviewUnitTest` 317/317、`testGroupPreviewReleaseUnitTest` 1/1、双 Lint 0 错误、群组预览 APK 与 AndroidTest 构建通过。
- 2026-12-26 真机复测（`319dbbb`，Android 16 / API 36，`groupPreview` 调试签名）：本地单人房间内 3.64 秒内发出 60 次频道切换点击，前台通知入队 10 次，未观察到系统限流，最终通知与公共频道一致。常规字号下房间音频面板和设置页均完整显示高德播报提示。未验证超大字号、双机通话或道路场景，未跑 `connected*AndroidTest`。
- 2026-12-26 R5 群组预览验证记录整理（`R5-VERIFY-01`/`02`/`03`）：合并 Android 证据 `463eaa7`、Node 证据 `be2ed15`、文档整理 `5364f8b`；证据位于 `docs/verification/evidence/2026-11-23-group-radio-r5/`，验证记录见 `docs/verification/2026-11-23-group-radio-r5.md`。
- 总控验证在 `ce3c19e` 上通过：Android 三组 Gradle 退出码 `0`、Node `npm test` 60/60；后续仅合并文档与证据。正式签名打包与物理设备门禁仍 `NOT RUN`。

## 进行中
- R6 降噪第二阶段第一批并行：`R6-AUDIO-BENCH`（离线评测与真实风噪数据入口）、`R6-CLOUD-ANS`（云端 RTC ANS 配置与 A/B 入口）、`R6-WIND-V2`（多特征风噪识别与分频自适应抑制）；`R6-VOX-V2` 等待 `R6-WIND-V2` 合并后派发。

## 阻塞 / 待决策
- 无
