#!/usr/bin/env python3
"""Generate poi.json, poi-462.json and categories.csv from the MapGenie GTA V data.

Reads:
  assets/map/data.json
  assets/map/categories.html

Writes (in assets/map/):
  poi.json        - every location, with x/y in GTA V world units
  poi-462.json    - only locations whose category_id == 462 (Ammu-Nation)
  categories.csv  - category_id,category_group,category_name

Coordinate transform (MapGenie lat/lon -> GTA V world units):
  GTA V uses a square metre grid, so a single scale is used for both axes.
  Values below are a least-squares fit against known in-game landmarks.
"""

from __future__ import annotations

import csv
import html
import json
import shutil
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent
ASSETS = ROOT / "assets" / "map"

DATA_JSON = ASSETS / "data.json"
CATEGORIES_HTML = ASSETS / "categories.html"

POI_JSON = ASSETS / "poi.json"
POI_ONLINE_JSON = ASSETS / "poi-online.json"
POI_CATEGORIES_CSV = ASSETS / "poi-categories.csv"
POI_462_JSON = ASSETS / "poi-462.json"
CATEGORIES_CSV = ASSETS / "categories.csv"
CATEGORIES_ONLINE_CSV = ASSETS / "categories-online.csv"

# MapGenie lat/lon -> GTA V world units (metres). Single scale = square pixels.
SCALE = 26500
OFFSET_X = 31535
OFFSET_Y = -28818

# Spatial tile zoom levels for Android POI loading.
POI_TILE_ZOOMS = (3, 4, 5)
WORLD_HALF = 16384.0


def to_world(latitude: str | float, longitude: str | float) -> tuple[float, float]:
    lat = float(latitude)
    lon = float(longitude)
    x = round(SCALE * lon + OFFSET_X, 2)
    y = round(SCALE * lat + OFFSET_Y, 2)
    return x, y


def build_pois(
    locations: list[dict],
    category_id: int | None = None,
    online_ids: set[int] | None = None,
    online: bool | None = None,
) -> list[dict]:
    out: list[dict] = []
    for loc in locations:
        if category_id is not None and loc.get("category_id") != category_id:
            continue
        is_online = online_ids is not None and loc.get("category_id") in online_ids
        if online is True and not is_online:
            continue
        if online is False and is_online:
            continue
        x, y = to_world(loc["latitude"], loc["longitude"])
        description = loc.get("description")
        if description is None:
            description = ""
        out.append(
            {
                "poi_id": loc["id"],
                "title": loc["title"],
                "description": description,
                "x": x,
                "y": y,
            }
        )
    return out


def write_json(path: Path, data: list[dict]) -> None:
    text = json.dumps(data, ensure_ascii=False, indent=2)
    text = text.replace("\n", "\r\n")
    path.write_text(text, encoding="utf-8", newline="")


def parse_categories(html_text: str) -> list[tuple[str, str, str]]:
    group_pat = re.compile(
        r'<h2 class="group-heading">.*?<button[^>]*>\s*(.*?)\s*</button>',
        re.S,
    )
    cat_pat = re.compile(
        r'<button id="category-item-(\d+)"[^>]*>.*?<span\s+class="title">\s*(.*?)\s*</span>',
        re.S,
    )
    events: list[tuple[int, str, str, str | None]] = []
    for m in group_pat.finditer(html_text):
        events.append((m.start(), "group", html.unescape(m.group(1).strip()), None))
    for m in cat_pat.finditer(html_text):
        events.append(
            (m.start(), "cat", m.group(1), html.unescape(m.group(2).strip()))
        )
    events.sort(key=lambda e: e[0])

    rows: list[tuple[str, str, str]] = []
    current_group: str | None = None
    for _pos, kind, a, b in events:
        if kind == "group":
            current_group = a
        else:
            rows.append((a, current_group or "", b or ""))
    return rows


def write_categories(path: Path, rows: list[tuple[str, str, str]]) -> None:
    with path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, lineterminator="\r\n")
        writer.writerow(["category_id", "category_group", "category_name"])
        for cid, group, name in rows:
            writer.writerow([cid, group, name])



def tile_index(value: float, zoom: int, axis: str) -> int:
    tile_units = 256 * 2 ** (5 - zoom)
    if axis == "x":
        return int((value + WORLD_HALF) // tile_units)
    return int((WORLD_HALF - value) // tile_units)


def write_poi_tiles(pois: list[dict]) -> int:
    tile_root = ASSETS / "poi"
    if tile_root.exists():
        shutil.rmtree(tile_root)
    tile_root.mkdir(parents=True, exist_ok=True)

    total_files = 0
    for zoom in POI_TILE_ZOOMS:
        tiles: dict[tuple[int, int], list[dict]] = {}
        for poi in pois:
            tx = tile_index(poi["x"], zoom, "x")
            ty = tile_index(poi["y"], zoom, "y")
            tiles.setdefault((tx, ty), []).append(poi)

        zoom_dir = tile_root / str(zoom)
        zoom_dir.mkdir(parents=True, exist_ok=True)
        for (tx, ty), tile_pois in tiles.items():
            if not tile_pois:
                continue
            path = zoom_dir / f"{zoom},{ty},{tx}.json"
            write_json(path, tile_pois)
            total_files += 1
    return total_files


def main() -> None:
    data = json.loads(DATA_JSON.read_text(encoding="utf-8"))
    locations = data["locations"]

    categories_html = CATEGORIES_HTML.read_text(encoding="utf-8")
    rows = parse_categories(categories_html)
    online_ids = {int(cid) for cid, group, _name in rows if group == "Online"}

    pois = build_pois(locations, online_ids=online_ids, online=False)
    pois_online = build_pois(locations, online_ids=online_ids, online=True)
    pois_462 = build_pois(locations, category_id=462, online_ids=online_ids, online=False)

    write_json(POI_JSON, pois)
    write_json(POI_ONLINE_JSON, pois_online)
    write_json(POI_462_JSON, pois_462)

    tile_files = write_poi_tiles(pois)

    offline_rows = [row for row in rows if row[1] != "Online"]
    online_rows = [row for row in rows if row[1] == "Online"]
    write_categories(CATEGORIES_CSV, offline_rows)
    write_categories(CATEGORIES_ONLINE_CSV, online_rows)

    print(f"Wrote {len(pois)} POIs to {POI_JSON}")
    print(f"Wrote {len(pois_online)} POIs to {POI_ONLINE_JSON}")
    print(f"Wrote {len(pois_462)} POIs to {POI_462_JSON}")
    print(f"Wrote {tile_files} POI tile files under {ASSETS / 'poi'}")
    # POI -> category mapping for Android filtering (non-Online only).
    mapping_rows = [
        (loc["id"], loc["category_id"])
        for loc in locations
        if loc.get("category_id") not in online_ids
    ]
    with POI_CATEGORIES_CSV.open("w", encoding="utf-8", newline="") as f:
        writer = csv.writer(f, lineterminator="\r\n")
        writer.writerow(["poi_id", "category_id"])
        for poi_id, category_id in mapping_rows:
            writer.writerow([poi_id, category_id])

    print(f"Wrote {len(offline_rows)} categories to {CATEGORIES_CSV}")
    print(f"Wrote {len(online_rows)} categories to {CATEGORIES_ONLINE_CSV}")
    print(f"Wrote {len(mapping_rows)} POI category mappings to {POI_CATEGORIES_CSV}")


if __name__ == "__main__":
    main()