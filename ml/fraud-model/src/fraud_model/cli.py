"""``fraud-model train`` writes the hand-over artifacts; ``fraud-model check`` verifies them."""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from fraud_model.train import GateError, check, train

DEFAULT_DIR = Path(__file__).resolve().parents[4] / "services" / "fraud-service" / "models"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="fraud-model", description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for name, text in (
        ("train", "train, gate and write the model"),
        ("check", "verify the committed model"),
    ):
        command = commands.add_parser(name, help=text)
        command.add_argument(
            "--dir",
            type=Path,
            default=DEFAULT_DIR,
            help="model directory (default: fraud-service's models/)",
        )
    args = parser.parse_args(argv)
    if args.command == "train":
        try:
            metadata = train(args.dir)
        except GateError as error:
            for failure in error.failures:
                print(f"gate: {failure}", file=sys.stderr)
            return 1
        print(f"wrote {metadata['model_version']} to {args.dir}: {metadata['metrics']}")
        return 0
    failures = check(args.dir)
    for failure in failures:
        print(f"check: {failure}", file=sys.stderr)
    if not failures:
        print(f"{args.dir} passes: checksum, ONNX, quality gate and golden vectors")
    return 1 if failures else 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())
