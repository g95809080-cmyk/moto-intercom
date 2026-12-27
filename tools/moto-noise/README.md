# MotoNoise：骑行专项 RNNoise 数据准备与离线评测

`tools/moto-noise` 是面向摩托车头盔对讲场景的离线数据流水线，负责把干净语音、骑行风噪/引擎噪和可选的 RWTH 风噪库，按确定性 SNR 档位与骑行工况混合、按说话人/录次分组切分 `train/val/test`、生成带 SHA-256 与许可元数据的 `manifest.json`，并衔接 RNNoise 官方训练与 `tools/audio-bench` 指标体系。

本工具完全离线运行（不上传音频、不读取应用私密数据或密钥），也不把外部音频、合成输出、缓存或模型权重提交进 Git。

## 快速开始

需要 Python 3.12 与 NumPy（与 `tools/audio-bench` 相同依赖）：

```powershell
cd tools/moto-noise
python -m pip install -r requirements.txt
python -m unittest discover -s tests -t .
```

### 1. 用合成语料 + 本地 RWTH 归档快速跑通

先用 `tools/audio-bench` 生成合成语料（或直接指向已有本地目录），再建立清单并构建数据集：

```powershell
# 1) 生成输入清单（导入真实 RWTH 归档时必须显式确认 --accept-license）
python -m moto_noise.cli catalog `
  --output cache/catalog.json `
  --audio-bench-dir ../audio-bench/generated `
  --audio-bench-rate 48000 `
  --rwth-archive ../audio-bench/cache/rwth/wind_noise_database.zip `
  --accept-license `
  --cache cache

# 2) 按骑行工况与 SNR 档位混合并切分 train/val/test，同时导出 RNNoise 48kHz s16le PCM
python -m moto_noise.cli build `
  --catalog cache/catalog.json `
  --output datasets/smoke `
  --clip-seconds 2.0 `
  --export-rnnoise-pcm

# 3) 校验 manifest 中所有 WAV/PCM 的 SHA-256 与许可元数据
python -m moto_noise.cli verify --manifest datasets/smoke/manifest.json

# 4) 对照降噪输出 WAV 目录跑离线评测（可先拿 datasets/smoke/noisy/test 作为直通基线）
python -m moto_noise.cli evaluate `
  --manifest datasets/smoke/manifest.json `
  --denoised-dir datasets/smoke/noisy/test `
  --split test `
  --report results/passthrough.json `
  --markdown results/passthrough.md
```

导入本地真实干净语音或骑行噪声目录时，必须显式传入 `--accept-license` 及 `--speech-license` / `--noise-license`：

```powershell
python -m moto_noise.cli catalog `
  --output cache/real_catalog.json `
  --speech-dir D:/datasets/clean_speech_48k `
  --speech-license "CC-BY-4.0" `
  --noise-dir D:/datasets/moto_wind_48k `
  --noise-license "Internal-Consent-Signed" `
  --noise-condition highway `
  --helmet-mic-profile fullface_wired_patch `
  --accept-license
```

## 骑行数据采集矩阵

后续采集真实骑行噪声与头盔语音时，按以下 6 类维度覆盖，避免模型只记住单一车速或单一头盔：

| 工况 / 维度 | 典型速度与声学特征 | 默认混合 SNR 档位 (dB) | 采集要点 |
| --- | --- | --- | --- |
| `stationary`（静止） | 0 km/h，环境底噪/路边车流 | `15, 20` | 检验降噪是否引入静音抽吸、底噪起伏或吞句首 |
| `idle`（怠速） | 发动机 60–150 Hz 周期轰鸣与谐波 | `10, 15` | 覆盖单缸/双缸/四缸与踏板，区分 110 Hz 低沉男声 |
| `city`（城市巡航） | 30–60 km/h，风噪 + 胎噪 + 交通瞬态 | `0, 5, 10` | 覆盖加减速、鸣笛、过减速带与红绿灯启停 |
| `highway`（高速巡航） | 80–120 km/h，强宽带风噪 + 持续低频湍流 | `-5, 0, 5` | 重点覆盖长时间持续风压下的语音可懂度与清晰度 |
| `gust`（阵风/横风） | 瞬态低频风压骤升、侧风/大车尾流 | `-10, -5, 0` | 本工具支持确定性阵风包络调制；实采需录开镜/转头瞬间 |
| `helmet_mic`（头盔与耳机差异） | 全盔/揭面盔/3/4 盔 + 软贴麦/硬杆麦/蓝牙 HFP | `-5, 0, 5` | 记录 `helmet_mic_profile`，覆盖不同风道、海绵套与嘴距 |

说明：`build` 按资产的 `group_id`（如说话人目录或录次目录）做哈希分组切分 `train/val/test`，防止同一说话人或同一段风噪同时出现在训练与测试集；当可用分组数少于 3（例如合成冒烟测试）时，工具会显式在 `manifest.json` 中写入 `group_leakage_warning` 标记。

## 许可与隐私红线

- **严禁提交音频与权重**：`.gitignore` 默认排除 `cache/`、`datasets/`、`outputs/`、`results/`、`rnnoise_pcm/`、`weights/` 及所有 `.wav/.pcm/.f32/.bin/.pth/.zip/.json`，严禁 `git add -f`。
- **显式许可确认**：导入本地真实音频或 RWTH 归档必须同时提供 `--accept-license` 与许可标识；RWTH Aachen IKS 风噪库需先阅读[官方数据页](https://www.iks.rwth-aachen.de/en/research/tools-downloads/databases/wind-noise-database/)及压缩包内 `license.txt` 确认是否允许商业/分发用途。
- **采集隐私脱敏**：自采语音须获得录音人书面知情同意，目录名与 `group_id` 仅使用匿名编号（如 `spk_001`），不记录真实姓名、车牌、定位轨迹或敏感对话内容。
- **隔离原则**：工具只读显式传入的音频路径，只写 `--output` / `--cache` / `--report` 指定目录，不访问应用私密数据、生产配置或密钥。

## 与 RNNoise 官方训练/评测流程衔接

MotoIntercom Beta 端 RNNoise 运行在 **48 kHz 单声道 PCM16、每帧 480 samples（10 ms）**（见 `docs/testing/rnnoise-beta.md`）。开启 `--export-rnnoise-pcm` 后，本工具会在 `rnnoise_pcm/<split>/` 导出官方 `xiph/rnnoise` 所需的原始 `s16le` 单声道 PCM：

1. **特征提取（`xiph/rnnoise`）**：在训练机编译官方 `dump_features`，输入 `rnnoise_pcm/train/speech.pcm` 与 `rnnoise_pcm/train/noise.pcm` 生成 `.f32` 特征文件（可额外混入干净语音+混响增强）。
2. **模型训练**：使用官方 `torch/rnnoise/train_rnnoise.py` 训练权重，按 `rnnoise_pcm/val/` 监控验证损失。
3. **导出与离线推理**：用官方 `dump_rnnoise_weights.py` 导出 C 权重或 `weights_blob.bin`，再用 `rnnoise_demo` 对 `datasets/<run>/noisy/test/*.wav` 批量转换（48 kHz s16le raw PCM 进出）得到 `denoised_test/<clip_id>.wav`。
4. **量化对比**：运行 `moto_noise.cli evaluate` 对比官方基线模型与骑行微调模型在各工况/SNR 档位下的指标差异。

## 与 `tools/audio-bench` 指标衔接

`moto_noise/metrics.py` 沿用与 `tools/audio-bench` 完全一致的工程代理口径，方便横跨单文件滤波器和模型评测做对照：

- **共享口径**：整体 `rms.attenuation_db`、5 个频段（`0_120` / `120_300` / `300_1000` / `1000_4000` / `4000_nyquist` Hz）衰减与保留、`300-3400 Hz` 语音频带保留率与归一化对数谱畸变（LSD）、以及默认 20 ms / -40 dBFS 的 VOX 触发与纯噪声误触发帧统计。
- **混合参考扩展**：针对带干净语音参考的混合集，额外输出 `input_snr_db` / `output_snr_db` / `snr_improvement_db`（ΔSNR）、`si_sdr_improvement_db`（ΔSI-SDR）以及降噪结果相对干净参考的 `speech_band_lsd_vs_clean_db`，并按工况与 SNR 档位聚合。

## 局限与后续训练门槛

- **采样率带宽局限**：RWTH 风噪库原生为 16 kHz（有效带宽 ≤ 8 kHz），重采样到 48 kHz 仅用于打通流程与低频风噪测试，高频（8–24 kHz）无真实能量；正式训练骑行模型必须使用原生 48 kHz 录制的骑行风噪与干净语音。
- **合成语料局限**：`tools/audio-bench` 合成语料仅用于离线单测与冒烟验证，不可用于训练生产模型。
- **指标局限**：ΔSNR、SI-SDR、LSD 与简单 VOX 门限是离线回归代理，不能替代真实人耳听感、头盔佩戴延迟、句首截断检查、蓝牙 SCO 兼容或道路实测。
- **后续训练与准入门槛（建议）**：
  - 数据门槛：至少 ≥ 20 小时原生 48 kHz 干净中文/多说话人语音（≥ 50 说话人、组间不泄漏）+ ≥ 5 小时原生 48 kHz 真实头盔骑行噪声（覆盖全部 6 类工况与至少 3 种头盔/麦克风形态），且许可满足分发要求。
  - 离线准入：在固定 `test` 集上，相较官方 RNNoise 基线，`highway` / `gust` 工况 ΔSI-SDR 与低频（0–300 Hz）衰减有稳定提升，`stationary` / `idle` 语音频带 LSD 不劣化，纯噪声 VOX 误触发率不上升。
  - 真机准入：进入 Beta 替换权重前，必须补齐 Android 真机延迟/CPU/温升统计、双机对讲盲听与实际道路试听，严禁以离线指标替代真机验收。
