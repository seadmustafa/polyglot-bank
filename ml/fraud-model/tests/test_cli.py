from pathlib import Path

import pytest

from fraud_model import cli
from fraud_model import train as training


def test_check_reports_success_for_the_committed_model(
    committed_models: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    assert cli.main(["check", "--dir", str(committed_models)]) == 0
    assert "passes" in capsys.readouterr().out


def test_train_then_check_and_failures_exit_non_zero(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(cli, "WORKSPACE", tmp_path)
    monkeypatch.setattr(training, "TRAIN_SIZE", 60_000)
    monkeypatch.setattr(training, "HOLDOUT_SIZE", 20_000)
    models = tmp_path / "models"
    models.mkdir()
    assert cli.main(["train", "--dir", str(models)]) == 0
    assert "wrote fraud-v1" in capsys.readouterr().out

    (models / "fraud-v1.onnx").write_bytes(b"tampered")
    assert cli.main(["check", "--dir", str(models)]) == 1
    assert "checksum" in capsys.readouterr().err

    def failing(_: Path) -> dict[str, object]:
        raise training.GateError(["AUC too low"])

    monkeypatch.setattr(cli, "train", failing)
    assert cli.main(["train", "--dir", str(models)]) == 1
    assert "gate: AUC too low" in capsys.readouterr().err


@pytest.mark.parametrize("command", ["train", "check"])
def test_a_directory_outside_the_workspace_is_refused_before_any_work(
    command: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
) -> None:
    workspace = tmp_path / "repo"
    workspace.mkdir()
    monkeypatch.setattr(cli, "WORKSPACE", workspace)

    def must_not_run(_: Path) -> object:
        raise AssertionError("ran with a directory outside the workspace")

    monkeypatch.setattr(cli, command, must_not_run)
    assert cli.main([command, "--dir", str(tmp_path / "elsewhere")]) == 2
    assert "is outside" in capsys.readouterr().err


def test_confine_accepts_paths_inside_and_refuses_every_way_out(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    workspace = tmp_path / "repo"
    (workspace / "models").mkdir(parents=True)
    (tmp_path / "secret").mkdir()
    (workspace / "escape").symlink_to(tmp_path / "secret")
    (workspace / "inside-link").symlink_to(workspace / "models")
    monkeypatch.chdir(workspace)

    assert cli.confine(workspace, workspace) == workspace.resolve()
    assert cli.confine("models", workspace) == (workspace / "models").resolve()
    assert cli.confine("models/../models", workspace) == (workspace / "models").resolve()
    assert cli.confine("inside-link", workspace) == (workspace / "models").resolve()
    for way_out in ("..", "../secret", "models/../../secret", "escape", "/etc", str(tmp_path)):
        with pytest.raises(cli.OutsideWorkspaceError):
            cli.confine(way_out, workspace)
    # A sibling whose name starts with the workspace's is not inside it.
    (tmp_path / "repo-evil").mkdir()
    with pytest.raises(cli.OutsideWorkspaceError):
        cli.confine(tmp_path / "repo-evil", workspace)


def test_the_default_directory_is_inside_the_workspace() -> None:
    assert cli.confine(cli.DEFAULT_DIR) == cli.DEFAULT_DIR.resolve()


def test_the_default_directory_is_fraud_service_models() -> None:
    assert cli.DEFAULT_DIR.parts[-3:] == ("services", "fraud-service", "models")
