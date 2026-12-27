from __future__ import annotations

import argparse
import json
from pathlib import Path

from .corpus import generate_corpus
from .metrics import evaluate_wavs
from .rwth import RWTH_ARCHIVE_URL, download_rwth


def _write_report(report: dict[str, object], output: Path | None) -> None:
    rendered = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if output is None:
        print(rendered, end="")
        return
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(rendered, encoding="utf-8")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="MotoIntercom 可重复离线音频评测")
    subparsers = parser.add_subparsers(dest="command", required=True)

    generate = subparsers.add_parser("generate", help="生成确定性合成语料")
    generate.add_argument("--output", type=Path, default=Path("generated"))
    generate.add_argument("--duration", type=float, default=2.0)

    evaluate = subparsers.add_parser("evaluate", help="比较处理前后的 PCM16 WAV")
    evaluate.add_argument("--input", type=Path, required=True)
    evaluate.add_argument("--output-wav", type=Path, required=True)
    evaluate.add_argument("--report", type=Path)
    evaluate.add_argument("--noise-only", action="store_true")
    evaluate.add_argument("--vox-threshold-dbfs", type=float, default=-40.0)
    evaluate.add_argument("--vox-frame-ms", type=float, default=20.0)

    rwth = subparsers.add_parser("download-rwth", help="可选下载并校验 RWTH 风噪库")
    rwth.add_argument("--cache", type=Path, default=Path("cache/rwth"))
    rwth.add_argument("--sha256", required=True, help="调用方记录并确认的 64 位 SHA-256")
    rwth.add_argument("--url", default=RWTH_ARCHIVE_URL)
    rwth.add_argument("--accept-license", action="store_true")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    if args.command == "generate":
        manifest = generate_corpus(args.output, args.duration)
        print(f"generated {len(manifest['entries'])} WAV files in {args.output}")
        return 0
    if args.command == "evaluate":
        report = evaluate_wavs(
            args.input,
            args.output_wav,
            vox_threshold_dbfs=args.vox_threshold_dbfs,
            vox_frame_ms=args.vox_frame_ms,
            noise_only=args.noise_only,
        )
        _write_report(report, args.report)
        return 0
    archive = download_rwth(
        args.cache,
        args.sha256,
        accept_license=args.accept_license,
        url=args.url,
    )
    print(archive)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
