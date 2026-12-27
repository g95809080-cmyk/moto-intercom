# 骑行专项 RNNoise 数据与离线评测方案

`tools/moto-noise` 是 MotoIntercom 面向骑行场景的 RNNoise 离线数据准备与评测入口，衔接 `tools/audio-bench` 合成语料/指标口径与官方 `xiph/rnnoise` 训练流程。

## 能力与边界

- **离线工具链**：支持导入 `tools/audio-bench` 合成语料、本地干净语音/骑行噪声目录及本地 RWTH 风噪归档，按确定性种子、骑行工况（静止/怠速/城市/高速/阵风/头盔耳机）与 SNR 档位生成混合数据，按 `group_id` 分组切分 `train/val/test`，输出带 SHA-256 与许可元数据的 `manifest.json`，并可选导出 RNNoise 48 kHz 单声道 `s16le` 原始 PCM。
- **指标衔接**：沿用 `tools/audio-bench` 的 RMS、5 频段衰减、300–3400 Hz 语音保留/LSD 与 VOX 门限统计，并补充干净参考的 ΔSNR、ΔSI-SDR 与工况/SNR 聚合汇总。
- **安全与隐私红线**：离线单测不联网；真实数据导入要求显式 `--accept-license` 与许可元数据；外部音频、缓存、合成输出与模型权重全部被 `.gitignore` 排除，严禁提交到仓库；工具不读写应用私密数据、生产配置或密钥。

## 详细使用与训练门槛

完整命令、骑行数据采集矩阵、许可与隐私规范、RNNoise 训练衔接步骤以及进入 Beta 替换模型前的数据/离线/真机门槛，见 [`tools/moto-noise/README.md`](../../tools/moto-noise/README.md)。

## 离线验证命令

```powershell
cd tools/moto-noise
python -m unittest discover -s tests -t .
```
