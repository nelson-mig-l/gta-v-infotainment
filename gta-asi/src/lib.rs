//! GTA V Story Mode ScriptHookV `.asi` plugin written in Rust.
//!
//! Build with `cargo build -p gta-asi --release`, rename `target/release/gta_asi.dll` to
//! `TapTetherInfotainment.asi`, and place it in your GTA V directory alongside `ScriptHookV.dll`.
//!
//! Besides streaming telemetry and applying `set_radio` commands, the plugin unlocks the
//! GTA Online-exclusive radio stations in Story Mode via `LOCK_RADIO_STATION` and announces the
//! unlocked list to `pc-server`, which prints it to its console.

#![allow(non_snake_case)]

use serde::{Deserialize, Serialize};
use std::ffi::{c_void, CStr, CString};
use std::net::UdpSocket;
use std::os::raw::c_char;
use std::panic::catch_unwind;
use std::sync::atomic::{AtomicUsize, Ordering};

const TELEMETRY_ADDR: &str = "127.0.0.1:7879";
const COMMAND_BIND_ADDR: &str = "127.0.0.1:7880";
const TICK_MS: u32 = 50;
/// Re-announce the unlocked stations every ~15 s so `pc-server` logs them even when it starts late.
const UNLOCK_REPORT_INTERVAL_TICKS: u32 = 300;

const DLL_PROCESS_DETACH: u32 = 0;
const DLL_PROCESS_ATTACH: u32 = 1;

// GTA V Native hashes - https://alloc8or.re/gta5/nativedb/
const NATIVE_PLAYER_PED_ID: u64 = 0xD80958FC74E988A6;
const NATIVE_GET_ENTITY_COORDS: u64 = 0x3FEF770D40960D5A;
const NATIVE_GET_ENTITY_HEADING: u64 = 0xE83D4F9BA2A38914;
const NATIVE_IS_PED_IN_ANY_VEHICLE: u64 = 0x997ABD671D25CA0B;
const NATIVE_GET_VEHICLE_PED_IS_IN: u64 = 0x9A9112A0FE9A4713;
const NATIVE_GET_PLAYER_RADIO_STATION_NAME: u64 = 0xF6D733C32076AD03;
const NATIVE_GET_AUDIBLE_MUSIC_TRACK_TEXT_ID: u64 = 0x50B196FC9ED6545B;
const NATIVE_GET_LABEL_TEXT: u64 = 0x7B5280EBA9840C72;
const NATIVE_SET_RADIO_TO_STATION_NAME: u64 = 0xC69EDA28699D5107;
const NATIVE_SET_VEH_RADIO_STATION: u64 = 0x1B9C0099CB942AC6;
const NATIVE_GET_ENTITY_MODEL: u64 = 0x9F47B058362C84B5;
const NATIVE_GET_HASH_KEY: u64 = 0xD24D37CC275948CC;
// void LOCK_RADIO_STATION(char* radioStationName, BOOL toggle)
const NATIVE_LOCK_RADIO_STATION: u64 = 0x477D9DB48F889591;
const NATIVE_GET_POS_ALONG_GPS_TYPE_ROUTE: u64 = 0xF3162836C28F9DA5;
const NATIVE_IS_WAYPOINT_ACTIVE: u64 = 0x1DD1F58F493F1DA5;
const NATIVE_SET_NEW_WAYPOINT: u64 = 0xFE43368D2AA4F2FC;

/// A radio station that Rockstar's Story Mode scripts hide from the radio wheel.
struct HiddenStation {
    id: &'static str,
    name: &'static str,
}

const HIDDEN_RADIO_STATIONS: &[HiddenStation] = &[
    HiddenStation {
        id: "RADIO_21_DLC_XM17",
        name: "Blonded Los Santos 97.8 FM",
    },
    HiddenStation {
        id: "RADIO_22_DLC_BATTLE_MIX1_RADIO",
        name: "Los Santos Underground Radio",
    },
    HiddenStation {
        id: "RADIO_23_DLC_XM19_RADIO",
        name: "iFruit Radio",
    },
    HiddenStation {
        id: "RADIO_27_DLC_PRHEI4",
        name: "Still Slipping Los Santos",
    },
    HiddenStation {
        id: "RADIO_34_DLC_HEI4_KULT",
        name: "Kult FM",
    },
    HiddenStation {
        id: "RADIO_35_DLC_HEI4_MLR",
        name: "The Music Locker",
    },
    HiddenStation {
        id: "RADIO_36_AUDIOPLAYER",
        name: "Media Player",
    },
    HiddenStation {
        id: "RADIO_37_MOTOMAMI",
        name: "MOTOMAMI Los Santos",
    },
];

/// Ped model names of the three Story Mode protagonists, resolved to hashes at startup.
const MICHAEL_MODEL_NAME: &str = "player_zero";
const FRANKLIN_MODEL_NAME: &str = "player_one";
const TREVOR_MODEL_NAME: &str = "player_two";

static MODULE_HANDLE: AtomicUsize = AtomicUsize::new(0);

/// Model hashes of the three protagonists; 0 when the name could not be hashed.
struct ProtagonistModels {
    michael: u32,
    franklin: u32,
    trevor: u32,
}

#[derive(Serialize)]
struct TelemetryPacket {
    x: f32,
    y: f32,
    heading: f32,
    in_vehicle: bool,
    radio: String,
    artist: String,
    track: String,
    /// Active GPS route polyline as `[x, y]` world points, empty when none.
    route: Vec<[f32; 2]>,
    /// Active protagonist: `franklin`, `michael`, `trevor`, or `unknown`.
    character: &'static str,
}

#[derive(Serialize)]
struct UnlockReportEntry<'a> {
    id: &'a str,
    name: &'a str,
}

#[derive(Serialize)]
struct UnlockReport<'a> {
    r#type: &'a str,
    stations: Vec<UnlockReportEntry<'a>>,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
enum CommandPacket {
    SetRadio { station: String },
    Navigate { x: f32, y: f32 },
}

#[cfg(windows)]
#[link(name = "kernel32")]
extern "system" {
    fn DisableThreadLibraryCalls(hLibModule: *mut c_void) -> i32;
    fn GetModuleHandleA(lpModuleName: *const c_char) -> *mut c_void;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *mut c_void;
}

type ScriptRegisterFn = unsafe extern "C" fn(*mut c_void, extern "C" fn());
type ScriptUnregisterFn = unsafe extern "C" fn(*mut c_void);
type ScriptWaitFn = unsafe extern "C" fn(u32);
type NativeInitFn = unsafe extern "C" fn(u64);
type NativePush64Fn = unsafe extern "C" fn(u64);
type NativeCallFn = unsafe extern "C" fn() -> *mut u64;

struct ScriptHook {
    wait: ScriptWaitFn,
    native_init: NativeInitFn,
    native_push64: NativePush64Fn,
    native_call: NativeCallFn,
}

#[cfg(windows)]
unsafe fn get_proc<T>(module: *mut c_void, name: &[u8]) -> Option<T> {
    let ptr = GetProcAddress(module, name.as_ptr() as *const c_char);
    if ptr.is_null() {
        None
    } else {
        Some(std::mem::transmute_copy(&ptr))
    }
}

#[cfg(windows)]
unsafe fn load_scripthook() -> Option<ScriptHook> {
    let module = GetModuleHandleA(b"ScriptHookV.dll\0".as_ptr() as *const c_char);
    if module.is_null() {
        return None;
    }
    Some(ScriptHook {
        wait: get_proc(module, b"?scriptWait@@YAXK@Z\0")
            .or_else(|| get_proc(module, b"scriptWait\0"))?,
        native_init: get_proc(module, b"?nativeInit@@YAX_K@Z\0")
            .or_else(|| get_proc(module, b"nativeInit\0"))?,
        native_push64: get_proc(module, b"?nativePush64@@YAX_K@Z\0")
            .or_else(|| get_proc(module, b"nativePush64\0"))?,
        native_call: get_proc(module, b"?nativeCall@@YAPEA_KXZ\0")
            .or_else(|| get_proc(module, b"nativeCall\0"))?,
    })
}

#[cfg(windows)]
#[no_mangle]
pub extern "system" fn DllMain(
    hinst_dll: *mut c_void,
    fdw_reason: u32,
    _lpv_reserved: *mut c_void,
) -> i32 {
    unsafe {
        match fdw_reason {
            DLL_PROCESS_ATTACH => {
                DisableThreadLibraryCalls(hinst_dll);
                MODULE_HANDLE.store(hinst_dll as usize, Ordering::SeqCst);
                let module = GetModuleHandleA(b"ScriptHookV.dll\0".as_ptr() as *const c_char);
                if !module.is_null() {
                    if let Some(register) = get_proc::<ScriptRegisterFn>(
                        module,
                        b"?scriptRegister@@YAXPEAUHINSTANCE__@@P6AXXZ@Z\0",
                    )
                    .or_else(|| get_proc(module, b"scriptRegister\0"))
                    {
                        register(hinst_dll, script_main);
                    }
                }
            }
            DLL_PROCESS_DETACH => {
                let module = GetModuleHandleA(b"ScriptHookV.dll\0".as_ptr() as *const c_char);
                if !module.is_null() {
                    if let Some(unregister) = get_proc::<ScriptUnregisterFn>(
                        module,
                        b"?scriptUnregister@@YAXPEAUHINSTANCE__@@@Z\0",
                    )
                    .or_else(|| get_proc(module, b"scriptUnregister\0"))
                    {
                        let handle = MODULE_HANDLE.load(Ordering::SeqCst) as *mut c_void;
                        unregister(handle);
                    }
                }
            }
            _ => {}
        }
    }
    1
}

#[cfg(not(windows))]
extern "C" fn script_main() {}

#[cfg(windows)]
extern "C" fn script_main() {
    let _ = catch_unwind(|| unsafe {
        let Some(sh) = load_scripthook() else {
            return;
        };

        let tx = UdpSocket::bind("127.0.0.1:0").ok();
        if let Some(ref sock) = tx {
            let _ = sock.set_nonblocking(true);
        }

        let rx = UdpSocket::bind(COMMAND_BIND_ADDR).ok();
        if let Some(ref sock) = rx {
            let _ = sock.set_nonblocking(true);
        }

        let mut buf = [0u8; 1024];
        let stations: Vec<CString> = HIDDEN_RADIO_STATIONS
            .iter()
            .filter_map(|station| CString::new(station.id).ok())
            .collect();
        let report = UnlockReport {
            r#type: "radio_unlocked",
            stations: HIDDEN_RADIO_STATIONS
                .iter()
                .map(|station| UnlockReportEntry {
                    id: station.id,
                    name: station.name,
                })
                .collect(),
        };

        // Story Mode hides the GTA Online-only stations; show them once at startup.
        unlock_radio_stations(&sh, &stations);

        let models = ProtagonistModels {
            michael: call_get_hash_key(&sh, MICHAEL_MODEL_NAME),
            franklin: call_get_hash_key(&sh, FRANKLIN_MODEL_NAME),
            trevor: call_get_hash_key(&sh, TREVOR_MODEL_NAME),
        };

        let mut ticks: u32 = 0;
        let mut cached_route: Vec<[f32; 2]> = Vec::new();

        loop {
            if ticks % UNLOCK_REPORT_INTERVAL_TICKS == 0 {
                if let Some(ref sock) = tx {
                    if let Ok(json) = serde_json::to_vec(&report) {
                        let _ = sock.send_to(&json, TELEMETRY_ADDR);
                    }
                }
            }
            ticks = ticks.wrapping_add(1);

            // Refresh the active GPS route occasionally; sampling every tick is wasteful.
            if ticks % 20 == 0 {
                cached_route = call_gps_route(&sh);
            }

            let ped = call_player_ped_id(&sh);
            let (x, y) = call_get_entity_coords(&sh, ped);
            let heading = call_get_entity_heading(&sh, ped);
            let in_vehicle = call_is_ped_in_any_vehicle(&sh, ped);
            let radio = call_get_player_radio_station_name(&sh);
            let (artist, track) = call_radio_track_info(&sh);
            let character = call_character(&sh, &models, ped);

            if let Some(ref sock) = tx {
                let packet = TelemetryPacket {
                    x,
                    y,
                    heading,
                    in_vehicle,
                    radio,
                    artist,
                    track,
                    route: cached_route.clone(),
                    character,
                };
                if let Ok(json) = serde_json::to_vec(&packet) {
                    let _ = sock.send_to(&json, TELEMETRY_ADDR);
                }
            }

            if let Some(ref sock) = rx {
                while let Ok((len, _)) = sock.recv_from(&mut buf) {
                    if let Ok(cmd) = serde_json::from_slice::<CommandPacket>(&buf[..len]) {
                        match cmd {
                            CommandPacket::SetRadio { station } => {
                                apply_radio_station(&sh, ped, in_vehicle, &station);
                            }
                            CommandPacket::Navigate { x, y } => {
                                set_waypoint(&sh, x, y);
                            }
                        }
                    }
                }
            }

            (sh.wait)(TICK_MS);
        }
    });
}

#[cfg(windows)]
unsafe fn call_player_ped_id(sh: &ScriptHook) -> i32 {
    (sh.native_init)(NATIVE_PLAYER_PED_ID);
    let ret = (sh.native_call)();
    *(ret as *const i32)
}

#[cfg(windows)]
unsafe fn call_get_entity_coords(sh: &ScriptHook, entity: i32) -> (f32, f32) {
    (sh.native_init)(NATIVE_GET_ENTITY_COORDS);
    (sh.native_push64)(entity as u64);
    (sh.native_push64)(1); // alive = true
    let ret = (sh.native_call)();
    let x = *(ret.add(0) as *const f32);
    let y = *(ret.add(1) as *const f32);
    (x, y)
}

#[cfg(windows)]
unsafe fn call_get_entity_heading(sh: &ScriptHook, entity: i32) -> f32 {
    (sh.native_init)(NATIVE_GET_ENTITY_HEADING);
    (sh.native_push64)(entity as u64);
    let ret = (sh.native_call)();
    *(ret as *const f32)
}

#[cfg(windows)]
unsafe fn call_is_ped_in_any_vehicle(sh: &ScriptHook, ped: i32) -> bool {
    (sh.native_init)(NATIVE_IS_PED_IN_ANY_VEHICLE);
    (sh.native_push64)(ped as u64);
    (sh.native_push64)(0); // atGetIn = false
    let ret = (sh.native_call)();
    (*ret & 0xFF) != 0
}

#[cfg(windows)]
unsafe fn call_lock_radio_station(sh: &ScriptHook, station: &CStr, locked: bool) {
    (sh.native_init)(NATIVE_LOCK_RADIO_STATION);
    (sh.native_push64)(station.as_ptr() as u64);
    (sh.native_push64)(locked as u64);
    let _ = (sh.native_call)();
}

/// Shows the Story Mode-hidden stations on the radio wheel (`locked = false`).
#[cfg(windows)]
unsafe fn unlock_radio_stations(sh: &ScriptHook, stations: &[CString]) {
    for station in stations {
        call_lock_radio_station(sh, station.as_c_str(), false);
    }
}

#[cfg(windows)]
unsafe fn call_get_hash_key(sh: &ScriptHook, name: &str) -> u32 {
    let Ok(c_name) = CString::new(name) else {
        return 0;
    };
    (sh.native_init)(NATIVE_GET_HASH_KEY);
    (sh.native_push64)(c_name.as_ptr() as u64);
    let ret = (sh.native_call)();
    *(ret as *const u32)
}

#[cfg(windows)]
unsafe fn call_get_entity_model(sh: &ScriptHook, entity: i32) -> u32 {
    (sh.native_init)(NATIVE_GET_ENTITY_MODEL);
    (sh.native_push64)(entity as u64);
    let ret = (sh.native_call)();
    *(ret as *const u32)
}

/// Which protagonist is being played, derived from the player ped's model.
#[cfg(windows)]
unsafe fn call_character(sh: &ScriptHook, models: &ProtagonistModels, ped: i32) -> &'static str {
    let model = call_get_entity_model(sh, ped);
    if models.franklin != 0 && model == models.franklin {
        "franklin"
    } else if models.michael != 0 && model == models.michael {
        "michael"
    } else if models.trevor != 0 && model == models.trevor {
        "trevor"
    } else {
        "unknown"
    }
}

#[cfg(windows)]
unsafe fn call_get_player_radio_station_name(sh: &ScriptHook) -> String {
    (sh.native_init)(NATIVE_GET_PLAYER_RADIO_STATION_NAME);
    let ret = (sh.native_call)();
    let ptr = *ret as *const c_char;
    if ptr.is_null() {
        return "OFF".to_owned();
    }
    CStr::from_ptr(ptr).to_string_lossy().into_owned()
}

#[cfg(windows)]
unsafe fn call_radio_track_info(sh: &ScriptHook) -> (String, String) {
    let track_id = call_get_audible_music_track_text_id(sh);
    if track_id == 0 {
        return (String::new(), String::new());
    }
    let artist = call_get_label_text(sh, &format!("{}A", track_id));
    let track = call_get_label_text(sh, &format!("{}S", track_id));
    (artist, track)
}

#[cfg(windows)]
unsafe fn call_get_audible_music_track_text_id(sh: &ScriptHook) -> i32 {
    (sh.native_init)(NATIVE_GET_AUDIBLE_MUSIC_TRACK_TEXT_ID);
    let ret = (sh.native_call)();
    *(ret as *const i32)
}

#[cfg(windows)]
unsafe fn call_get_label_text(sh: &ScriptHook, label: &str) -> String {
    let Ok(c_label) = CString::new(label) else {
        return String::new();
    };
    (sh.native_init)(NATIVE_GET_LABEL_TEXT);
    (sh.native_push64)(c_label.as_ptr() as u64);
    let ret = (sh.native_call)();
    let ptr = *ret as *const c_char;
    if ptr.is_null() {
        return String::new();
    }
    CStr::from_ptr(ptr).to_string_lossy().into_owned()
}

/// Samples the active player waypoint GPS route into world-space points.
#[cfg(windows)]
unsafe fn call_gps_route(sh: &ScriptHook) -> Vec<[f32; 2]> {
    if !call_is_waypoint_active(sh) {
        return Vec::new();
    }

    let mut points = Vec::new();
    let mut last: Option<(f32, f32)> = None;
    const STEP: f32 = 25.0;
    const MAX_DISTANCE: f32 = 2000.0;
    let steps = (MAX_DISTANCE / STEP) as usize;
    for i in 1..=steps {
        let distance = i as f32 * STEP;
        match call_pos_along_route(sh, true, distance, 0) {
            Some((x, y)) => {
                if x == 0.0 && y == 0.0 {
                    break;
                }
                let keep = last
                    .map(|(lx, ly)| {
                        let dx = x - lx;
                        let dy = y - ly;
                        dx * dx + dy * dy > 0.25
                    })
                    .unwrap_or(true);
                if keep {
                    points.push([x, y]);
                    last = Some((x, y));
                }
            }
            None => break,
        }
    }
    points
}

#[cfg(windows)]
unsafe fn call_is_waypoint_active(sh: &ScriptHook) -> bool {
    (sh.native_init)(NATIVE_IS_WAYPOINT_ACTIVE);
    let ret = (sh.native_call)();
    if ret.is_null() {
        return false;
    }
    (*ret & 0xFF) != 0
}

#[cfg(windows)]
unsafe fn call_pos_along_route(
    sh: &ScriptHook,
    start_at_player: bool,
    distance: f32,
    slot: i32,
) -> Option<(f32, f32)> {
    // GTA V writes this Vector3 into a 24-byte padded buffer: floats at offsets 0, 8, 16.
    let mut pos = [0f32; 6];
    (sh.native_init)(NATIVE_GET_POS_ALONG_GPS_TYPE_ROUTE);
    (sh.native_push64)(pos.as_mut_ptr() as u64);
    (sh.native_push64)(start_at_player as u64);
    (sh.native_push64)(distance.to_bits() as u64);
    (sh.native_push64)(slot as u64);
    let ret = (sh.native_call)();
    if ret.is_null() {
        return None;
    }
    if (*ret & 0xFF) == 0 {
        return None;
    }
    if !pos[0].is_finite() || !pos[2].is_finite() {
        return None;
    }
    Some((pos[0], pos[2]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn telemetry_includes_character_for_pc_server() {
        let packet = TelemetryPacket {
            x: 1.5,
            y: -2.5,
            heading: 90.0,
            in_vehicle: true,
            radio: "RADIO_01_CLASS_ROCK".to_owned(),
            artist: "Artist".to_owned(),
            track: "Track".to_owned(),
            route: Vec::new(),
            character: "trevor",
        };
        assert_eq!(
            serde_json::to_string(&packet).unwrap(),
            r#"{"x":1.5,"y":-2.5,"heading":90.0,"in_vehicle":true,"radio":"RADIO_01_CLASS_ROCK","artist":"Artist","track":"Track","route":[],"character":"trevor"}"#
        );
    }

    #[test]
    fn unlock_report_matches_pc_server_wire_format() {
        let report = UnlockReport {
            r#type: "radio_unlocked",
            stations: vec![UnlockReportEntry {
                id: "RADIO_21_DLC_XM17",
                name: "Blonded Los Santos 97.8 FM",
            }],
        };
        assert_eq!(
            serde_json::to_string(&report).unwrap(),
            r#"{"type":"radio_unlocked","stations":[{"id":"RADIO_21_DLC_XM17","name":"Blonded Los Santos 97.8 FM"}]}"#
        );
    }
}

#[cfg(windows)]
unsafe fn set_waypoint(sh: &ScriptHook, x: f32, y: f32) {
    (sh.native_init)(NATIVE_SET_NEW_WAYPOINT);
    (sh.native_push64)(x.to_bits() as u64);
    (sh.native_push64)(y.to_bits() as u64);
    let _ = (sh.native_call)();
}

#[cfg(windows)]
unsafe fn apply_radio_station(sh: &ScriptHook, ped: i32, in_vehicle: bool, station: &str) {
    let Ok(c_station) = CString::new(station) else {
        return;
    };
    if in_vehicle {
        (sh.native_init)(NATIVE_GET_VEHICLE_PED_IS_IN);
        (sh.native_push64)(ped as u64);
        (sh.native_push64)(0);
        let veh = *((sh.native_call)() as *const i32);
        if veh != 0 {
            (sh.native_init)(NATIVE_SET_VEH_RADIO_STATION);
            (sh.native_push64)(veh as u64);
            (sh.native_push64)(c_station.as_ptr() as u64);
            let _ = (sh.native_call)();
            return;
        }
    }
    (sh.native_init)(NATIVE_SET_RADIO_TO_STATION_NAME);
    (sh.native_push64)(c_station.as_ptr() as u64);
    let _ = (sh.native_call)();
}
