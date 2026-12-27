"""Plants. Each plant has an id used in code and routes; what describes it comes from .env.

.env (or the process environment):
    <ID>_NAME=Name shown in the app, pushes and Telegram
    <ID>_LAT, <ID>_LON=site position in decimal degrees (sunrise and sunset)
"""
import os
from pathlib import Path


def _env_file() -> dict[str, str]:
    """KEY=value lines of .env. Read here, not exported: nothing else in the process changes."""
    try:
        lines = (Path(__file__).resolve().parent.parent / ".env").read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError):
        return {}
    pairs = (line.partition("=") for line in lines if not line.lstrip().startswith("#"))
    return {k.strip(): v.strip().strip("\"'") for k, sep, v in pairs if sep and v.strip()}


_ENV = _env_file()


def env(key: str, default: str) -> str:
    return os.environ.get(key) or _ENV.get(key) or default


def plant_name(pid: str, default: str) -> str:
    return env(f"{pid.upper()}_NAME", default)


if __name__ == "__main__":
    os.environ.pop("DEMO_NAME", None)
    assert plant_name("demo", "Fallback") == "Fallback"
    _ENV["DEMO_NAME"] = "From file"
    assert plant_name("demo", "Fallback") == "From file"
    os.environ["DEMO_NAME"] = "From environment"
    assert plant_name("demo", "Fallback") == "From environment"
    print("OK")
