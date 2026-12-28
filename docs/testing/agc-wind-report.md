# R9-AGC-PRE-VOICE：语前 AGC 抬噪与深抑制锁存修正（2026-12-28）

R9 将 `AgcWindFloorGuard` 的深抑制从“确认过持续人声后锁存到流结束”改为“当前连续可信风噪达到 30 ms 后生效”。AGC ON 的可信残余风噪在语前和语后均平滑收敛到 `0.045x`；单帧风噪误检只会进入原有 `0.18x` 软保护，不能锁住后续整段流。任一有声或高频起音证据会在当前帧恢复 `1.0x` 并清空风噪连续量；中性证据平滑释放。实现仍为逐样本因果处理，无整帧延迟、无逐帧对象分配、不硬静音，也未关闭 WebRTC AGC。

JVM 定向测试 7/7 通过，覆盖持续纯风噪/呼吸的语前非零深压制，低频周期轰鸣、窄带风哨、高频非周期气流和周期呼吸爆音后的语音首帧恢复，110 Hz 低男声、宽带、短促辅音、混风与轻声起音，以及发送态、线程、格式和 revision 隔离。

API 36 `medium_phone` 模拟器同轮 11 场景 native APM/Opus 回环通过（1/1，115.364 s）。三条常开麦对照的 raw CRC32 均为 `2080919457`；R9 的 pre-APM CRC32 按预期由 R7/R8 的 `468417883` 变为 `2827368865`，语前 pre-APM RMS 从 `-65.62` 降至 `-78.18 dBFS`，输出 RMS `4.04`，保持非零平滑输出。

| 常开麦路径 | 语前噪声 (dBFS) | 语前 SNR (dB) | 语后噪声 (dBFS) | 语后 P50 (dBFS) | 语音混合 (dBFS) | 语后 SNR (dB) |
| --- | --- | --- | --- | --- | --- | --- |
| AGC OFF | -78.16 | 54.05 | -88.36 | -88.71 | -24.11 | 64.25 |
| R7 AGC ON 同轮旧路径 | -71.20 | 53.77 | -70.91 | -81.85 | -17.44 | 53.47 |
| R9 AGC ON | -86.56 | 69.50 | -90.30 | -90.40 | -17.06 | 73.24 |

按同轮读数，R9 语前噪声相对 R7 AGC ON 降低 15.36 dB，语前 ON/OFF 差为 -8.40 dB，语前 SNR 提升 15.73 dB。语后噪声相对 R7 降低 19.39 dB，ON/OFF 差从 R7 的 +17.45 dB 改为 -1.94 dB，P50 改善 8.55 dB，语后 SNR 提升 19.77 dB。语音混合相对 R7 增加 0.38 dB、相对 raw AGC ON 的 `-16.94 dBFS` 仅损失 0.12 dB，未牺牲正常语音响度。

这些数值是确定性合成风噪、呼吸与谐波语音在单机回环中的整链路结果，包含前级保护、WebRTC APM、Opus 编解码和调度差异，不能解释为 WebRTC 内部 AGC 增益为零，也不能替代真实头盔麦克风、蓝牙链路和道路听感。未被当前证据识别的极轻语音仍可能被衰减；真实复合风场的误检边界仍需道路测试。

---

# R8-AGC：常开麦语后残余风噪与 WebRTC AGC 协同报告

## R8 复审修正（2026-12-28）

总控复测 `b556220` 时发现，无人声的风噪和呼吸预热段已经触发了深抑制。同轮 R7 与该版的 pre-APM 预热 CRC32 分别为 `468417883` 和 `2581633916`，语前 pre-APM 电平从 `-65.62` 降至 `-78.18 dBFS`。原先单帧起音保护同时置位了持续状态，因此旧版语后结果包含提前抑制的影响。

修正后分开处理两种判断。

- 逐帧保护沿用 R7。低声、短音或高频起音只要符合已有语音特征就立即恢复 `1.0x`，无需等待确认。
- 深抑制要求至少两个回调、连续至少 40 ms 的周期性语音或有界过零率语音证据。按每声道样本数累计，单独的高频起音不计入，中断即清空未确认的累计量。确认后保持到发送关闭、线程/格式/revision 切换或显式重置。仅 AGC ON 且后续判定为风噪的帧才向 `0.045x` 平滑收敛，其余风噪沿用 R7 的 `0.18x`。未增加音频缓冲或整帧延迟。

JVM 定向测试 6/6 通过，覆盖 400 帧纯风噪与呼吸逐字节对照、孤立轻声后回风、持续轻声后回风和再次轻声。11 场景回环新增同轮 R7 ON 与 R8 ON 的 pre-APM 预热 CRC32、语前 RMS 等值断言，以及语后 SNR 提升断言。原始输入、窗口、真实 OFF、语音和语后噪声门槛不变。

API 36 模拟器首轮在 `filtered_ns_off_agc_on` 报解码播放停滞。相同 APK、相同超时重跑 11 场景通过（1/1，117.542 s）。三条常开麦路径的 raw CRC32 均为 `2080919457`，pre-APM 预热 CRC32 均为 `468417883`，语前 pre-APM 均为 `-65.62 dBFS`。同轮解码结果如下。

| 常开麦路径 | 语后噪声 (dBFS) | 语后 P50 (dBFS) | 语音混合 (dBFS) | 语后 SNR (dB) |
| --- | --- | --- | --- | --- |
| AGC OFF | -88.59 | -88.75 | -24.40 | 64.19 |
| R7 AGC ON | -71.07 | -81.93 | -17.05 | 54.02 |
| 修正后 R8 AGC ON | -90.73 | -90.92 | -17.03 | 73.70 |

按表中读数，语后噪声降低 19.66 dB，ON/OFF 差从 +17.52 降至 -2.14 dB，P50 降低 8.99 dB，语后 SNR 提升 19.68 dB，语音混合变化 +0.02 dB。语前解码 ON 相对 OFF 仍高 7.60 dB，符合语前保留原路径的目标。

连续的类语音噪声仍可能误触发，未被识别的轻声仍有被衰减的风险。ON/OFF 对比衡量包含前级保护和编解码在内的整链路净变化，无法单独测得 WebRTC 内部 AGC 增益。合成回环不能替代头盔、蓝牙或道路听测。

## R8 修正前的实现与 API 36 初测（2026-12-27）

- 生产 `RiderAudioEngine` 继续同时开启 WebRTC AGC1/AGC2，并将同一个内部 AGC 开关联动到 `AgcWindFloorGuard`。AGC OFF 夹具会同时关闭原生 APM AGC 与语后补偿，保留真实 R7 OFF 参考；另有显式旧路径场景在 AGC ON 下关闭补偿，供同轮比较。
- `AgcWindFloorGuard` 仍以 `0.18x` 平滑限制普通可信风噪；同一流首次确认人声后，`voiceObserved` 会持续到发送关闭、producer/格式/revision 切换或显式 reset。若 AGC 开启，后续可信非语音残余以相同 20 ms 时间常数平滑收敛到 `0.045x`。语音证据仍在当前帧立即恢复 `1.0x`，不增加帧延迟或逐帧分配，也不硬静音。
- JVM 回归覆盖同信号 R7/候选对照、首次轻声起音与进入 `0.045x` 后再次轻声恢复的首帧字节级直通、语后额外改善 `>=6 dB`、非零输出，以及 revision/线程/格式/发送态重置；保留 R7 的低男声、短促、混风、旁路与窗口断言。
- API 36 模拟器真实 native APM/Opus 回环 11 场景初测通过（合成夹具，非道路听感）：

| 场景 | 语后噪声 (dBFS) | 语后 P50 (dBFS) | 语音混合 (dBFS) | 语后 SNR (dB) |
| --- | --- | --- | --- | --- |
| AGC OFF / R7 参考 | `-88.34` | `-88.57` | `-24.09` | `64.25` |
| R7 AGC ON / 同轮旧路径 | `-71.40` | `-81.54` | `-17.07` | `54.33` |
| R8 AGC ON / 候选生产路径 | `-90.26` | `-90.18` | `-17.05` | `73.21` |

- 候选相对同轮 R7 AGC ON：语后绝对噪声改善 `18.86 dB`、P50 改善 `8.64 dB`、语后 SNR 提升 `18.88 dB`，语音混合变化 `+0.02 dB`。AGC ON/OFF 差值由 R7 的 `+16.94 dB` 改为 `-1.92 dB`，改善 `18.86 dB`；这是包含前级保护、APM 与编解码的整链路净变化，不能据此声称 WebRTC 内部 AGC 增益本身不再抬升。结果满足两项至少 `6 dB`、P50 不恶化和语音损失不超过 `1 dB` 的目标。
- 初测生产回调 P95 为 `391.8 us`；未增加整帧延迟。合成单机回环不能替代真实头盔、蓝牙链路和道路听感，最终数字仍以当前候选提交完成全量门禁后的复测为准。

---

# R7-OPENMIC-AGC：常开麦残余风噪保护与 WebRTC AGC 协同报告

## R7 实现与验证状态（2026-12-27）

- `RiderAudioEngine` 的前级链已从 VOX 开关解耦：默认在未静音采集时始终执行 `WindNoiseFilter -> BreathPopSuppressor -> VoxVoiceEvidence`，覆盖 VOX 与常开麦；`preFilterEnabled = false` 只供受控 raw/APM 基准夹具使用。
- 新增 `AgcWindFloorGuard`，位于上述前级链之后、RNNoise/WebRTC APM 之前。它只在实际发送态处理 `position..limit`，对纯风噪残余以 20 ms 时间常数平滑收敛到 `0.18x`（稳态约 `-14.9 dB`），检测到语音特征立即恢复 `1.0x`；静音、VOX 关门、producer/采样率/声道/revision 切换均重置历史。
- 保留 WebRTC AEC/AGC 与 RNNoise 顺序，不关闭 AGC；因此小声语音原有约 `+9 dB` 增益契约不变。
- JVM 定向测试已完成：覆盖残余风噪额外压制 `>=10 dB`、110 Hz 低男声/宽带/短促/混风语音 `<=1 dB` 衰减且首帧恢复、窗口边界、发送关闭、线程与 revision 隔离；既有 Wind/VOX/VoiceEvidence/Breath 测试无回归。
- `AgcWindInteractionInstrumentationTest` 已扩展为 10 个场景，新增 `prod_openmic_ns_on` 与 `raw_ns_on` 的 AGC OFF/ON A/B，设备断言要求生产常开麦语后噪声相对 `raw_ns_on_agc_on` 至少降低 `6 dB`、语后 SNR 提升且语音段不低于 raw `-1 dB`。
- **总控已在 Android 16 / API 36 模拟器（medium_phone）独立实跑 R7**：10 场景 `AgcWindInteractionInstrumentationTest` 通过（`1/1`），15 项既有音频集成回归通过（`15/15`）；主线 Debug 单测 `914/914`、群组预览 `321/321`、Release `1/1`，Lint 0 错误与各 APK 构建通过。实测汇总（合成夹具，非道路听感）：

| 场景 | AGC | 语前噪声 (dBFS) | 语后回落噪声 (dBFS) | 语后 P50 (dBFS) | 语音混合 (dBFS) | 语后 SNR (dB) |
| --- | --- | --- | --- | --- | --- | --- |
| `raw_ns_on_agc_off` | off | `-42.35` | `-60.89` | `-67.39` | `-24.04` | `36.85` |
| `raw_ns_on_agc_on` | on | `-42.35` | `-50.80` | `-57.63` | `-17.01` | `33.79` |
| `prod_openmic_ns_on_agc_off` | off | `-65.62` | `-88.50` | `-88.65` | `-24.40` | `64.10` |
| `prod_openmic_ns_on_agc_on` | on | `-65.62` | `-71.40` | `-81.47` | `-17.05` | `54.35` |

- AGC ON 下 `prod_openmic_ns_on` 相对 `raw_ns_on`：语前噪声 `-23.27 dB`、语后回落噪声 `-20.60 dB`、语后 P50 `-23.84 dB`、语后 SNR `+20.56 dB`，语音混合仅 `-0.04 dB`；满足 `>=6 dB` 与语音不低于 `-1 dB` 验收。
- `prod_openmic_ns_on` 内部 AGC ON 相对 OFF 仍抬升语后噪声 `+17.10 dB`（`-88.50 -> -71.40 dBFS`），说明 `AgcWindFloorGuard` 显著压低了绝对底噪，但未消除 APM 内部 AGC 增益保持；真实头盔/道路听感及进一步 AGC 约束仍待后续验证。
- 下文 R6 数据为历史诊断基线，不代表 R7 改动后的结果。

---

## R6 历史诊断基线

## 结论摘要

- **结论**：在连续采集流（`voxEnabled = false`）或 VOX 开门/拖尾（`OPEN` / `HANGOVER`）窗口内，**WebRTC AGC 会把经过风噪抑制后的残余噪声明显重新抬高 `+6.58 dB` 至 `+10.05 dB`**；在标准 WebRTC 降噪模式（`NS = on`）下，语后回落风噪被抬升 `+10.05 dB`（P50 噪声底 `+10.10 dB`），导致语后信噪比净下降 `-1.99 dB`。
- **VOX 交互**：在默认生产路径（`voxEnabled = true`、`voxSensitivity = 50`）下，只要 `WindNoiseFilter + BreathPopSuppressor + VoxVoiceEvidence` 保持关门，进入 WebRTC APM 的是纯零静音帧，**AGC 不会在空闲风噪期发生噪声底泵浦**（差值 `-0.01 dB ~ -0.03 dB`），且语音段获得 `+8.90 dB` 增益提升。
- **是否需要后续生产改动**：**需要有针对性的小范围后续改动，但不应全局关闭 WebRTC AGC**（本单未改动任何生产代码，交由总控验收后另行派单）。

---

## 1. 测量方法与变量控制

### 1.1 测试入口与复用工具

- 诊断测试文件：`app/src/androidTest/java/com/kuma/motointercom/AgcWindInteractionInstrumentationTest.kt`
- 复用组件：复用 `SyntheticAudioSource` 合成语音频段谐波载体，复用 `NativeNoiseGainInstrumentationTest` 的真实本地 WebRTC 回环（`RiderAudioEngine` sender -> native APM / Opus encode -> ICE/DTLS loopback -> Opus decode -> `AudioTrackSink` receiver）及 `WindNoiseFilter`（R6-WIND-V2）、`BreathPopSuppressor`（R6-BREATH）生产实例。
- 隔离性：完全离线、零公网/密钥/真人录音依赖；不修改 `app/src/main/**`、`app/src/test/**` 或 Gradle 配置。

### 1.2 确定性合成信号与分段

在 `AudioRecordDataCallback` 注入前，使用固定随机种子（`20260601L` / `20260602L`）生成 10 ms/帧 PCM16 单声道信号（实测采集格式 `ENCODING_PCM_16BIT / 48000 Hz / 1 ch / 960 bytes`）：

| 帧区间 | 时长 | 阶段名称 | 信号构成 |
| --- | --- | --- | --- |
| `0..199` | 2.0 s | `warmup_wind` | 低通湍流风噪（二阶低通 ~110 Hz + 0.65 Hz 阵风调制 + 宽带气流底噪）+ 每 400 ms 一次 60 ms 非周期呼吸爆音 |
| `200..399` | 2.0 s | `initial_wind_breath` | 同上；测量语前稳态风噪底（采集窗口 `220..360`，解码窗口 80 帧） |
| `400..799` | 4.0 s | `voice_in_wind_breath` | 同上风噪+呼吸，叠加 `SyntheticAudioSource` 220/440/880/1320 Hz 音节包络（3.2 Hz）模拟语音（采集窗口 `480..720`，解码窗口 80 帧） |
| `800..1199` | 4.0 s | `returning_wind_breath` | 语音停止，回落至风噪+呼吸；测量 AGC 在语音自适应后的语后残余风噪抬升（采集窗口 `920..1140`，解码窗口 80 帧） |

**同输入校验**：全部 8 个场景均通过断言验证 `inputFormat = 2/48000/1/960`、`warmupSamples = 96000`、`rawWarmupCrc32 = 2080919457` 完全一致；全部 4 个预滤波场景验证 `preApmWarmupCrc32 = 4105699432` 完全一致。

### 1.3 受控变量矩阵

WebRTC `MediaConstraints` 对齐 `RiderAudioEngine.createLocalAudioTrack()` 生产配置：固定 `googEchoCancellation = true`、`googEchoCancellation2 = true`、`googHighpassFilter = true`，仅按场景切换 `googNoiseSuppression` 与 AGC 开关（**同时**控制 `googAutoGainControl` 和 `googAutoGainControl2` 为同一布尔值，避免 AGC2 残留导致变量泄漏）：

1. **`filtered_ns_off`**（`preFilter=true`, `vox=false`, `NS=false`, `AGC=off/on`）：隔离纯 AGC 对滤波残余风噪的增益作用，同时近似 RNNoise 模式（关闭 WebRTC NS、保留 AGC）的 APM 行为。
2. **`filtered_ns_on`**（`preFilter=true`, `vox=false`, `NS=true`, `AGC=off/on`）：隔离标准 WebRTC NS + AGC 对滤波残余风噪的协同作用。
3. **`raw_ns_on`**（`preFilter=false`, `vox=false`, `NS=true`, `AGC=off/on`）：复现当前生产在 `voxEnabled = false` 时的实际行为（`RiderAudioEngine.kt:650` 旁路风噪/呼吸滤波器）。
4. **`prod_vox_ns_on`**（`preFilter=false`, `vox=true`, `NS=true`, `AGC=off/on`）：直接走 `RiderAudioEngine` 内置 `WindNoiseFilter -> BreathPopSuppressor -> VoxVoiceEvidence -> VoxGate` 完整生产采集路径。

### 1.4 指标定义

- **RMS / dBFS**：窗口内 PCM16 均方根及相对满量程分贝 `20 * log10(rms / 32767)`（静音钳位 `-120 dBFS`）。
- **噪声底代理（P10 / P50 dBFS）**：窗口内逐帧 RMS 转 dBFS 后的 10% 与 50%（中位数）分位值。
- **SNR 代理（dB）**：`20 * log10(voiceMixRms / noiseRms)`，分语前（`initial`）与语后回落（`returning`）两个口径。
- **频谱代理（Low-band vs Speech-band）**：以一阶 300 Hz 低通滤波器将信号分为 `< 300 Hz`（风噪/爆音低频段）与 `>= 300 Hz`（语音/宽带残余段），输出各自 RMS 与 `lowBandShare`。

---

## 2. 实测数据（Android 16 / API 36 真机实跑）

执行命令：

```powershell
.\gradlew.bat --no-daemon assembleDebugAndroidTest
.\gradlew.bat --no-daemon connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.kuma.motointercom.AgcWindInteractionInstrumentationTest
```

结果：`PASS`（8 个场景、4 组 A/B 对比全部通过，零引擎错误）。

### 2.1 前级滤波基线（Pre-APM，采集侧）

| 阶段 | Raw 原始输入 | `WindNoiseFilter + BreathPopSuppressor` 后 | 变化 |
| --- | --- | --- | --- |
| 语前风噪 RMS / dBFS | `250.11` (`-42.35 dBFS`) | `97.30` (`-50.55 dBFS`) | **-8.20 dB** |
| 语前低频占比 (`<300 Hz`) | `0.8523` | `0.4168` | **-43.55 pp** |
| 语音+风噪 RMS / dBFS | `2252.32` (`-23.26 dBFS`) | `2252.32` (`-23.26 dBFS`) | `0.00 dB`（语音段近乎无损） |
| Pre-APM 初始 SNR | `19.09 dB` | `27.29 dB` | **+8.20 dB** |

注：`filtered_*` 场景中 `windFilterMaxStrength = 1.0000`，`breathSuppressorMaxStrength = 0.0000`（见第 3 节交互分析）。

### 2.2 远端解码侧（Post-APM）各场景实测值

| 场景 ID | NS | AGC | 语前噪声 RMS (dBFS) | 语前噪声 P50 (dBFS) | 语音混合 RMS (dBFS) | 语后回落噪声 RMS (dBFS) | 语后噪声 P50 (dBFS) | 语后低频占比 | 解码 SNR 语前 / 语后 (dB) | 采集回调 P95 (us) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `filtered_ns_off_agc_off` | off | off | `67.61` (`-53.71`) | `-56.46` | `2068.87` (`-23.99`) | `80.04` (`-52.24`) | `-54.12` | `0.3646` | `29.71` / `28.25` | `314.17` |
| `filtered_ns_off_agc_on` | off | on | `156.22` (`-46.43`) | `-49.27` | `4645.85` (`-16.97`) | `170.66` (`-45.67`) | `-48.24` | `0.3756` | `29.47` / `28.70` | `311.82` |
| `filtered_ns_on_agc_off` | on | off | `27.16` (`-61.63`) | `-72.97` | `2076.67` (`-23.96`) | `28.06` (`-61.35`) | `-68.44` | `0.3393` | `37.67` / `37.38` | `281.30` |
| `filtered_ns_on_agc_on` | on | on | `63.02` (`-54.32`) | `-64.65` | `5254.48` (`-15.90`) | `89.28` (`-51.29`) | `-58.33` | `0.3310` | `38.42` / `35.40` | `289.17` |
| `raw_ns_on_agc_off` | on | off | `28.62` (`-61.17`) | `-68.94` | `2091.16` (`-23.90`) | `32.46` (`-60.08`) | `-64.21` | `0.4354` | `37.27` / `36.18` | `286.46` |
| `raw_ns_on_agc_on` | on | on | `66.15` (`-53.90`) | `-61.53` | `4682.43` (`-16.90`) | `99.54` (`-50.35`) | `-54.77` | `0.4376` | `37.00` / `33.45` | `300.83` |
| `prod_vox_ns_on_agc_off` | on | off | `0.11` (`-109.31`) | `-112.35` | `254.19` (`-42.21`) | `0.15` (`-106.57`) | `-107.58` | `0.1059` | `67.11` / `64.36` | `1075.73` |
| `prod_vox_ns_on_agc_on` | on | on | `0.11` (`-109.34`) | `-112.35` | `708.21` (`-33.31`) | `0.15` (`-106.58`) | `-107.58` | `0.1037` | `76.03` / `73.27` | `812.40` |

### 2.3 AGC ON 相对 AGC OFF 的增量对比

| 对比组 | 语前噪声抬升 (dB) | 语后回落噪声抬升 (dB) | 语后 P50 噪声底抬升 (dB) | 语音段抬升 (dB) | 语前 SNR 变化 (dB) | 语后 SNR 变化 (dB) | 语后低频 / 语音频段抬升 (dB) |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `filtered_ns_off` | **+7.27** | **+6.58** | **+5.88** | +7.03 | -0.25 | +0.45 | +6.71 / +6.50 |
| `filtered_ns_on` | **+7.31** | **+10.05** | **+10.10** | +8.06 | +0.75 | **-1.99** | +9.94 / +10.11 |
| `raw_ns_on` | **+7.28** | **+9.73** | **+9.44** | +7.00 | -0.28 | **-2.73** | +9.76 / +9.71 |
| `prod_vox_ns_on` | -0.03 | -0.01 | 0.00 | +8.90 | +8.93 | +8.91 | -0.10 / 0.00 |

---

## 3. AGC 与 R6-WIND-V2 / R6-BREATH 的交互结论

1. **AGC 确实会在连续流与语后窗口把残余风噪重新抬高**：
   - 在 `filtered_ns_on` 中，AGC 开启后语后回落噪声从 `28.06`（`-61.35 dBFS`）飙升至 `89.28`（`-51.29 dBFS`），抬升 **`+10.05 dB`**（P50 噪声底 **`+10.10 dB`**），大于语音段本身的 `+8.06 dB` 增益，导致语后 SNR 净恶化 **`-1.99 dB`**。
   - 机制上，AGC 在语音段将自适应增益拉升约 `+8~10 dB`，语音结束后该增益保持在残余风噪上，使远端听到的背景风声响度几乎回退到未经 WebRTC NS 抑制的 pre-APM 残余水平（`-51.29 dBFS` vs pre-APM `-50.55 dBFS`）。
   - 低频段（`+9.94 dB`）与语音频段（`+10.11 dB`）被近乎等比例抬升，说明 AGC 是宽带整体抬高残余底噪，而非仅放大某一频点。
2. **NS=off（近似 RNNoise 模式）下的绝对响度回弹**：
   - 在 `filtered_ns_off` 中，AGC 将残余风噪抬升 `+6.58 dB ~ +7.27 dB`（语后解码 RMS 达到 `170.66`），在绝对听感响度上抵消了 `WindNoiseFilter` 大部分前置压制（`-8.20 dB`），仅保留约 `-3.3 dB` 净衰减（对比原始 `250.11`）。虽然相对 SNR 基本持平（`+0.45 dB`），但听众侧背景底噪显著变响。
3. **R6-WIND-V2 与 R6-BREATH 级联交互**：
   - 在持续稳态风噪下，`WindNoiseFilter`（R6-WIND-V2）已将 `strength` 拉满至 `1.0` 并把低频能量占比从 `0.8523` 压至 `0.4168`（低于 `BreathPopSuppressor.LOW_DOMINANCE_START = 0.52`），因此 `BreathPopSuppressor`（R6-BREATH）自然保持直通（`maxStrength = 0.0`），避免重复滤波伤及语音；两者在持续风噪下无负面叠加。
   - 对比 `filtered_ns_on_agc_on` 与 `raw_ns_on_agc_on`，前置 `WindNoiseFilter` 仍带来了 **`+1.95 dB`** 的语后解码 SNR 优势（`35.40 dB` vs `33.45 dB`），且避免了未滤波低频风噪误导 AGC 压低语音电平（语音 RMS `5254.48` vs `4682.43`）。
4. **VOX 与 AGC 的关键协同（以及 `voxEnabled = false` 的架构盲区）**：
   - 当 `voxEnabled = true` 且风噪未误触发 VOX 开门时，`PcmTransmitGate.silence(buffer)` 将非语音风噪帧彻底清零，AGC 在空闲期几乎不抬升底噪（`-0.01 dB ~ -0.03 dB`），同时正常给语音提供 `+8.90 dB` 增益。
   - **但当前生产代码 `RiderAudioEngine.kt:650` 将 `windNoiseFilter` 与 `breathPopSuppressor` 绑定在 `if (audioControls.voxEnabled)` 分支内**：一旦用户关闭 VOX（常开麦骑行），两级前级滤波被直接重置旁路，原始强风噪直入 WebRTC APM + AGC，语后 SNR 恶化达到全场最差的 `-2.73 dB`（`36.18 -> 33.45 dB`）。

---

## 4. 局限性与边界

- **合成信号局限**：本测试使用确定性低通噪声 + 谐波音节包络作为实验室代理，不等价于真实头盔风洞、头盔麦克风频响、蓝牙 HFP/SCO 窄带/宽带编码或道路骑行主观听感。
- **单机回环边界**：sender 与 receiver 运行于同一设备回环，不涉及真实扬声器-麦克风声学回声耦合（AEC 实际残差可能进一步影响 AGC 行为）。
- **WebRTC AGC 控制粒度**：当前绑定的 WebRTC Android SDK 通过 `MediaConstraints` 仅暴露 `googAutoGainControl` / `googAutoGainControl2` 布尔开关，无法在不改 native/SDK 配置的前提下直接调节 AGC2 最大数字增益上限（`max_gain_db`）或噪声门限。
- **运行环境**：本次实跑在本地已连接的 Android 16（API 36）真机上完成；若总控需统一在 API 36 模拟器基线复核，可直接执行第 2 节命令补跑。

---

## 5. 后续生产改动建议（供总控决策，本单未修改生产代码）

不建议直接关闭 WebRTC AGC（关闭会导致 VOX 模式下小声头盔麦语音偏轻约 `-8.9 dB`）。建议总控按优先级考虑以下后续派单：

1. **P1 — 解耦前级风噪/呼吸抑制与 `voxEnabled`**：评估在 `voxEnabled = false`（常开麦）时仍启用 `WindNoiseFilter` 与 `BreathPopSuppressor`（仅将 `voxVoiceEvidence` 与 `voxGate` 保持按 `voxEnabled` 控制），消除常开麦模式下风噪直通 AGC 带来的 `-2.73 dB` 语后 SNR 恶化。
2. **P2 — 约束 AGC 语后/常开麦噪声泵浦**：在需要常开麦或 RNNoise（`NS = off`）模式下，评估独立对比 `googAutoGainControl`（AGC1）与 `googAutoGainControl2`（AGC2）的抬噪特性，或研究在 APM 前后引入受风噪置信度约束的动态增益/底噪上限，并配合真实头盔道路听测验收。
