# AGENTS.md — GTA V Infotainment

Standalone USB-tethered Android tablet infotainment system for GTA V Story Mode.

> **Story Mode only:** ScriptHookV `.asi` plugins are for GTA V Story Mode. Do not install mods when launching GTA Online.

---

## Project Overview

This project connects an Android tablet (over USB via `adb reverse`) to GTA V Story Mode running on Windows, streaming live telemetry (position, heading, vehicle state, radio station, active protagonist) from the game to the tablet, and accepting radio-station / phone commands back from the tablet.

It has four main parts:

| Directory | Role | Language |
|-----------|------|----------|
| `gta-asi/` | ScriptHookV `.asi` plugin (cdylib) that reads telemetry from GTA V natives, applies `set_radio` commands, and unlocks GTA Online-only stations in Story Mode via `LOCK_RADIO_STATION` | Rust |
| `pc-server/` | PC bridge: TCP server for the tablet (`127.0.0.1:7888`), UDP telemetry listener (`127.0.0.1:7879`), UDP command sender to `gta-asi` (`127.0.0.1:7880`), simulates the in-game phone key (Arrow Up / Escape) via Win32 `keybd_event` | Rust |
| `protocol/` | Shared length-prefixed JSON wire messages (`PcMsg`, `AndroidMsg`) used by both Rust crates | Rust |
| `android/` | Native Android app (`com.example.gtainfotainment`): full-screen custom `MapView`, tile layers, POI rendering, station picker opened from the radio chip | Kotlin / Gradle |

### Ports
- `7888` — TCP tablet ↔ `pc-server` (forwarded via `adb reverse tcp:7888`)
- `7879` — UDP telemetry `gta-asi` → `pc-server`
- `7880` — UDP commands `pc-server` → `gta-asi`

---

## Repository Layout

```
.
├── AGENTS.md                # this file
├── README.md                # user-facing build/install guide
├── Cargo.toml               # Rust workspace root (members: protocol, pc-server, gta-asi)
├── Cargo.lock
├── .env                     # GTA_V_DIRECTORY=... (NOT committed; see .gitignore)
├── .gitignore
├── adb.bat                  # bundled adb wrapper (%LOCALAPPDATA%\Android\Sdk\platform-tools\adb)
├── build_gta_asi.py         # builds gta-asi release, copies TapTetherInfotainment.asi to GTA V dir
├── build_android.py         # builds APK via Gradle, installs via adb, runs adb reverse, launches app
├── convert_radio_images.py  # converts assets/radio webp -> android res/drawable-nodpi pngs
├── fetch_map_tiles.py       # downloads gtaDb.org map tiles into assets/map/ (NOT committed)
├── generate_poi.py          # generates assets/map POI JSON + tile files
├── android/                 # Gradle Android app (com.example.gtainfotainment)
│   ├── build.gradle.kts
│   ├── gradlew / gradlew.bat
│   └── gradle/wrapper/
├── gta-asi/                 # Rust cdylib crate
│   ├── Cargo.toml
│   └── src/lib.rs
├── pc-server/               # Rust binary crate
│   ├── Cargo.toml
│   └── src/main.rs
├── protocol/                # Rust lib crate (shared wire protocol)
│   ├── Cargo.toml
│   └── src/lib.rs
├── assets/
│   ├── radio/               # station logo .webp sources (+ radioStations.json/csv)
│   ├── phone/               # phone app icons
│   └── map/                 # map tiles (fetched, NOT committed) + poi JSON tiles
├── docs/
│   ├── poi-tile-plan.md     # plan for spatially partitioned POI tiles
│   └── gta_v_online_radio_unlocker.md
└── target/                  # Rust build output (NOT committed)
```

---

## How to Build & Run (Prerequisites)

All commands run from the repository root on **Windows** (PowerShell).

### 1. Prerequisites
- **Rust** toolchain (`cargo`, `rustc`) — edition 2021, resolver 2
- **Python 3** (`python` on PATH) for the build scripts
- **Gradle** (wrapped via `android/gradlew`) + a JDK for the Android app
- **adb** — either on PATH or the bundled `adb.bat` (edit `adb.bat` if your SDK is elsewhere)
- **GTA V Story Mode** installed, with `ScriptHookV.dll` and `dinput8.dll` in the GTA V folder

### 2. Configure the GTA V directory
Create a `.env` file at the repo root (it is gitignored):

```env
GTA_V_DIRECTORY=D:\epicgames\GTAVEnhanced
```

`build_gta_asi.py` reads `GTA_V_DIRECTORY` from `.env` and copies the built plugin to
`<GTA_V_DIRECTORY>\TapTetherInfotainment.asi`.

### 3. Build & install the `.asi` plugin
```powershell
python build_gta_asi.py
```
Builds `gta-asi` in release mode and copies `target/release/gta_asi.dll` to the GTA V directory as `TapTetherInfotainment.asi`. Launch GTA V Story Mode with ScriptHookV loaded.

### 4. Build & install the Android app
```powershell
python build_android.py
```
Builds `app-debug.apk` via Gradle, installs it on the connected device, sets up `adb reverse tcp:7888`, force-stops and launches `com.example.gtainfotainment/.MainActivity`.

### 5. Download map tiles (not committed)
```powershell
python fetch_map_tiles.py
```
Downloads gtaDb.org tiles into `assets/map/` (`hybrid/`, `roadmap/`, `radar/`, `satellite/`, `terrain/`).

### 6. Run the PC server
```powershell
cargo run -p pc-server --release
```
Add `--log` (or `-l`) to log telemetry, commands, and connections to the console. Without it nothing is logged:
```powershell
cargo run -p pc-server --release -- --log
```
Open **GTA Infotainment** on the tablet and launch GTA V Story Mode.

---

## Coding Conventions

### Rust
- Edition 2021, workspace resolver `2`.
- Crates: `protocol` (lib), `pc-server` (bin), `gta-asi` (cdylib).
- `gta-asi` uses `#![allow(non_snake_case)]` because it mirrors Win32/ScriptHookV naming.
- Add doc comments on public items and module-level `//!` docs explaining purpose.
- Use `#[serde(tag = "type", rename_all = "snake_case")]` for wire enums.
- Wire protocol lives in `protocol/`; both `pc-server` and `gta-asi` depend on it via path.
- Inline unit tests go in `#[cfg(test)] mod tests { ... }` at the bottom of the file. Keep tests passing: `cargo test --workspace`.
- Run `cargo clippy --workspace` and `cargo fmt` before committing changes (no `rustfmt.toml` present, so defaults apply).
- Windows-only Win32 FFI is gated with `#[cfg(windows)]`; non-Windows builds provide no-op stubs where needed.

### Python (build scripts)
- Shebang `#!/usr/bin/env python3`, `from __future__ import annotations`.
- Use `pathlib.Path`, type hints, `subprocess.run(cmd, check=True)`.
- Scripts resolve paths relative to `__file__` so they work from any CWD.
- Print commands being run (`print("$", " ".join(cmd))`) for traceability.

### Android
- Package `com.example.gtainfotainment`, activity `.MainActivity`.
- Radio images are converted from `assets/radio/*.webp` to `android/app/src/main/res/drawable-nodpi/*.png` via `convert_radio_images.py` (names lowercased/sanitized to be valid Android resource names).
- Map tiles live under `assets/map/<layer>/<zoom>/<zoom>,<y>,<x>.jpg` and are fetched separately.
- POI tiles under `assets/map/poi/<z>/<z>,<ty>,<tx>.json` (see `docs/poi-tile-plan.md`).

---

## Common Workflows

### Making a wire-protocol change
1. Edit `protocol/src/lib.rs` (`PcMsg` / `AndroidMsg`).
2. Update both consumers: `pc-server/src/main.rs` and `gta-asi/src/lib.rs`.
3. Add/update round-trip tests in `protocol` and serialization tests in `gta-asi`.
4. Run `cargo test --workspace` and `cargo build --workspace --release`.

### Changing telemetry/command UDP ports or addresses
- `protocol/src/lib.rs`: `pub const PORT: u16 = 7888;` (tablet TCP)
- `pc-server/src/main.rs`: `TELEMETRY_BIND_ADDR`, `COMMAND_TARGET_ADDR`
- `gta-asi/src/lib.rs`: `TELEMETRY_ADDR`, `COMMAND_BIND_ADDR`
Keep all three consistent.

### Releasing a new build
- `gta-asi`: `cargo build -p gta-asi --release` → `target/release/gta_asi.dll` → copy as `TapTetherInfotainment.asi` into GTA V folder (use `python build_gta_asi.py`).
- `pc-server`: `cargo run -p pc-server --release` (add `--` then `--log` to enable console logging).
- Android: `python build_android.py` (requires a connected device/emulator).

### Regenerating assets
- Radio icons: `python convert_radio_images.py` (requires Pillow: `PIL.Image`).
- POI data: `python generate_poi.py`.
- Map tiles: `python fetch_map_tiles.py`.

---

## Things to Watch Out For

- `.env`, `target/`, `*.log`, `__pycache__`, `android/build/`, `android/.gradle`, and `assets/map/*/` are gitignored — do not commit them.
- The `.asi` plugin only works in **GTA V Story Mode** with ScriptHookV. Never install it when launching GTA Online.
- `pc-server` binds UDP sockets on localhost; Windows firewall may prompt on first run.
- `adb reverse` must be active for the tablet to reach `pc-server` on `127.0.0.1:7888` over USB.
- `gta-asi` sends its unlock report ~every 15 s (300 ticks at 50 ms) so `pc-server` logs it even if the server starts after the game.
- Key simulation (Arrow Up / Escape) in `pc-server` is Windows-only via `user32::keybd_event`.
