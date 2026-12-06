# Unlocking GTA Online Radio Stations in GTA V Single Player (Rust & C# Guide)

## Overview
GTA V contains the audio files for GTA Online-exclusive radio stations locally, but Rockstar's single-player initialization scripts explicitly hide them from the radio wheel using the native function `LOCK_RADIO_STATION`. Calling this native function with `false` for each hidden station ID unlocks them in Story Mode.

> **Important Note:** Always remove Script Hook V and custom `.asi` or `.cs`/`.dll` scripts from your GTA V directory before launching **GTA Online** to avoid bans or crashes.

---

## Native Function & Station IDs

* **Native Function:** `LOCK_RADIO_STATION`
* **64-bit Hash:** `0x477D9DB48F889591`
* **Signature:** `void LOCK_RADIO_STATION(char* radioStationName, BOOL toggle)` (`false` / `0` unlocks the station; `true` / `1` hides it)
* **Reference Sources:**
  * alloc8or's GTA V NativeDB (`alloc8or/gta5-nativedb-data`)
  * Cfx.re / FiveM Native Reference
  * ScriptHookVDotNet (`GTA.Game.UnlockRadioStation`)

### Online-Exclusive Station Internal Names
| Internal Station ID | In-Game Station Name |
| :--- | :--- |
| `RADIO_21_DLC_XM17` | Blonded Los Santos 97.8 FM |
| `RADIO_22_DLC_BATTLE_MIX1_RADIO` | Los Santos Underground Radio |
| `RADIO_23_DLC_XM19_RADIO` | iFruit Radio |
| `RADIO_27_DLC_PRHEI4` | Still Slipping Los Santos |
| `RADIO_34_DLC_HEI4_KULT` | Kult FM |
| `RADIO_35_DLC_HEI4_MLR` | The Music Locker |
| `RADIO_36_AUDIOPLAYER` | Media Player |
| `RADIO_37_MOTOMAMI` | MOTOMAMI Los Santos |

---

## Option 1: Rust ASI Mod (via Script Hook V)

An `.asi` plugin is a standard Windows `cdylib` DLL loaded by Script Hook V.

### 1. `../Cargo.toml`
```toml
[package]
name = "gta_online_radio"
version = "0.1.0"
edition = "2021"

[lib]
crate-type = ["cdylib"]

[dependencies]
scripthookv = { git = "https://github.com/Alex106/scripthookv-rs" }
windows-sys = { version = "0.59", features = ["Win32_Foundation", "Win32_System_SystemServices"] }
```

### 2. `src/lib.rs`
```rust
use scripthookv::{native_call, script_register, script_unregister, script_wait};
use std::ffi::{c_void, CString};
use windows_sys::Win32::Foundation::{BOOL, HINSTANCE, TRUE};
use windows_sys::Win32::System::SystemServices::{DLL_PROCESS_ATTACH, DLL_PROCESS_DETACH};

const LOCK_RADIO_STATION: u64 = 0x477D9DB48F889591;

const ONLINE_STATIONS: &[&str] = &[
    "RADIO_21_DLC_XM17",              // Blonded Los Santos 97.8 FM
    "RADIO_22_DLC_BATTLE_MIX1_RADIO", // Los Santos Underground Radio
    "RADIO_23_DLC_XM19_RADIO",        // iFruit Radio
    "RADIO_27_DLC_PRHEI4",            // Still Slipping Los Santos
    "RADIO_34_DLC_HEI4_KULT",         // Kult FM
    "RADIO_35_DLC_HEI4_MLR",          // The Music Locker
    "RADIO_36_AUDIOPLAYER",           // Media Player
    "RADIO_37_MOTOMAMI",              // MOTOMAMI Los Santos
];

extern "C" fn script_main() {
    let c_stations: Vec<CString> = ONLINE_STATIONS
        .iter()
        .map(|&s| CString::new(s).unwrap())
        .collect();

    loop {
        for station in &c_stations {
            unsafe {
                // Arg 1: station name (*const i8), Arg 2: lock (0 = false)
                native_call!(LOCK_RADIO_STATION, station.as_ptr(), 0u64);
            }
        }
        script_wait(1000);
    }
}

#[no_mangle]
pub unsafe extern "system" fn DllMain(
    hinst: HINSTANCE,
    reason: u32,
    _reserved: *mut c_void,
) -> BOOL {
    match reason {
        DLL_PROCESS_ATTACH => {
            script_register(hinst as _, script_main);
        }
        DLL_PROCESS_DETACH => {
            script_unregister(hinst as _);
        }
        _ => {}
    }
    TRUE
}
```

### 3. Build & Install
1. Place `ScriptHookV.lib` from the **Script Hook V SDK** into your project root (or pass `-L /path/to/sdk/lib` via `RUSTFLAGS`). Ensure you use the Enhanced SDK if playing GTA V Enhanced.
2. Build the DLL:
   ```bash
   cargo build --release --target x86_64-pc-windows-msvc
   ```
3. Rename `target/x86_64-pc-windows-msvc/release/gta_online_radio.dll` to `gta_online_radio.asi`.
4. Copy `gta_online_radio.asi` into your GTA V root folder alongside `ScriptHookV.dll` and `dinput8.dll`.

---

## Option 2: C# Script (via ScriptHookVDotNet)

If you prefer not to compile a native binary, ScriptHookVDotNet compiles `.cs` scripts on the fly.

1. Install **Script Hook V** and **ScriptHookVDotNet** (or **SHVDN Enhanced** for GTA V Enhanced) into your GTA V root folder.
2. Save the following as `scripts/UnlockOnlineRadio.cs`:

```csharp
using GTA;
using GTA.Native;
using System;

public class UnlockOnlineRadio : Script
{
    private readonly string[] onlineStations = new string[]
    {
        "RADIO_21_DLC_XM17",              // Blonded Los Santos 97.8 FM
        "RADIO_22_DLC_BATTLE_MIX1_RADIO", // Los Santos Underground Radio
        "RADIO_23_DLC_XM19_RADIO",        // iFruit Radio
        "RADIO_27_DLC_PRHEI4",            // Still Slipping Los Santos
        "RADIO_34_DLC_HEI4_KULT",         // Kult FM
        "RADIO_35_DLC_HEI4_MLR",          // The Music Locker
        "RADIO_36_AUDIOPLAYER",           // Media Player
        "RADIO_37_MOTOMAMI"               // MOTOMAMI Los Santos
    };

    public UnlockOnlineRadio()
    {
        Tick += OnTick;
    }

    private void OnTick(object sender, EventArgs e)
    {
        foreach (string station in onlineStations)
        {
            Function.Call(Hash.LOCK_RADIO_STATION, station, false);
        }
    }
}
```

---

## Alternative Open-Source Options
* **AUX Radio (`timoncool/aux-radio`):** Open-source mod for GTA V Enhanced that integrates Spotify, foobar2000, VLC, or a browser directly into the in-game radio wheel.
* **Web Radio Players (`HintSystem/GTA-V-Radio`, `ykapf/GTAV-Radio`):** Open-source browser recreations of the GTA V and GTA Online radio stations that require no game modifications.
