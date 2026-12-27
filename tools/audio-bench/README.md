# MotoIntercom 离线音频评测

这个小工具用同一批可重复的合成声音，量化降噪前后发生了什么。它不上传音频、不依赖服务端，也不会把缓存和结果放进 Git。适合比较风噪滤波参数，但不能替代耳听、道路或双机验收。

## 快速开始

需要 Python 3.12 和 NumPy：

```powershell
cd tools/audio-bench
python -m pip install -r requirements.txt
python -m audio_bench.cli generate --output generated
```

命令会生成 28 个单声道 PCM16 WAV：7 种场景分别覆盖 8、16、44.1、48 kHz。场景包括 70 Hz 轰鸣、普通/强阵风、110 Hz 低沉男声、190/380 Hz 混合语音、宽带语音和静音。随机数种子、生成参数和每个 WAV 的 SHA-256 都写在 `generated/manifest.json`，重复运行字节一致。

把待测滤波器的输出放在任意本地目录，然后比较同采样率、同采样数的输入输出：

```powershell
python -m audio_bench.cli evaluate `
  --input generated/gust_strong_16000hz.wav `
  --output-wav C:/temp/filtered.wav `
  --noise-only `
  --report results/gust-strong.json
```

外部 WAV 必须是未压缩 PCM16；多声道会在内存中等权下混为单声道。工具只读输入文件，仅向 `--output`、`--report` 或 `--cache` 指定位置写文件。

## 指标怎么读

- `rms.attenuation_db`：整体 RMS 衰减，正数表示输出更小；`retention_ratio` 是输出/输入 RMS。
- `bands_hz`：0–120、120–300、300–1000、1000–4000、4000 Hz–奈奎斯特频率的能量保留和衰减。低频风噪主要看前两段。
- `speech_band_retention_ratio`：300–3400 Hz RMS 保留率。它是语音频带代理，不等于可懂度。
- `speech_band_log_spectral_distortion_db`：去除整体增益后，300–3400 Hz 归一化幅度谱的 RMS 对数差；越小表示谱形变化越少。
- `vox`：默认按 20 ms 帧、-40 dBFS 门限统计触发帧。传入 `--noise-only` 后，输出触发帧计为 `false_trigger_frames`。可用 `--vox-threshold-dbfs` 和 `--vox-frame-ms` 对齐实际策略。

输入为绝对静音时，dB 计算使用极小下限，保证 JSON 数值有限。频带指标和简单 VOX 门限是稳定、透明的工程代理，不建模听觉掩蔽、相位感知、真实 VOX 状态机、PESQ/STOI 或设备链路增益。

## 导入真实风噪 WAV

任意合法 PCM16 WAV 都能直接传给 `evaluate`。真实录音、个人录音、生成语料、报告和下载缓存均被 `.gitignore` 排除，不要用 `git add -f` 提交。

RWTH Aachen IKS 提供 16 kHz 室内与室外风噪数据库。下载属于可选联网步骤；先阅读[数据页](https://www.iks.rwth-aachen.de/en/research/tools-downloads/databases/wind-noise-database/)及压缩包内许可，再明确接受并提供自己核对过的 SHA-256：

```powershell
python -m audio_bench.cli download-rwth `
  --accept-license `
  --sha256 <64位SHA-256> `
  --cache cache/rwth
```

下载器先写临时文件，校验失败就删除，校验通过才原子发布为 `cache/rwth/wind_noise_database.zip`。仓库不把远端文件哈希当作永久不变的信任根；官网更新归档时，应通过可信渠道重新核对并在本机传入新哈希。下载器不会自动解压，避免未知归档覆盖本地文件。

## 测试

测试全部离线，网络调用使用内存替身：

```powershell
python -m unittest discover -s tests -t .
```
