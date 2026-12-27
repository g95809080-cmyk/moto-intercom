from __future__ import annotations

import argparse
import json
from pathlib import Path

from .inventory import (
    AudioAsset,
    RWTH_DEFAULT_LICENSE,
    import_audio_bench_corpus,
    import_rwth_archive,
    load_catalog,
    save_catalog,
    scan_wav_directory,
)
from .metrics import evaluate_dataset_split, render_markdown_summary
from .mixer import DEFAULT_SEED, build_dataset, verify_manifest
from .wav_io import DEFAULT_RNNOISE_SAMPLE_RATE


def _parse_floats(raw: str | None) -> tuple[float, ...] | None:
    if raw is None or not raw.strip():
        return None
    return tuple(float(item.strip()) for item in raw.split(",") if item.strip())


def _parse_ratios(raw: str) -> tuple[float, float, float]:
    parts = [float(item.strip()) for item in raw.split(",")]
    if len(parts) != 3:
        raise ValueError("--split-ratios must have 3 comma-separated numbers (train,val,test)")
    return (parts[0], parts[1], parts[2])


def _write_json(payload: dict[str, object], output: Path | None) -> None:
    rendered = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    if output is None:
        print(rendered, end="")
        return
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(rendered, encoding="utf-8")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="MotoIntercom 骑行专项 RNNoise 数据准备、混合切分与离线评测工具"
    )
    subparsers = parser.add_subparsers(dest="command", required=True)

    catalog_cmd = subparsers.add_parser("catalog", help="扫描并生成带 SHA-256 与许可元数据的输入清单")
    catalog_cmd.add_argument("--output", type=Path, required=True, help="输出 catalog.json 路径")
    catalog_cmd.add_argument("--audio-bench-dir", type=Path, help="tools/audio-bench 生成目录（含 manifest.json）")
    catalog_cmd.add_argument("--audio-bench-rate", type=int, help="可选：只导入指定采样率的 audio-bench 样本")
    catalog_cmd.add_argument("--speech-dir", type=Path, help="本地干净语音 WAV 目录（需配合 --accept-license 与 --speech-license）")
    catalog_cmd.add_argument("--speech-source", default="local_clean_speech")
    catalog_cmd.add_argument("--speech-license", default="")
    catalog_cmd.add_argument("--noise-dir", type=Path, help="本地骑行风噪/引擎噪 WAV 目录（需配合 --accept-license 与 --noise-license）")
    catalog_cmd.add_argument("--noise-source", default="local_riding_noise")
    catalog_cmd.add_argument("--noise-license", default="")
    catalog_cmd.add_argument("--noise-condition", default="unspecified")
    catalog_cmd.add_argument("--helmet-mic-profile", default="unspecified")
    catalog_cmd.add_argument("--rwth-archive", type=Path, help="本地已下载的 RWTH wind_noise_database.zip 路径")
    catalog_cmd.add_argument("--rwth-sha256", help="可选：校验本地 RWTH 归档的 64 位 SHA-256")
    catalog_cmd.add_argument("--rwth-license", default=RWTH_DEFAULT_LICENSE)
    catalog_cmd.add_argument("--cache", type=Path, default=Path("cache"), help="RWTH 解压缓存目录")
    catalog_cmd.add_argument("--accept-license", action="store_true", help="显式确认已审阅真实音频来源许可与隐私要求")

    build_cmd = subparsers.add_parser("build", help="按骑行工况与 SNR 档位确定性混合并切分 train/val/test")
    build_cmd.add_argument("--catalog", type=Path, required=True, help="catalog.json 路径")
    build_cmd.add_argument("--output", type=Path, required=True, help="输出数据集目录")
    build_cmd.add_argument("--seed", type=int, default=DEFAULT_SEED)
    build_cmd.add_argument("--sample-rate", type=int, default=DEFAULT_RNNOISE_SAMPLE_RATE)
    build_cmd.add_argument("--clip-seconds", type=float, default=2.0)
    build_cmd.add_argument("--split-ratios", default="0.8,0.1,0.1")
    build_cmd.add_argument("--snr-db", help="可选：覆盖默认工况 SNR 档位，例如 -5,0,5,10")
    build_cmd.add_argument("--max-clips-per-split", type=int, help="可选：限制每个 split 最大混合样本数")
    build_cmd.add_argument("--no-noise-only", action="store_true", help="不在 val/test 中附加纯噪声样本")
    build_cmd.add_argument("--export-rnnoise-pcm", action="store_true", help="同步导出 RNNoise dump_features 所需的 48kHz s16le 原始 PCM")

    verify_cmd = subparsers.add_parser("verify", help="校验 manifest.json 中所有文件的 SHA-256 与许可元数据")
    verify_cmd.add_argument("--manifest", type=Path, required=True)

    eval_cmd = subparsers.add_parser("evaluate", help="对照 manifest 与降噪输出 WAV 目录计算离线指标")
    eval_cmd.add_argument("--manifest", type=Path, required=True)
    eval_cmd.add_argument("--denoised-dir", type=Path, required=True)
    eval_cmd.add_argument("--split", default="test", choices=("train", "val", "test"))
    eval_cmd.add_argument("--report", type=Path, help="输出 JSON 报告路径")
    eval_cmd.add_argument("--markdown", type=Path, help="可选：输出 Markdown 汇总表路径")
    eval_cmd.add_argument("--vox-threshold-dbfs", type=float, default=-40.0)
    eval_cmd.add_argument("--vox-frame-ms", type=float, default=20.0)
    return parser


def _normalize_negative_option_values(argv: list[str] | None) -> list[str] | None:
    if argv is None:
        return None
    normalized: list[str] = []
    idx = 0
    while idx < len(argv):
        token = argv[idx]
        if token in ("--snr-db", "--vox-threshold-dbfs") and idx + 1 < len(argv):
            nxt = argv[idx + 1]
            if nxt.startswith("-"):
                normalized.append(f"{token}={nxt}")
                idx += 2
                continue
        normalized.append(token)
        idx += 1
    return normalized


def main(argv: list[str] | None = None) -> int:
    import sys

    raw_argv = sys.argv[1:] if argv is None else argv
    args = build_parser().parse_args(_normalize_negative_option_values(raw_argv))

    if args.command == "catalog":
        assets: list[AudioAsset] = []
        archives: list[dict[str, object]] = []
        if args.audio_bench_dir is not None:
            assets.extend(
                import_audio_bench_corpus(
                    args.audio_bench_dir,
                    sample_rate_filter=args.audio_bench_rate,
                )
            )
        if args.speech_dir is not None:
            assets.extend(
                scan_wav_directory(
                    args.speech_dir,
                    role="speech",
                    source=args.speech_source,
                    license_name=args.speech_license,
                    accept_license=args.accept_license,
                )
            )
        if args.noise_dir is not None:
            assets.extend(
                scan_wav_directory(
                    args.noise_dir,
                    role="noise",
                    source=args.noise_source,
                    license_name=args.noise_license,
                    accept_license=args.accept_license,
                    default_condition=args.noise_condition,
                    helmet_mic_profile=args.helmet_mic_profile,
                )
            )
        if args.rwth_archive is not None:
            archive_meta, rwth_assets = import_rwth_archive(
                args.rwth_archive,
                cache_dir=args.cache,
                accept_license=args.accept_license,
                expected_sha256=args.rwth_sha256,
                license_name=args.rwth_license,
            )
            archives.append(archive_meta)
            assets.extend(rwth_assets)

        if not assets:
            raise ValueError("no input sources specified or no valid WAV assets discovered")
        payload = save_catalog(args.output, assets, archives=archives)
        print(
            f"cataloged {payload['summary']['total_assets']} assets "
            f"(speech={payload['summary']['speech_assets']}, noise={payload['summary']['noise_assets']}) -> {args.output}"
        )
        return 0

    if args.command == "build":
        catalog = load_catalog(args.catalog)
        manifest = build_dataset(
            catalog,
            args.output,
            seed=args.seed,
            target_sample_rate=args.sample_rate,
            clip_seconds=args.clip_seconds,
            split_ratios=_parse_ratios(args.split_ratios),
            snr_overrides_db=_parse_floats(args.snr_db),
            max_clips_per_split=args.max_clips_per_split,
            include_noise_only=not args.no_noise_only,
            export_rnnoise_pcm=args.export_rnnoise_pcm,
        )
        print(
            f"built {manifest['summary']['total_clips']} clips in {args.output} "
            f"(splits={manifest['summary']['splits']})"
        )
        return 0

    if args.command == "verify":
        result = verify_manifest(args.manifest)
        _write_json(result, None)
        return 0 if result["valid"] else 1

    report = evaluate_dataset_split(
        args.manifest,
        args.denoised_dir,
        split=args.split,
        vox_threshold_dbfs=args.vox_threshold_dbfs,
        vox_frame_ms=args.vox_frame_ms,
    )
    _write_json(report, args.report)
    if args.markdown is not None:
        args.markdown.parent.mkdir(parents=True, exist_ok=True)
        args.markdown.write_text(render_markdown_summary(report), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
