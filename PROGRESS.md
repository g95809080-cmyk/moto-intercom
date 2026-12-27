# PROGRESS

仅由 Coordinator 维护。Worker 只读，进展写入交卷报告，由 Coordinator 合并后更新本文件。

## 当前基线
- 分支：`main`
- 版本与发布：以 `version.properties` 与 `docs/releases/versioning.md` 为准

## 已完成批次
- 2026-12-27 R6 降噪第二阶段 `R6-BREATH`（实现 `3b0622e` / 合并 `7b1be77`）与 `R6-MOTONOISE`（`6643d58` / 合并 `05ce177`）：`BreathPopSuppressor` 在 VOX 启用路径接入风噪滤波之后、语音证据之前，基于 180/1200 Hz 三频带、低高频对比度、过零率、95/110/135/165 Hz 周期性及爆破音保护，抑制 80–120 ms 呼吸样低频气流与 20–40 ms 喷麦，1.5 ms 攻击并平滑恢复；量化：呼吸爆发 RMS `-10.78` 至 `-18.22 dB`，喷麦 `-24.55` 至 `-31.41 dB`，喷麦后紧接 110 Hz 低男声整体 `-0.28 dB`，110 Hz/低频加重男声/宽带/短促 `/p/`/混合 `/b/` 全部 `0.0 dB` 且 VOX 开麦帧不变；VOX 关闭逐字节直通与状态隔离保持。`tools/moto-noise` 新增骑行 RNNoise 数据清单、确定性 SNR/工况混合、分组切分、manifest 校验、RNNoise PCM 导出与离线评测工具（8/8 离线单测；合成语料+RWTH 归档流程实跑通过，音频/模型未入库，原生 48 kHz 实录和官方训练尚未执行）。总控验证：Python 8/8；专项 Breath 8/8、Wind/Vox 回归通过；主线 Debug 909/909、Lint/Build 通过，Beta 全量 1/909 因既有 SQLite 隔离异常失败；群组预览 321/321、Release 1/1、Lint/APK 通过；API36 模拟器音频集成 15/15。`R6-AGC` 已续派，待设备诊断。
- 2026-12-27 R6 降噪第二阶段 `R6-VOX-V2`（实现 `ef47fe2` / 合并 `d4abfea`）：在采集链路复用只读 `WindNoiseFilter` 频带/周期性/稳定性证据与滤波后活动窗口过零率，新增无逐帧分配的 `VoxVoiceEvidence`；`VoxGate` 新增证据重载并保留 `update(level, now)` 旧行为，证据不可用/短窗/重置回退电平逻辑。量化：强阵风滤波后 VOX 误开 **114 → 0 帧**（降幅 100%，超过 ≥80% 目标），普通阵风 0 误开；110 Hz 低男声、宽带语音、短促语音、混风语音均在第 3 帧按原 `ATTACK_MS` 开麦；风噪滤波基线完全不变（70 Hz -18.1 dB、110 Hz 保留 100%、普通/强阵风 42.01%/35.36%）。总控在合并结果验证：Debug 全量 **901/901**、主线 Lint/Build 通过；Beta 全量 3/901 因既有 Robolectric SQLite 隔离异常失败；群组预览 **321/321**、Release 1/1、Lint/APK 通过；API36 模拟器音频集成 **15/15**。遗留：Beta 测试隔离问题未修；真实道路/蓝牙/强阵风听感未验证；`R6-BREATH` 与 `R6-MOTONOISE` 已继续派发。
- 2026-12-27 R6 降噪第二阶段第一批（`R6-AUDIO-BENCH` `7be31fa` / 合并 `c00c88c`、`R6-CLOUD-ANS` `8c606f0` / 合并 `df4f9f0`、`R6-WIND-V2` `ddc9ad3` / 合并 `e6a778e`）：新增 `tools/audio-bench` 离线评测与 RWTH 风噪归档校验（7/7 离线单测，归档 SHA-256 `D32BFA809CE4AB759613CE1ABAB3027A4E5E428B2E972D65DCE1F389114CC222`，音频未入库）；群组 RTC 增加 `volcGroupRtcAnsMode` 构建配置（默认 `AUTOMATIC`，支持 DISABLE/LOW/MEDIUM/HIGH/AUTOMATIC，非法值配置期拒绝，`setAnsMode` 在采集前调用且失败销毁引擎/释放焦点，单测 4/4，HIGH 覆盖构建通过；缺真实凭据/双机未做云端听感 A/B）；`WindNoiseFilter` 升级为多特征风噪识别与分频自适应抑制，量化：70 Hz 四采样率衰减约 18.1 dB、混合 190/380 Hz 保留 87.77%/98.36%、110 Hz 低男声保留 100%、普通阵风 42.01% 且不误开 VOX、强阵风 35.36%（VOX 误开 117→114，边界未消除）。总控在合并结果上验证：主线 Debug 895/895、两套 Lint 0 错误、Debug/Beta 与 AndroidTest 构建通过；Beta 全量 1/895 因既有 Robolectric SQLite 隔离异常失败；群组预览 321/321、Release 1/1、双 Lint 0 错误、APK/AndroidTest 通过；API36 模拟器音频集成 15/15；遗留真实道路/云端 A/B 未验、Beta 测试隔离问题未修。
- 2026-12-27 R5 降噪改进（`R5-WIND`，实现 `79bd708`，合并 `4111e30`）：`RiderAudioEngine` 接入无逐帧分配的 `WindNoiseFilter`，对低频占优帧做自适应二阶高通，VOX 关闭保持逐字节直通；静音、低强度、VOX 关门、旁路及线程/revision 变化时隔离检测与 IIR 历史，仅处理 `position..limit` 有效 PCM 窗口。合成对照：70 Hz 轰鸣在 8/16/44.1/48 kHz 均衰减约 14.24 dB；70 Hz 混合语音中 70 Hz 保留 18.8%，190 Hz 基频保留 86.6%，380 Hz 保留 98.0%；110 Hz 谐波低男声保留 100% 且正常开麦；常规阵风 RMS 保留 50.3%、峰值 45.63→37.78 且未误开 VOX；强阵风 RMS 保留 43.8% 但仍可能误开 VOX（已记录边界）。总控在候选 `79bd708` 验证：Debug 全量 `testDebugUnitTest` 895/895，主线 `lintDebug`/`lintBeta`/`assembleDebug`/`assembleDebugAndroidTest`/`assembleBeta` 通过，Beta 定向 `WindNoiseFilterTest` 14/14；群组预览 `testGroupPreviewUnitTest` 317/317、`testGroupPreviewReleaseUnitTest` 1/1、双 Lint 0 错误、`assembleGroupPreview` 与 `assembleGroupPreviewAndroidTest` 通过；API36 模拟器音频集成回归 15/15。遗留：Beta 全量 `testBetaUnitTest` 有 3/895 项因 Robolectric/后台 SQLite `unable to open database file` 污染报 `UncaughtExceptionsBeforeTest`（未改基线 `a479137` 同样复现 4 项，属既有测试隔离问题，本次未改测试环境）；道路/双机/强阵风真机听感未验证。
- 2026-12-26 R5 真机体验修复（`R5-NAV-HINT` / `R5-NOTIF-LIMIT`）：合并导航通话播报提示 `629d455`（房间音频面板与设置页提示卡 + Compose 测试）及群组前台通知节流 `a3748b3`（350ms 合并/尾态刷新/内容去重 + 单测）。总控在合并结果上验证：`testGroupPreviewUnitTest` 317/317、`testGroupPreviewReleaseUnitTest` 1/1、双 Lint 0 错误、群组预览 APK 与 AndroidTest 构建通过。
- 2026-12-26 真机复测（`319dbbb`，Android 16 / API 36，`groupPreview` 调试签名）：本地单人房间内 3.64 秒内发出 60 次频道切换点击，前台通知入队 10 次，未观察到系统限流，最终通知与公共频道一致。常规字号下房间音频面板和设置页均完整显示高德播报提示。未验证超大字号、双机通话或道路场景，未跑 `connected*AndroidTest`。
- 2026-12-26 R5 群组预览验证记录整理（`R5-VERIFY-01`/`02`/`03`）：合并 Android 证据 `463eaa7`、Node 证据 `be2ed15`、文档整理 `5364f8b`；证据位于 `docs/verification/evidence/2026-11-23-group-radio-r5/`，验证记录见 `docs/verification/2026-11-23-group-radio-r5.md`。
- 总控验证在 `ce3c19e` 上通过：Android 三组 Gradle 退出码 `0`、Node `npm test` 60/60；后续仅合并文档与证据。正式签名打包与物理设备门禁仍 `NOT RUN`。

## 进行中
- `R6-AGC`（AGC 与降噪协同诊断，量化残余风噪回升）：工作区 `../r6-agc`，基线 `05ce177`，执行中。

## 阻塞 / 待决策
- 无
