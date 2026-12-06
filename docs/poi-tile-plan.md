# Plan: Efficiently Display All POIs in Android

## Goal

Display all POIs (2,286 locations) in the Android map view without loading
and iterating the full dataset every frame. Use spatially partitioned POI JSON
files that match the existing map-tile grid.

## Data layout

Keep the existing outputs:

- `assets/map/poi.json`
- `assets/map/poi-462.json`
- `assets/map/categories.csv`

Add tile files:

```text
assets/map/poi/{z}/{z},{ty},{tx}.json
```

Tile math is the same as `MapView`:

```text
tx = floor((x + 16384) / tileUnits)
ty = floor((16384 - y) / tileUnits)
tileUnits = 256 * 2^(5-z)
tilesPerAxis = 2^(z+2)
```

Generate zoom levels:

- `z = 3`: 1024 m tiles
- `z = 4`: 512 m tiles
- `z = 5`: 256 m tiles

Each tile file is a JSON array using the existing POI schema:

```json
[
  {
    "poi_id": 12345,
    "title": "Example POI",
    "description": "...",
    "x": 123.45,
    "y": 678.90
  }
]
```

Empty tiles are skipped.

## Android loading

Replace the single `pois` list and `loadPois()` with an LRU cache of tile POI
lists:

- `LruCache<String, List<Poi>> poiTileCache`
- `Set<String> pendingPoiTiles`
- `Set<String> missingPoiTiles`
- A small background executor parses tile JSON
- Results are posted back to the main thread

Tile key format:

```text
z,ty,tx
```

Asset path:

```text
map/poi/{z}/{z},{ty},{tx}.json
```

## Viewport-driven loading

In `drawPois()`:

1. Derive POI tile zoom from `pxPerUnit`, clamped to `3..5`.
2. Compute the visible tile range like `drawTiles()`.
3. Expand the range by one tile in each direction.
4. Request each tile if it is not cached, pending, or missing.
5. Draw POIs only from cached tiles.
6. Cull individual POIs that fall outside the viewport.

`findPoiAt()` uses the same expanded tile range and tests only cached tiles.

## Concurrency and safety

- Cache mutations happen on the main thread.
- Background threads only read assets and parse JSON.
- Each tile stores an immutable `List<Poi>`.
- LRU eviction frees off-screen tile data automatically.

## Migration

- Remove `poi-462.json` as the active POI source.
- Keep the `Poi` class and popup behavior unchanged.
- Keep the POI schema unchanged unless category-specific styling is added later.

## Expected performance impact

- Parsing only visible tiles instead of all 2,286 POIs.
- Viewport-culled drawing.
- Hit testing only cached visible tiles.
- Memory proportional to visible area plus cache.

## Verification

- Regenerate tile files.
- Build and install Android.
- Pan and zoom across the map.
- Tap pins and confirm popups.
- Check logcat for missing-tile or JSON parse warnings.
```

Now implement. Need modify generate_poi.py to add tile generation. Let's update carefully. Add constants and function. We'll use str_replace maybe multiple. Add `import shutil`? Need clean dir. Add TILE_ZOOMS. Add build_poi_tiles. Modify main. Let's edit.<|end|><|start|>Assistant to=bash<|channel|>analysis <|constrain|>xml<|message|><rfl:parameter name="command">
cd . && python - <<'PY'
import re
p='generate_poi.py'
s=open(p).read()
# add shutil import
s=s.replace('import json\n','import json\nimport shutil\n')
# add tile zoom constant after OFFSET_Y
s=s.replace('OFFSET_Y = -28818\n','OFFSET_Y = -28818\n\n# Spatial tile zoom levels for Android POI loading.\nPOI_TILE_ZOOMS = (3, 4, 5)\nWORLD_HALF = 16384.0\n')
# add helper after to_world? Insert build_poi_tiles before build_pois? We'll insert before main.
helper='''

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

'''
s=s.replace('\ndef main() -> None:', helper+'\ndef main() -> None:')
# modify main to call write_poi_tiles and print
s=s.replace(
'''    pois = build_pois(locations)
    pois_462 = build_pois(locations, category_id=462)

    write_json(POI_JSON, pois)
    write_json(POI_462_JSON, pois_462)

    categories_html = CATEGORIES_HTML.read_text(encoding="utf-8")''',
'''    pois = build_pois(locations)
    pois_462 = build_pois(locations, category_id=462)

    write_json(POI_JSON, pois)
    write_json(POI_462_JSON, pois_462)

    tile_files = write_poi_tiles(pois)

    categories_html = CATEGORIES_HTML.read_text(encoding="utf-8")''')
s=s.replace(
'''    print(f"Wrote {len(pois_462)} POIs to {POI_462_JSON}")
    print(f"Wrote {len(rows)} categories to {CATEGORIES_CSV}")''',
'''    print(f"Wrote {len(pois_462)} POIs to {POI_462_JSON}")
    print(f"Wrote {tile_files} POI tile files under {ASSETS / 'poi'}")
    print(f"Wrote {len(rows)} categories to {CATEGORIES_CSV}")''')
open(p,'w').write(s)
print('done')
PY