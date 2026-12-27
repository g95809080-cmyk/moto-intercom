# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：R6 降噪第二阶段：建立可信离线评测、优化本地低频风噪/阵风滤波、验证云端 RTC ANS 配置
- 集成基线：`main` @ `607c6af`
- 收口条件：各任务按 Allowlist 交卷、Diff 审核通过、受影响端全量验证；Beta 全量既有 SQLite 隔离问题单独记录；无真机凭据的场景如实标注
- 批次状态：执行中（`R6-AUDIO-BENCH`、`R6-CLOUD-ANS`、`R6-WIND-V2`、`R6-VOX-V2`、`R6-BREATH`、`R6-MOTONOISE` 已完成；`R6-AGC` 执行中）

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R6-AUDIO-BENCH | codex/r6-audio-bench / ../r6-audio-bench | 见展开 | tools/audio-bench/**、docs/testing/audio-bench.md | 其余全部 | 不改 app/构建/版本；离线单测不联网 | `cd tools/audio-bench && python -m unittest discover -s tests -t .` | 无 | 已完成（c00c88c） |
| R6-CLOUD-ANS | codex/r6-cloud-ans / ../r6-cloud-ans | 见展开 | VolcGroupRtcMedia.kt、VolcGroupRtcAns*.kt、VolcGroupRtcAns*Test.kt、app/build.gradle.kts | 其余全部 | 不改场景/音频配置/协议/依赖；无密钥 | Android 主线与群组预览全量 + ANS 模式构建 | 无 | 已完成（df4f9f0） |
| R6-WIND-V2 | codex/r6-wind-v2 / ../r6-wind-v2 | 见展开 | Wind*.kt（main/test）、RiderAudioEngine.kt、WindNoiseFilterTest.kt | 其余全部（含 VoxGate.kt） | PCM/VOX 关闭直通/状态隔离/协议不变 | Android 主线与群组预览全量 + WindNoiseFilterTest | 无（合成基线） | 已完成（e6a778e） |
| R6-VOX-V2 | codex/r6-vox-v2 / ../r6-vox-v2 | 见展开 | Vox*.kt（main/test）、RiderAudioEngine.kt、WindNoiseFilter.kt（仅只读证据暴露） | 其余全部 | 保留无证据旧行为与 VOX 状态机契约 | Android 主线与群组预览全量 + VOX/Wind 专项 | R6-WIND-V2、R6-AUDIO-BENCH | 已完成（d4abfea） |
| R6-BREATH | codex/r6-breath / ../r6-breath | 见展开 | Breath*.kt（main/test）、WindNoiseFilter.kt、Vox*.kt、RiderAudioEngine.kt | 其余全部（含既有测试/Gradle/版本） | PCM/VOX 禁用直通/状态隔离/协议不变 | Android 主线与群组预览全量 + Breath/Wind/Vox 专项 | R6-VOX-V2 | 已完成（7b1be77） |
| R6-AGC | codex/r6-agc / ../r6-agc | 见展开 | Agc*.kt（androidTest 可新增）、NativeNoiseGainInstrumentationTest.kt（仅帮助函数复用）、docs/testing/agc-wind-report.md | 其余全部（含 app/src/main、Gradle、版本） | 不削弱 AEC/AGC 既有契约 | assembleDebugAndroidTest + API36 实跑 | R6-BREATH | 执行中 |
| R6-MOTONOISE | codex/r6-motonoise / ../r6-motonoise | 见展开 | tools/moto-noise/**、docs/testing/moto-noise.md | 其余全部 | 不提交音频数据/密钥/用户录音 | 离线单测可复现 | R6-AUDIO-BENCH | 已完成（05ce177） |

## 依赖与串行约束
- 依赖关系：`R6-AUDIO-BENCH` → `R6-WIND-V2` → `R6-VOX-V2` → `R6-BREATH` 已完成；`R6-MOTONOISE` 已完成；当前仅 `R6-AGC` 执行，等待设备回归与报告。
- 并行前提：`R6-AGC` 仅写 androidTest 新文件与报告，不得改动生产采集/AGC 代码；如发现需要生产修复，必须交卷说明并等待总控重新派单。
- 共享热点文件默认单写串行；`PROGRESS.md`、`DISPATCH.md`、`CONSTITUTION.md`、`version.properties` 严禁 Worker 修改。

## 派单展开
[TASK] R6-AUDIO-BENCH | 分支: codex/r6-audio-bench | 基线: 607c6af
目标：建立可重复的离线音频评测工具与真实风噪数据入口，为降噪迭代提供统一指标。
验收标准：
- 新增 `tools/audio-bench/`，生成确定性合成语料（70 Hz 轰鸣、普通/强阵风、低沉男声、混合语音、宽带语音、静音，覆盖 8/16/44.1/48 kHz PCM16），并评估输入/输出 WAV 的 RMS/频带衰减、语音保留、频谱畸变、VOX 误触发等指标。
- 提供可选的 RWTH Wind Noise Database 下载/校验脚本与本地 cache 忽略规则；外部音频、缓存、结果文件不提交到仓库；离线单测不联网，不依赖真实密钥或用户录音。
- README 用中文说明安装依赖、生成语料、导入真实 WAV、运行评测、指标定义和局限；能在本机实际跑通。
Allowlist：`tools/audio-bench/**`、`docs/testing/audio-bench.md`
Denylist：其余全部（含 `app/**`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端/第三方/密钥）
锁定契约：不修改应用源码、构建或发布配置；评测工具只读输入，除显式输出目录外不写文件；不上传音频/不提交个人录音。
必跑验证：`cd tools/audio-bench && python -m unittest discover -s tests -t .`；在允许网络时尽可能拉取真实风噪数据并记录实跑证据；若网络/许可不可用，如实标注但离线单测必须通过。

[TASK] R6-CLOUD-ANS | 分支: codex/r6-cloud-ans | 基线: 607c6af
目标：为群组云端 RTC 增加明确的 ANS 模式配置与可复核的 A/B 入口，验证 `VolcEngineRTC:3.60.108.100` 的 `setAnsMode` 能力。
验收标准：
- 核对该 SDK AAR/API 的真实签名与枚举值，不凭猜测调用；在创建 RTC 引擎后、开始采集前按配置设置 ANS 模式，失败处理符合 SDK 返回值语义且不静默启动。
- 支持通过 Gradle 属性（默认安全模式，允许 `DISABLE/LOW/MEDIUM/HIGH/AUTOMATIC`）为群组预览及群组预览 Release 构建选择 ANS 模式；非法值必须明确失败或在构建/运行时校验拒绝。
- 纯 JVM 单测覆盖模式映射、非法值/默认值；不修改音频场景、Profile、回声/双讲/采集流程，不新增依赖，不改版本号，不写密钥。
- 若缺真实 RTC 凭据/双机条件，不伪造云端听感结论，在交卷中标注待真机/云端 A/B。
Allowlist：`app/src/groupPreview/java/com/kuma/motointercom/group/cloud/VolcGroupRtcMedia.kt`、同目录新增 `VolcGroupRtcAns*.kt`、`app/src/testGroupPreview/java/com/kuma/motointercom/group/cloud/VolcGroupRtcAns*.kt`、`app/build.gradle.kts`
Denylist：其余全部（含 `version.properties`、`PROGRESS.md`、`DISPATCH.md`、`app/src/main/**`、`ios/**`、`tools/group-cloud/**`）
锁定契约：`AudioScenarioType.CHATROOM`、`AUDIO_PROFILE_HD_MONO`、`startAudioCapture`/`muteAudioCapture` 时序、AEC/AGC/远端静音处理、权限和协议不变；密钥/token 不落盘、不进日志。
必跑验证：群组预览 `testGroupPreviewUnitTest`、`testGroupPreviewReleaseUnitTest`、`lintGroupPreview`、`lintGroupPreviewRelease`、`assembleGroupPreview` 与 `-PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`；主线 `testDebugUnitTest`、`testBetaUnitTest`、`lintDebug`、`lintBeta`、`assembleDebug`、`assembleDebugAndroidTest`、`assembleBeta`（既有 Beta SQLite 隔离异常如实记录，不改测试环境绕过）；至少分别以默认和覆盖 ANS 模式完成一次构建证据。

[TASK] R6-WIND-V2 | 分支: codex/r6-wind-v2 | 基线: 607c6af
目标：用多特征风噪识别与分频自适应抑制替换单一低频占比高通，提升阵风/强风抑制并保护低沉男声，不改变 VOX 状态机与协议。
验收标准：
- 扩展风噪检测特征（至少包含低频/高频能量对比与周期性/谐波或频谱平稳度，具体模型自定），按风噪置信度进行自适应分频抑制；保持因果、同帧处理、无逐帧对象分配。
- 相对于基线 607c6af 至少达到：70 Hz 稳态衰减 ≥16 dB（8/16/44.1/48 kHz）；110 Hz 低男声保留 ≥95% 且正常开麦；190/380 Hz 混合语音保留不低于基线 86.6%/98.0%；普通阵风 RMS 保留 ≤45% 且校准 VOX 不误开；强阵风 RMS 保留 ≤40% 且滤波后 VOX 误开帧数少于基线（若仍无法消除误开，明确记录边界，不修改断言掩盖）。
- VOX 关闭时保持逐字节直通；静音、低强度、VOX 关门、旁路、线程/revision 变化的状态隔离与有效 PCM 窗口边界不变；保留现有测试并不得削弱语音保护阈值。
Allowlist：`app/src/main/java/com/kuma/motointercom/Wind*.kt`（可新增）、`app/src/main/java/com/kuma/motointercom/RiderAudioEngine.kt`、`app/src/test/java/com/kuma/motointercom/Wind*.kt`（可新增/修改）
Denylist：其余全部（含 `VoxGate.kt`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、依赖）
锁定契约：PCM16/采样率/声道游标、VOX 参数和状态机、RNNoise 开关/重置、AEC/AGC、线程所有权、共享数据类与跨端协议不变。
必跑验证：主线全量 `testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta`；群组预览全量 `testGroupPreviewUnitTest testGroupPreviewReleaseUnitTest lintGroupPreview lintGroupPreviewRelease assembleGroupPreview` 与 `-PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`；`WindNoiseFilterTest` 定向实跑并输出量化对照。

[TASK] R6-VOX-V2 | 分支: codex/r6-vox-v2 | 基线: e6a778e
目标：引入轻量多频带/周期性人声证据参与 VOX 开麦判断，降低强阵风误开麦，同时保护低沉男声、短促语音与原有开麦延迟。
验收标准：
- 在 `RiderAudioEngine` 采集链路增加无逐帧对象分配的语音证据提取（至少包含频带能量占比、过零率/频谱平稳度或周期性中的两项），传给 `VoxGate`；保留 `VoxGate.update(level, now)` 无证据旧行为与现有全部 `VoxGateTest` 语义。
- 同一强阵风夹具下，滤波后 VOX 误开帧数相对当前 V2 的 114 帧至少下降 80%（目标 ≤23，争取 0）；普通阵风保持不误开；110 Hz 谐波低男声、宽带语音和正常短促语音保持原有 `ATTACK_MS` 内开麦，不增加整帧延迟。
- 不允许用降低灵敏度、整段静音、吞字或改弱断言的方式达标；证据不足时必须回退旧电平判断。VOX 禁用 BYPASS/`trackVolume=1`、静音与门控、线程/revision 隔离、RNNoise 顺序及协议不变；不得引入逐帧对象分配。
Allowlist：`app/src/main/java/com/kuma/motointercom/Vox*.kt`（可新增）、`app/src/test/java/com/kuma/motointercom/Vox*.kt`（可新增/修改）、`app/src/main/java/com/kuma/motointercom/RiderAudioEngine.kt`、`app/src/main/java/com/kuma/motointercom/WindNoiseFilter.kt`（仅如需暴露只读证据，不得改变现有滤波量化结果）
Denylist：其余全部（含 `WindNoiseFilterTest.kt`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、依赖）
锁定契约：PCM/VOX 关闭直通、`VoxGate.Decision` 既有字段与状态机、校准/噪声底/迟滞/灵敏度语义、RNNoise 开关/重置、AEC/AGC、协议不变；无证据调用保持原行为。
必跑验证：`VoxGateTest` 与新增 VOX 定向测试、`WindNoiseFilterTest` 定向（确认滤波无回归）；主线全量 `testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta`；群组预览全量 `testGroupPreviewUnitTest testGroupPreviewReleaseUnitTest lintGroupPreview lintGroupPreviewRelease assembleGroupPreview` 与 `-PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`；既有 Beta SQLite 隔离异常如实记录，不绕过、不改环境。总控另跑 API36 模拟器音频集成回归。

[TASK] R6-BREATH | 分支: codex/r6-breath | 基线: d4abfea
目标：增加呼吸/喷麦/瞬态低频气流的专项抑制，保护短促爆破音和正常语音。
验收标准：
- 在采集链路增加短时低频非谐波爆发（呼吸/喷麦）识别与平滑抑制，攻击快、恢复平滑，不增加整帧延迟、无逐帧对象分配；检测证据不足时回退不处理。
- 合成夹具量化：80–120 ms 呼吸样低频爆发 RMS 衰减 ≥6 dB；20–40 ms 喷麦瞬态峰值/RMS 明确下降；110 Hz 低男声、宽带语音和短促爆破音/混合辅音保留，语音衰减 ≤1 dB 且 VOX 开麦帧不后移、不被误抑。
- VOX 禁用保持逐字节直通；VOX 状态机/无证据旧行为、风噪滤波既有指标与状态隔离、RNNoise 顺序、PCM 窗口边界和跨端协议不变；不得改弱既有测试或在证据不足时阻断语音。
Allowlist：`app/src/main/java/com/kuma/motointercom/Breath*.kt`（可新增）、`app/src/test/java/com/kuma/motointercom/Breath*.kt`（可新增）、`app/src/main/java/com/kuma/motointercom/WindNoiseFilter.kt`、`app/src/main/java/com/kuma/motointercom/Vox*.kt`、`app/src/main/java/com/kuma/motointercom/RiderAudioEngine.kt`
Denylist：其余全部（含既有 `WindNoiseFilterTest.kt`/`VoxGateTest.kt`/`VoxVoiceEvidenceTest.kt` 的直接修改、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、依赖）
锁定契约：PCM16/采样率/声道游标、VOX 禁用直通、VOX 门限/迟滞/灵敏度、风噪 V2 量化基线、RNNoise 顺序、AEC/AGC、线程所有权和协议不变。
必跑验证：新增 Breath 专测 + `WindNoiseFilterTest`/`VoxGateTest`/`VoxVoiceEvidenceTest` 定向；主线全量 `testDebugUnitTest testBetaUnitTest lintDebug lintBeta assembleDebug assembleDebugAndroidTest assembleBeta`；群组预览全量 `testGroupPreviewUnitTest testGroupPreviewReleaseUnitTest lintGroupPreview lintGroupPreviewRelease assembleGroupPreview` 与 `-PtestBuildType=groupPreview :app:assembleGroupPreviewAndroidTest`；既有 Beta SQLite 隔离异常如实记录，不绕过、不改环境。总控另跑 API36 模拟器回归。

[TASK] R6-MOTONOISE | 分支: codex/r6-motonoise | 基线: d4abfea
目标：建立骑行专项 RNNoise 的数据准备、混合切分与离线评测工具/方案，不提交音频、用户录音或模型权重。
验收标准：
- 新增 `tools/moto-noise/`：Python 3.12 离线工具，支持可选的干净语音/风噪/RWTH 输入清单、确定性 SNR 档位与骑行工况混合、训练/验证/测试切分、manifest（含 SHA-256 和许可元数据）、与 RNNoise 官方训练/评测流程的衔接说明；不提交外部音频、缓存、合成输出或模型权重。
- 不依赖网络即可运行离线单测；真实数据路径需显式参数、许可确认与缓存忽略规则；不读写应用私密数据、生产配置或密钥。
- README 用中文说明数据采集矩阵（静止/怠速/城市/高速/阵风/头盔耳机差异）、许可隐私、与 `tools/audio-bench` 的指标衔接、局限和后续训练门槛；能在本机实际跑通。
Allowlist：`tools/moto-noise/**`、`docs/testing/moto-noise.md`
Denylist：其余全部（含 `app/**`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、第三方模型/密钥）
锁定契约：不修改应用源码/构建/发布配置；不提交音频或个人信息；工具只写显式输出/缓存目录。
必跑验证：`cd tools/moto-noise && python -m unittest discover -s tests -t .`；用 `tools/audio-bench` 合成语料或本地已下载 RWTH 归档实跑一次并记录证据，缺失数据/网络时如实说明但离线单测必须通过。

[TASK] R6-AGC | 分支: codex/r6-agc | 基线: 05ce177
目标：建立可复用的 AGC 与降噪协同诊断，量化 WebRTC AGC 是否会把风噪/呼吸抑制后的残余噪声重新抬高，判断是否需要后续生产修复。
验收标准：
- 基于现有 `NativeNoiseGainInstrumentationTest`/`SyntheticAudioSource` 等工具，在 `androidTest` 新增确定性合成测试：同一风噪+语音输入分别经过关闭/开启 WebRTC AGC（在可行范围内控制变量）与本机采集链路，记录处理前后 RMS/SNR/噪声底或频谱代理指标，输出可复核数值；不依赖真实公网、密钥、网络或真人录音。
- 输出 `docs/testing/agc-wind-report.md`，说明测量方法、AGC 对残余风噪的影响、与 `R6-WIND-V2`/`R6-BREATH` 的交互结论、局限和是否需要后续生产改动；不得伪造实测，测试在无设备时可编译但最终由总控在 API36 模拟器补跑并记录。
- 不改生产 `app/src/main/**` 代码、构建、版本、协议或既有断言；若测试环境无法支持 AGC 变量隔离，必须如实说明并保留可复现结论，不通过降低断言或跳过测试让门禁变绿。
Allowlist：`app/src/androidTest/java/com/kuma/motointercom/Agc*.kt`（可新增）、`app/src/androidTest/java/com/kuma/motointercom/NativeNoiseGainInstrumentationTest.kt`（仅提取复用帮助函数时）、`docs/testing/agc-wind-report.md`
Denylist：其余全部（含 `app/src/main/**`、`app/src/test/**`、Gradle、`version.properties`、`PROGRESS.md`、`DISPATCH.md`、云端、iOS、依赖）
锁定契约：不改变 AEC/AGC/NS、采集时序、协议和既有测试语义；不输出密钥、设备标识或个人音频。
必跑验证：`.\gradlew.bat --no-daemon assembleDebugAndroidTest`；API36 模拟器可运行时实跑新测试并保存输出证据；若设备不可用则交卷说明，由总控补跑。

后续任务（如需生产修复）在前序验收后由总控重新展开 Allowlist 与验收标准，当前不得动工。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
