from pathlib import Path

import pytest

from fraud_model import cli
from fraud_model import train as training


def test_check_reports_success_for_the_committed_model(
    committed_models: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    assert committed_models == cli.MODEL_DIR
    assert cli.main(["check"]) == 0
    assert "passes" in capsys.readouterr().out


def test_train_then_check_and_failures_exit_non_zero(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(cli, "MODEL_DIR", tmp_path)
    monkeypatch.setattr(training, "TRAIN_SIZE", 60_000)
    monkeypatch.setattr(training, "HOLDOUT_SIZE", 20_000)
    assert cli.main(["train"]) == 0
    assert "wrote fraud-v1" in capsys.readouterr().out

    (tmp_path / "fraud-v1.onnx").write_bytes(b"tampered")
    assert cli.main(["check"]) == 1
    assert "checksum" in capsys.readouterr().err

    def failing(_: Path) -> dict[str, object]:
        raise training.GateError(["AUC too low"])

    monkeypatch.setattr(cli, "train", failing)
    assert cli.main(["train"]) == 1
    assert "gate: AUC too low" in capsys.readouterr().err


@pytest.mark.parametrize("command", ["train", "check"])
def test_no_command_accepts_a_directory(
    command: str, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    def must_not_run(_: Path) -> object:
        raise AssertionError("ran with a directory from the command line")

    monkeypatch.setattr(cli, command, must_not_run)
    with pytest.raises(SystemExit) as exit_:
        cli.main([command, "--dir", "../../elsewhere"])
    assert exit_.value.code == 2
    assert "unrecognized arguments: --dir" in capsys.readouterr().err


def test_the_model_directory_is_fraud_service_models() -> None:
    assert cli.MODEL_DIR.parts[-3:] == ("services", "fraud-service", "models")
