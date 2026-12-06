#!/usr/bin/env python3
"""Convert the radio station images in `assets/radio` into PNGs in `res/drawable-nodpi`.

Output names are lowercased and sanitized so they are valid Android resource
names (e.g. `Space103.2-GTAV-Logo.webp` -> `space103_2_gtav_logo.png`), which
makes them reachable as `R.drawable.<name>`.
"""

from __future__ import annotations

import re
import sys
from pathlib import Path

from PIL import Image

ROOT = Path(__file__).resolve().parent
SRC_DIR = ROOT / "assets" / "radio"
DST_DIR = ROOT / "android" / "app" / "src" / "main" / "res" / "drawable-nodpi"
IMAGE_SUFFIXES = {".webp", ".png", ".jpg", ".jpeg", ".bmp", ".gif", ".tif", ".tiff"}


def resource_name(path: Path) -> str:
    """Android-safe drawable name for `path`, with a `.png` suffix."""
    name = re.sub(r"[^a-z0-9_]+", "_", path.stem.lower()).strip("_")
    if not name or name[0].isdigit():
        name = f"radio_{name}" if name else "radio"
    return f"{name}.png"


def main() -> int:
    if not SRC_DIR.is_dir():
        print(f"error: source directory not found: {SRC_DIR}", file=sys.stderr)
        return 1

    sources = sorted(
        p for p in SRC_DIR.iterdir() if p.is_file() and p.suffix.lower() in IMAGE_SUFFIXES
    )
    if not sources:
        print(f"No images to convert in {SRC_DIR}")
        return 0

    DST_DIR.mkdir(parents=True, exist_ok=True)

    targets: dict[str, Path] = {}
    for src in sources:
        target = resource_name(src)
        if target in targets:
            print(
                f"error: {src.name} and {targets[target].name} both map to {target}",
                file=sys.stderr,
            )
            return 1
        targets[target] = src

    converted = 0
    for target, src in targets.items():
        dst = DST_DIR / target
        with Image.open(src) as image:
            image.load()
            image.convert("RGBA").save(dst, "PNG")
        width, height = Image.open(dst).size
        print(f"{src.name} -> {target} ({width}x{height})")
        converted += 1

    print(f"Converted {converted} image(s) into {DST_DIR}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
