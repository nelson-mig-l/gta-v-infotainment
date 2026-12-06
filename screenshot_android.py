#!/usr/bin/env python3
"""Capture an Android screenshot 5 seconds after a key is pressed.

Press any key to start the countdown. The screenshot is saved via ``adb exec-out
screencap -p`` so it works over USB without pulling a file from the device.
"""

from __future__ import annotations

import argparse
import datetime
import subprocess
import sys
import time
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent
ADB_BAT = REPO_ROOT / "adb.bat"


def wait_for_keypress() -> None:
    """Block until a key is pressed."""
    if sys.platform == "win32":
        import msvcrt

        print("Press any key to capture a screenshot in 5 seconds...")
        msvcrt.getch()
    else:
        input("Press Enter to capture a screenshot in 5 seconds...")


def adb_command() -> list[str]:
    if ADB_BAT.is_file():
        return [str(ADB_BAT)]
    return ["adb"]


def take_screenshot(output: Path) -> None:
    cmd = adb_command() + ["exec-out", "screencap", "-p"]
    print("$", " ".join(cmd))
    result = subprocess.run(cmd, stdout=subprocess.PIPE, check=True)
    output.write_bytes(result.stdout)
    print(f"Saved screenshot to {output}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "-o",
        "--output",
        type=Path,
        default=None,
        help="Output PNG path (default: android_screenshot_<timestamp>.png)",
    )
    parser.add_argument(
        "--delay",
        type=float,
        default=5.0,
        help="Seconds to wait after the key press before capturing (default: 5)",
    )
    args = parser.parse_args()

    if args.output is None:
        stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        args.output = Path("docs") / f"android_screenshot_{stamp}.png"

    wait_for_keypress()
    print(f"Waiting {args.delay} seconds...")
    time.sleep(args.delay)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    take_screenshot(args.output)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
