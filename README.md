# GTA V Infotainment

Standalone USB-tethered Android tablet infotainment system for GTA V Story Mode.

> **Story Mode only:** ScriptHookV `.asi` plugins are for GTA V Story Mode. Do not install mods when launching GTA Online.

## Project Layout

- `gta-asi/` — Rust ScriptHookV `.asi` plugin that reads player position, heading, vehicle state, and active radio station from GTA V, applies radio station changes, and unlocks the GTA Online-only stations in Story Mode (`LOCK_RADIO_STATION`, applied at startup).
- `pc-server/` — Rust PC bridge that listens for Android over USB (`adb reverse tcp:7888`), forwards UDP telemetry from `gta-asi`, and sends `set_radio` commands back.
- `protocol/` — Shared length-prefixed JSON wire messages (`Telemetry`, `SetRadio`).
- `android/` — Native Android app (`com.example.gtainfotainment`) with XML layout (`activity_main.xml`), a full-screen custom `MapView`, map zoom/layer controls, and a station picker opened from the radio chip.

## 1. Build & Install the `.asi` Plugin

Run `build_gta_asi.py` (builds `gta-asi` in release mode and copies it to `D:\epicgames\GTAVEnhanced\TapTetherInfotainment.asi`):

```powershell
python build_gta_asi.py
```

Ensure `ScriptHookV.dll` and `dinput8.dll` are in your GTA V folder.

## 2. Build & Install the Android App

The map view renders the gtaDb.org tiles kept in `assets/map/` (`hybrid/`, `roadmap/`, `radar/`, `satellite/`, `terrain/`; tiles are named `<zoom>/<zoom>,<y>,<x>.jpg`). Those tiles are not committed — download them with:

```powershell
python fetch_map_tiles.py
```

The `HYBRID` button on the map cycles the tileset (hybrid → roadmap → radar → satellite → terrain).

```powershell
python build_android.py
```

## 3. Run the PC Server

```powershell
cargo run -p pc-server --release
```

Open **GTA Infotainment** on your tablet and launch GTA V Story Mode.
