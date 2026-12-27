# DISPATCH

仅由 Coordinator 维护。拆单前填写，批次收口后清空并重置为模板。

## 当前批次
- 批次目标：R6 降噪第二阶段：建立可信离线评测、优化本地低频风噪/阵风滤波、验证云端 RTC ANS 配置
- 集成基线：`main` @ `607c6af`
- 收口条件：各任务按 Allowlist 交卷、Diff 审核通过、受影响端全量验证；Beta 全量既有 SQLite 隔离问题单独记录；无真机凭据的场景如实标注
- 批次状态：阻塞（第一批已完成；`R6-VOX-V2` 因 Worker 额度中断保留半成品，待续派）

## 任务
| 任务ID | 分支 / Worktree | 验收标准 | Allowlist | Denylist | 锁定契约 | 必跑验证 | 依赖 | 状态 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R6-AUDIO-BENCH | codex/r6-audio-bench / ../r6-audio-bench | 见展开 | tools/audio-bench/**、docs/testing/audio-bench.md | 其余全部 | 不改 app/构建/版本；离线单测不联网 | `cd tools/audio-bench && python -m unittest discover -s tests -t .` | 无 | 已完成（c00c88c） |
| R6-CLOUD-ANS | codex/r6-cloud-ans / ../r6-cloud-ans | 见展开 | VolcGroupRtcMedia.kt、VolcGroupRtcAns*.kt、VolcGroupRtcAns*Test.kt、app/build.gradle.kts | 其余全部 | 不改场景/音频配置/协议/依赖；无密钥 | Android 主线与群组预览全量 + ANS 模式构建 | 无 | 已完成（df4f9f0） |
| R6-WIND-V2 | codex/r6-wind-v2 / ../r6-wind-v2 | 见展开 | Wind*.kt（main/test）、RiderAudioEngine.kt、WindNoiseFilterTest.kt | 其余全部（含 VoxGate.kt） | PCM/VOX 关闭直通/状态隔离/协议不变 | Android 主线与群组预览全量 + WindNoiseFilterTest | 无（合成基线） | 已完成（e6a778e） |
| R6-VOX-V2 | codex/r6-vox-v2 / ../r6-vox-v2 | 见展开 | Vox*.kt（main/test）、RiderAudioEngine.kt、WindNoiseFilter.kt（仅只读证据暴露） | 其余全部 | 保留无证据旧行为与 VOX 状态机契约 | Android 主线与群组预览全量 + VOX/Wind 专项 | R6-WIND-V2、R6-AUDIO-BENCH | 阻塞（Worker 额度，半成品保留待续派） |
| R6-BREATH | 待建 / 待建 | 呼吸/喷麦/瞬态气流专项处理，保护短促爆破音 | 待前序后细化 | 其余全部 | 不改帧格式/协议 | Android 全量 + 专项听感证据 | R6-VOX-V2 | 待依赖 |
| R6-AGC | 待建 / 待建 | 核对 AGC 与降噪协同，量化滤波后噪声回升 | 待前序后细化 | 其余全部 | 不削弱 AEC/AGC 既有契约 | Android 全量 + 端到端对照 | R6-BREATH | 待依赖 |
| R6-MOTONOISE | 待建 / 待建 | 骑行专项 RNNoise 数据与训练评估方案 | tools/moto-noise/**、docs/**（后续细化） | 其余全部 | 不提交音频数据/密钥/用户录音 | 离线训练/评测可复现 | R6-AUDIO-BENCH、R6-WIND-V2 | 规划中（P2） |

## 依赖与串行约束
- 依赖关系：第一批 `R6-AUDIO-BENCH`、`R6-CLOUD-ANS`、`R6-WIND-V2` 已完成；`R6-VOX-V2` 基于 `e6a778e` 执行中；其后依次 `R6-BREATH`、`R6-AGC`；`R6-MOTONOISE` 可在评测基线完成后另行并行准备。
- 并行前提：当前仅 `R6-VOX-V2` 写入 `RiderAudioEngine.kt`；`app/build.gradle.kts`、`WindNoiseFilter.kt` 等热点仍需单写或显式授权，Worker 不得擅自扩大范围。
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

后续依赖任务（`R6-BREATH`、`R6-AGC`、`R6-MOTONOISE`）在前序合并后由总控重新展开 Allowlist 与验收标准，当前不得动工。

## 批次收口清单
- [ ] 全部任务验收通过
- [ ] 跨端全量验证通过
- [ ] 合并到 `main`
- [ ] 更新 `PROGRESS.md`
- [ ] 清空本文件并开启新的 Coordinator 会话
