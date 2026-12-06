#!/usr/bin/env python3
"""Build gta-asi (release) and copy the resulting .dll to the GTA V directory.

Reads the destination directory from a .env file if present,
otherwise falls back to the hard-coded default.
"""

import subprocess
import sys
import os
import shutil
from pathlib import Path


def _load_env(path: Path) -> dict:
    """Load simple KEY=VALUE pairs from a .env file (skip comments and blank lines)."""
    env = {}
    try:
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            if "=" in line:
                key, _, value = line.partition("=")
                env[key.strip()] = value.strip()
    except FileNotFoundError:
        pass
    return env


def main():
    # Change to the script's directory (same as %~dp0 in batch)
    script_dir = Path(__file__).resolve().parent
    os.chdir(script_dir)
    print(f"Changed to {script_dir}")

    # read GTA_V_DIRECTORY from .env in the script directory
    env_path = script_dir / ".env"
    env = _load_env(env_path)
    dest_dir_str = env.get("GTA_V_DIRECTORY")
    if dest_dir_str is None:
        print("[error] GTA V directory not found.")
        sys.exit(1)
    dest_dir = Path(dest_dir_str)

    # Build gta-asi (release)
    print("Building gta-asi (release)...")
    result = subprocess.run(
        ["cargo", "build", "-p", "gta-asi", "--release"],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        print("[error] cargo build failed.")
        print(result.stdout)
        print(result.stderr)
        sys.exit(1)

    # Path to the built .dll (cargo target)
    dll_path = script_dir / "target" / "release" / "gta_asi.dll"
    if not dll_path.exists():
        print("[error] Built DLL not found at", dll_path)
        sys.exit(1)

    # Ensure destination directory exists
    if not dest_dir.exists():
        print(f"[error] Target directory does not exist: {dest_dir}")
        sys.exit(1)

    dest_dir.mkdir(parents=True, exist_ok=True)

    # Destination file
    dest_path = dest_dir / "TapTetherInfotainment.asi"

    # Copy the .dll to the destination
    print(f"Copying {dll_path} to {dest_path} ...")
    try:
        shutil.copy2(str(dll_path), str(dest_path))
    except Exception as e:
        print(f"[error] Failed to copy {dll_path} to {dest_path}: {e}")
        sys.exit(1)

    print(f"Done: {dest_path} updated.")


if __name__ == "__main__":
    main()