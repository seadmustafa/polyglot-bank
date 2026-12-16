"""``fraud-model train`` writes the hand-over artifacts; ``fraud-model check`` verifies them."""

from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

from fraud_model.train import GateError, check, train

# The repository root. Model directories given on the command line must resolve inside it, so a
# careless or machine-generated ``--dir`` cannot make training write (or ``check`` read) anywhere
# else on the machine.
WORKSPACE = Path(__file__).resolve().parents[4]
DEFAULT_DIR = WORKSPACE / "services" / "fraud-service" / "models"


class OutsideWorkspaceError(ValueError):
    """A model directory that resolves outside the workspace."""


def confine(requested: str | os.PathLike[str], workspace: Path | None = None) -> Path:
    """Resolve ``requested`` (relative to the current directory) and refuse anything outside
    the workspace, including a path that escapes it through ``..`` or a symlink."""
    root = os.path.realpath(WORKSPACE if workspace is None else workspace)
    candidate = os.path.realpath(os.fspath(requested))
    if os.path.commonpath([root, candidate]) != root:
        raise OutsideWorkspaceError(f"{requested} is outside {root}")
    return Path(candidate)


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
            default=str(DEFAULT_DIR),
            help="model directory inside the repository (default: fraud-service's models/)",
        )
    args = parser.parse_args(argv)
    try:
        model_dir = confine(args.dir)
    except OutsideWorkspaceError as error:
        print(f"fraud-model: {error}", file=sys.stderr)
        return 2
    if args.command == "train":
        try:
            metadata = train(model_dir)
        except GateError as error:
            for failure in error.failures:
                print(f"gate: {failure}", file=sys.stderr)
            return 1
        print(f"wrote {metadata['model_version']} to {model_dir}: {metadata['metrics']}")
        return 0
    failures = check(model_dir)
    for failure in failures:
        print(f"check: {failure}", file=sys.stderr)
    if not failures:
        print(f"{model_dir} passes: checksum, ONNX, quality gate and golden vectors")
    return 1 if failures else 0


if __name__ == "__main__":  # pragma: no cover
    sys.exit(main())
