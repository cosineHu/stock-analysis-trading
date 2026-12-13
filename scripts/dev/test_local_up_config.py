"""Regression tests for local-up's remote-first configuration handling."""
from __future__ import annotations

import os
import pathlib
import shutil
import socket
import subprocess
import tempfile

SCRIPT = pathlib.Path(__file__).with_name("local-up.sh")


def run_script(
    env_file: str,
    extra_env: dict[str, str] | None = None,
    args: tuple[str, ...] = ("check-config",),
    fake_commands: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    temp = tempfile.TemporaryDirectory()
    root = pathlib.Path(temp.name)
    target = root / "scripts" / "dev" / "local-up.sh"
    target.parent.mkdir(parents=True)
    shutil.copy2(SCRIPT, target)
    (root / ".env").write_text(env_file, encoding="utf-8")
    backend = root / "backend"
    backend.mkdir()
    mvnw = backend / "mvnw"
    mvnw.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
    mvnw.chmod(0o755)
    (root / "frontend" / "mobile" / "dist").mkdir(parents=True)
    fake_bin = root / "bin"
    fake_bin.mkdir()
    for command, body in (fake_commands or {}).items():
        fake = fake_bin / command
        fake.write_text("#!/usr/bin/env bash\n" + body + "\n", encoding="utf-8")
        fake.chmod(0o755)
    env = {key: value for key, value in os.environ.items() if key not in {
        "DB_URL", "DB_USER", "DB_PASSWORD", "REDIS_HOST", "REDIS_PORT", "REDIS_PASSWORD", "LOCAL_SERVICES",
    }}
    env["HOME"] = str(root)
    env["PATH"] = str(fake_bin) + os.pathsep + env.get("PATH", "")
    bash = shutil.which("bash")
    if os.name == "nt":
        git_bash = pathlib.Path(os.environ.get("ProgramFiles", "C:/Program Files")) / "Git/usr/bin/bash.exe"
        if git_bash.exists():
            bash = str(git_bash)
    if extra_env:
        env.update(extra_env)
    result = subprocess.run(
        [bash, str(target), *args],
        text=True,
        encoding="utf-8",
        errors="replace",
        capture_output=True,
        env=env,
        check=False,
    )
    temp.cleanup()
    return result


def valid_env(password: str = "unit-test-secret") -> str:
    return "\n".join(
        [
            "DB_URL=jdbc:postgresql://db.example:5432/stock",
            "DB_USER=test-user",
            f"DB_PASSWORD={password}",
            "REDIS_HOST=redis.example",
            "REDIS_PORT=6379",
            "REDIS_PASSWORD=redis-test-secret",
            "",
        ]
    )


def test_remote_config_loads_without_exposing_credentials() -> None:
    result = run_script(valid_env())
    assert result.returncode == 0, result.stderr
    assert "均已设置" in result.stdout
    assert "unit-test-secret" not in result.stdout + result.stderr
    assert "redis-test-secret" not in result.stdout + result.stderr


def test_exported_environment_overrides_dotenv() -> None:
    result = run_script(valid_env(), {"DB_URL": ""})
    assert result.returncode != 0
    assert "DB_URL 未配置" in result.stderr


def test_missing_database_password_fails_closed() -> None:
    result = run_script(valid_env().replace("DB_PASSWORD=unit-test-secret\n", ""))
    assert result.returncode != 0
    assert "DB_PASSWORD 未配置" in result.stderr


def test_default_is_remote_and_wsl_is_explicit_opt_in() -> None:
    source = SCRIPT.read_text(encoding="utf-8")
    assert '"${LOCAL_SERVICES:-remote}" == "wsl"' in source
    assert 'LOCAL_SERVICES=wsl' in source
    assert "DB_URL=\"jdbc:postgresql://127.0.0.1:55432/stock" in source
    assert "REDIS_HOST=127.0.0.1 REDIS_PORT=57379" in source


def test_remote_backend_start_skips_wsl() -> None:
    listeners: list[socket.socket] = []
    ports = []
    for _ in range(2):
        listener = socket.socket()
        listener.bind(("127.0.0.1", 0))
        listener.listen()
        listeners.append(listener)
        ports.append(listener.getsockname()[1])
    with tempfile.TemporaryDirectory() as temp:
        marker = pathlib.Path(temp) / "wsl-called"
        env_file = valid_env().replace(
            "jdbc:postgresql://db.example:5432/stock", f"jdbc:postgresql://127.0.0.1:{ports[0]}/stock"
        ).replace("REDIS_HOST=redis.example", "REDIS_HOST=127.0.0.1").replace(
            "REDIS_PORT=6379", f"REDIS_PORT={ports[1]}"
        )
        result = run_script(
            env_file,
            {"WSL_MARKER": str(marker)},
            args=("backend",),
            fake_commands={
                "wsl": 'printf called > "$WSL_MARKER"',
                "curl": "exit 1",
                "cygpath": "printf C:/fake/mobile/dist",
                "nohup": "exit 0",
            },
        )
        assert result.returncode == 0, result.stderr
        assert "PostgreSQL 127.0.0.1:" in result.stdout
        assert "Redis 127.0.0.1:" in result.stdout
        assert not marker.exists()
    for listener in listeners:
        listener.close()


def test_shutdown_only_targets_the_legacy_local_containers() -> None:
    source = pathlib.Path(__file__).with_name("local-down.sh").read_text(encoding="utf-8")
    assert 'wsl sh -c \'docker stop pgvector redis' in source
    assert "qwenpaw-sbs-creator" not in source
    assert "5432" not in source and "6379" not in source
