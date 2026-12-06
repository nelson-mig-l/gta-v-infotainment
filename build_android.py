#!/usr/bin/env python3
"""Build, install, and restart GTA Infotainment on a connected Android device."""

from __future__ import annotations

import glob
import os
import shutil
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ANDROID_DIR = ROOT / "android"
APK = ANDROID_DIR / "app" / "build" / "outputs" / "apk" / "debug" / "app-debug.apk"
PACKAGE = "com.example.gtainfotainment"
ACTIVITY = f"{PACKAGE}/.MainActivity"
PORT = 7888

JDK_PATTERNS = (
    r"%LOCALAPPDATA%\Programs\Android Studio\jbr",
    r"%LOCALAPPDATA%\Programs\Android Studio*\jbr",
    r"%ProgramFiles%\Android\Android Studio\jbr",
    r"%ProgramFiles%\Android\Android Studio*\jbr",
    r"%ProgramFiles%\Java\jdk*",
    r"%ProgramFiles%\Eclipse Adoptium\jdk*",
    r"%ProgramFiles%\Microsoft\jdk*",
    r"%LOCALAPPDATA%\Programs\Eclipse Adoptium\jdk*",
)


def wrappable(path: Path) -> list[str]:
    if path.suffix.lower() in (".bat", ".cmd"):
        return ["cmd", "/c", str(path)]
    return [str(path)]


def find_adb() -> list[str] | None:
    for name in ("adb.exe", "adb"):
        found = shutil.which(name)
        if found:
            return [found]
    bundled = ROOT / "adb.bat"
    if bundled.is_file():
        return wrappable(bundled)
    return None


def find_java_home() -> str | None:
    env_jh = os.environ.get("JAVA_HOME")
    if env_jh and (Path(env_jh) / "bin" / "java.exe").exists():
        return env_jh
    for pattern in JDK_PATTERNS:
        for match in glob.glob(os.path.expandvars(pattern)):
            if (Path(match) / "bin" / "java.exe").exists():
                return match
    return None


def run(cmd: list[str], cwd: Path | None = None, env: dict[str, str] | None = None) -> None:
    print("$", " ".join(cmd))
    subprocess.run(cmd, cwd=cwd, env=env, check=True)


def main() -> int:
    java_home = find_java_home()
    env = os.environ.copy()
    if java_home:
        env["JAVA_HOME"] = java_home
        print(f"=== Building app (JAVA_HOME={java_home})")
    else:
        print("=== Building app")

    gradlew = ANDROID_DIR / "gradlew.bat"
    run(wrappable(gradlew) + [":app:assembleDebug"], cwd=ANDROID_DIR, env=env)

    adb = find_adb()
    if not adb:
        print("[warn] adb not found; APK built at", APK)
        return 0

    serial_args = ["-s", sys.argv[1]] if len(sys.argv) > 1 else []
    run(adb + serial_args + ["reverse", f"tcp:{PORT}", f"tcp:{PORT}"])
    run(adb + serial_args + ["install", "-r", str(APK)])
    run(adb + serial_args + ["shell", "am", "force-stop", PACKAGE])
    run(adb + serial_args + ["shell", "am", "start", "-n", ACTIVITY])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
