#!/usr/bin/env python3
"""Download the gtaDb.org map tiles that `MapView` renders into `assets/map`.

Tiles come from https://github.com/rolux/gtadb.org/tree/main/maps/tiles/5 and are
written as `assets/map/<layer>/<zoom>/<zoom>,<y>,<x>.jpg`, the layout the Android
app reads from its assets. Tiles that are already present are skipped, so the
script can be re-run to resume an interrupted download.
"""

from __future__ import annotations

import json
import sys
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DEST_DIR = ROOT / "assets" / "map"

REPO = "rolux/gtadb.org"
REF = "main"
LEVEL = 5
SOURCE_DIR = f"maps/tiles/{LEVEL}"

WORKERS = 16
RETRIES = 3
TIMEOUT_SECONDS = 30


def fetch_bytes(url: str) -> bytes:
    """GET `url` as an anonymous GitHub client."""
    request = urllib.request.Request(
        url,
        headers={
            "Accept": "application/vnd.github+json",
            "User-Agent": "gta-infotainment-map-tiles",
        },
    )
    with urllib.request.urlopen(request, timeout=TIMEOUT_SECONDS) as response:
        return response.read()


def rate_limit_message(headers) -> str:
    """Guidance for an exhausted anonymous API budget, including when it resets."""
    lines = [
        "error: GitHub rate-limited the tile listing. The anonymous API allows 60"
        " requests/hour per IP and this script uses 2 per run.",
    ]
    reset = headers.get("X-RateLimit-Reset")
    seconds = int(reset) - int(time.time()) if reset and reset.isdigit() else 0
    if seconds > 0:
        lines.append(f"It resets in about {seconds // 60 + 1} minute(s); re-run then.")
    else:
        lines.append("Re-run once the quota resets.")
    return "\n".join(lines)


def api_json(url: str):
    """GET and decode one of the GitHub API listing responses."""
    try:
        return json.loads(fetch_bytes(url))
    except urllib.error.HTTPError as error:
        remaining = error.headers.get("X-RateLimit-Remaining") if error.headers else None
        if error.code == 429 or remaining == "0":
            raise SystemExit(rate_limit_message(error.headers or {})) from None
        raise SystemExit(f"error: {url} returned HTTP {error.code}") from None
    except urllib.error.URLError as error:
        raise SystemExit(f"error: cannot reach {url}: {error.reason}") from None


def tile_paths() -> list[str]:
    """Relative paths (`<layer>/<zoom>/<zoom>,<y>,<x>.jpg`) of every tile in the level."""
    listing = api_json(f"https://api.github.com/repos/{REPO}/contents/maps/tiles?ref={REF}")
    level = next((entry for entry in listing if entry.get("name") == str(LEVEL)), None)
    if level is None:
        raise SystemExit(f"error: {SOURCE_DIR} not found in {REPO}")

    tree = api_json(
        f"https://api.github.com/repos/{REPO}/git/trees/{level['sha']}?recursive=1"
    )
    if tree.get("truncated"):
        raise SystemExit("error: GitHub truncated the tile listing; try again later")
    return [entry["path"] for entry in tree["tree"] if entry.get("type") == "blob"]


def download(path: str) -> str:
    """Download one tile; returns `downloaded`, `skipped`, or `failed`."""
    target = DEST_DIR / path
    if target.is_file() and target.stat().st_size > 0:
        return "skipped"

    target.parent.mkdir(parents=True, exist_ok=True)
    url = f"https://raw.githubusercontent.com/{REPO}/{REF}/{SOURCE_DIR}/{path}"
    for attempt in range(1, RETRIES + 1):
        try:
            data = fetch_bytes(url)
            if not data:
                raise ValueError("empty response")
            target.write_bytes(data)
            return "downloaded"
        except (urllib.error.URLError, OSError, ValueError) as error:
            if attempt == RETRIES:
                print(f"[warn] {path}: {error}", file=sys.stderr)
                return "failed"
            time.sleep(attempt)
    return "failed"


def main() -> int:
    paths = tile_paths()
    print(f"Fetching {len(paths)} tiles from {REPO}/{SOURCE_DIR} into {DEST_DIR}")

    counts = {"downloaded": 0, "skipped": 0, "failed": 0}
    total = len(paths)
    with ThreadPoolExecutor(max_workers=WORKERS) as pool:
        for done, result in enumerate(pool.map(download, paths), start=1):
            counts[result] += 1
            if done % 500 == 0 or done == total:
                print(
                    f"  {done}/{total} tiles "
                    f"({counts['downloaded']} downloaded, "
                    f"{counts['skipped']} skipped, {counts['failed']} failed)"
                )

    if counts["failed"]:
        print(f"{counts['failed']} tile(s) failed; re-run to retry", file=sys.stderr)
        return 1
    print(f"Done: {counts['downloaded']} downloaded, {counts['skipped']} already present")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
