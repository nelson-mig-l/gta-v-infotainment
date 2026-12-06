//! Standalone PC bridge for GTA V Infotainment.
//!
//! - Listens for Android connections on `127.0.0.1:7878` (with `adb reverse tcp:7878 tcp:7878`).
//! - Receives UDP telemetry from `gta-asi` on `127.0.0.1:7879` and forwards it to Android.
//! - Receives `SetRadio` commands from Android and forwards them to `gta-asi` on `127.0.0.1:7880`.
//! - Receives `OpenPhone` from Android and presses the game's phone key (Arrow Up) locally.

use crossterm::event::{self, Event, KeyCode, KeyModifiers};
use protocol::{read_msg, write_msg, AndroidMsg, PcMsg, PORT};
use serde::{Deserialize, Serialize};
use std::env;
use std::io;
use std::net::{Shutdown, TcpListener, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::process::Command;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const ADB_RETRY_SECS: u64 = 3;
const TELEMETRY_BIND_ADDR: &str = "127.0.0.1:7879";
const COMMAND_TARGET_ADDR: &str = "127.0.0.1:7880";

/// Set to `true` when the user passes `--log` on the command line.
/// When `false` (the default) the server logs nothing to the console.
static LOGGING: AtomicBool = AtomicBool::new(false);

/// Returns `true` when console logging was requested via `--log`.
fn log_enabled() -> bool {
    LOGGING.load(Ordering::Relaxed)
}

/// Prints an informational line to the console, but only when `--log` was passed.
fn log_line(text: &str) {
    if log_enabled() {
        println!("{text}");
    }
}

type ClientSlot = Arc<Mutex<Option<(u64, TcpStream)>>>;

#[derive(Deserialize, Debug, Clone)]
struct TelemetryPacket {
    x: f32,
    y: f32,
    heading: f32,
    in_vehicle: bool,
    radio: String,
    #[serde(default)]
    artist: String,
    #[serde(default)]
    track: String,
    #[serde(default)]
    route: Vec<[f32; 2]>,
    #[serde(default)]
    character: String,
}

#[derive(Serialize, Debug)]
#[serde(tag = "type", rename_all = "snake_case")]
enum CommandPacket<'a> {
    SetRadio { station: &'a str },
    Navigate { x: f32, y: f32 },
}

#[derive(Deserialize, Debug, Clone, PartialEq)]
struct UnlockReportEntry {
    id: String,
    name: String,
}

#[derive(Deserialize, Debug)]
struct UnlockReportPacket {
    #[serde(rename = "type")]
    kind: String,
    stations: Vec<UnlockReportEntry>,
}

/// Prints one wire message with its direction and the peer it belongs to.
/// Only prints when `--log` was passed on the command line.
fn log_msg(direction: &str, peer: &str, msg: &impl std::fmt::Debug) {
    if log_enabled() {
        println!("{direction} {peer}: {msg:?}");
    }
}

/// Arrow Up is GTA V's default keyboard binding for the phone.
#[cfg(windows)]
const VK_UP: u8 = 0x26;
#[cfg(windows)]
const SCAN_UP: u8 = 0x48;
#[cfg(windows)]
const VK_ESCAPE: u8 = 0x1B;
#[cfg(windows)]
const SCAN_ESCAPE: u8 = 0x01;
#[cfg(windows)]
const KEYEVENTF_EXTENDEDKEY: u32 = 0x0001;
#[cfg(windows)]
const KEYEVENTF_KEYUP: u32 = 0x0002;
/// Hold time so GTA V's per-frame input poll sees the press, in ms.
#[cfg(windows)]
const KEY_HOLD_MS: u64 = 40;

#[cfg(windows)]
#[link(name = "user32")]
extern "system" {
    /// Legacy Win32 injector; it feeds the same input queue as `SendInput`.
    fn keybd_event(b_vk: u8, b_scan: u8, dw_flags: u32, dw_extra_info: usize);
}

/// Presses Arrow Up on the focused window, which is how a player opens the in-game phone.
fn press_arrow_up() {
    #[cfg(windows)]
    unsafe {
        keybd_event(VK_UP, SCAN_UP, KEYEVENTF_EXTENDEDKEY, 0);
        thread::sleep(Duration::from_millis(KEY_HOLD_MS));
        keybd_event(VK_UP, SCAN_UP, KEYEVENTF_EXTENDEDKEY | KEYEVENTF_KEYUP, 0);
        log_line("Simulated Arrow Up (GTA V phone key).");
    }
    #[cfg(not(windows))]
    eprintln!("Simulating the phone key is only supported on Windows.");
}

/// Presses Escape on the focused window, which closes the in-game phone menu.
fn press_escape() {
    #[cfg(windows)]
    unsafe {
        keybd_event(VK_ESCAPE, SCAN_ESCAPE, 0, 0);
        thread::sleep(Duration::from_millis(KEY_HOLD_MS));
        keybd_event(VK_ESCAPE, SCAN_ESCAPE, KEYEVENTF_KEYUP, 0);
        log_line("Simulated Escape (close phone).");
    }
    #[cfg(not(windows))]
    eprintln!("Simulating Escape is only supported on Windows.");
}

fn find_adb() -> PathBuf {
    if let Ok(path) = env::var("ADB") {
        let p = PathBuf::from(path);
        if p.exists() {
            return p;
        }
    }
    let bundled = PathBuf::from("adb.bat");
    if bundled.exists() {
        return bundled;
    }
    PathBuf::from("adb")
}

fn run_adb_reverse(adb: &PathBuf) -> io::Result<()> {
    let port_spec = format!("tcp:{PORT}");
    let mut cmd = if adb.extension().and_then(|s| s.to_str()) == Some("bat") {
        let mut c = Command::new("cmd");
        c.args([
            "/c",
            &adb.to_string_lossy(),
            "reverse",
            &port_spec,
            &port_spec,
        ]);
        c
    } else {
        let mut c = Command::new(adb);
        c.args(["reverse", &port_spec, &port_spec]);
        c
    };
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    let status = cmd
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::other("adb reverse failed"))
    }
}

fn spawn_adb_watcher(slot: ClientSlot, running: Arc<AtomicBool>) {
    let adb = find_adb();
    thread::spawn(move || {
        while running.load(Ordering::Relaxed) {
            let connected = slot.lock().unwrap().is_some();
            if !connected {
                let _ = run_adb_reverse(&adb);
            }
            thread::sleep(Duration::from_secs(ADB_RETRY_SECS));
        }
    });
}

fn spawn_tcp_server(
    slot: ClientSlot,
    cmd_sock: UdpSocket,
    running: Arc<AtomicBool>,
) -> io::Result<()> {
    let listener = TcpListener::bind(("127.0.0.1", PORT))?;
    thread::spawn(move || {
        let mut next_id = 1u64;
        for incoming in listener.incoming() {
            if !running.load(Ordering::Relaxed) {
                break;
            }
            let Ok(mut stream) = incoming else {
                continue;
            };
            let _ = stream.set_nodelay(true);
            let Ok(write_half) = stream.try_clone() else {
                continue;
            };

            let conn_id = next_id;
            next_id += 1;

            {
                let mut guard = slot.lock().unwrap();
                if let Some((_, old)) = guard.take() {
                    let _ = old.shutdown(Shutdown::Both);
                }
                *guard = Some((conn_id, write_half));
            }

            {
                let mut guard = slot.lock().unwrap();
                if let Some((id, writer)) = guard.as_mut() {
                    let welcome = PcMsg::Welcome;
                    if *id == conn_id && write_msg(writer, &welcome).is_err() {
                        *guard = None;
                        continue;
                    }
                    log_msg("->", &format!("tablet #{conn_id}"), &welcome);
                }
            }
            log_line(&format!("Android tablet connected (#{conn_id})."));

            let slot_reader = Arc::clone(&slot);
            let cmd_sock_clone = cmd_sock.try_clone().expect("udp clone");
            thread::spawn(move || {
                loop {
                    match read_msg::<_, AndroidMsg>(&mut stream) {
                        Ok(msg) => {
                            log_msg("<-", &format!("tablet #{conn_id}"), &msg);
                            match msg {
                                AndroidMsg::SetRadio { station } => {
                                    let pkt = CommandPacket::SetRadio { station: &station };
                                    if let Ok(json) = serde_json::to_vec(&pkt) {
                                        if cmd_sock_clone
                                            .send_to(&json, COMMAND_TARGET_ADDR)
                                            .is_ok()
                                        {
                                            log_msg("->", "gta-asi", &pkt);
                                        }
                                    }
                                }
                                AndroidMsg::Navigate { x, y } => {
                                    let pkt = CommandPacket::Navigate { x, y };
                                    if let Ok(json) = serde_json::to_vec(&pkt) {
                                        if cmd_sock_clone
                                            .send_to(&json, COMMAND_TARGET_ADDR)
                                            .is_ok()
                                        {
                                            log_msg("->", "gta-asi", &pkt);
                                        }
                                    }
                                }
                                AndroidMsg::OpenPhone => press_arrow_up(),
                                AndroidMsg::Escape => press_escape(),
                            }
                        }
                        Err(err) => {
                            eprintln!("Client #{conn_id} read ended: {err}");
                            break;
                        }
                    }
                }
                let mut guard = slot_reader.lock().unwrap();
                if guard.as_ref().is_some_and(|(id, _)| *id == conn_id) {
                    *guard = None;
                    log_line(&format!("Android tablet disconnected (#{conn_id})."));
                }
            });
        }
    });
    Ok(())
}

fn spawn_telemetry_listener(slot: ClientSlot, running: Arc<AtomicBool>) {
    thread::spawn(move || {
        let sock = match UdpSocket::bind(TELEMETRY_BIND_ADDR) {
            Ok(s) => s,
            Err(err) => {
                eprintln!("Failed to bind telemetry UDP {TELEMETRY_BIND_ADDR}: {err}");
                return;
            }
        };
        let _ = sock.set_read_timeout(Some(Duration::from_millis(200)));
        let mut buf = [0u8; 65535];
        // gta-asi re-sends its unlock report, so only log it when the list changes.
        let mut last_unlock_report: Option<Vec<UnlockReportEntry>> = None;

        while running.load(Ordering::Relaxed) {
            let Ok((len, _)) = sock.recv_from(&mut buf) else {
                continue;
            };

            let Ok(pkt) = serde_json::from_slice::<TelemetryPacket>(&buf[..len]) else {
                if let Ok(report) = serde_json::from_slice::<UnlockReportPacket>(&buf[..len]) {
                    if report.kind == "radio_unlocked"
                        && last_unlock_report.as_ref() != Some(&report.stations)
                    {
                        log_line(&format!(
                            "gta-asi unlocked {} radio stations:",
                            report.stations.len()
                        ));
                        for station in &report.stations {
                            log_line(&format!("  {:<32} {}", station.id, station.name));
                        }
                        last_unlock_report = Some(report.stations);
                    }
                }
                continue;
            };
            log_msg("<-", "gta-asi", &pkt);

            let msg = PcMsg::Telemetry {
                x: pkt.x,
                y: pkt.y,
                heading: pkt.heading,
                in_vehicle: pkt.in_vehicle,
                radio: pkt.radio,
                artist: pkt.artist,
                track: pkt.track,
                route: pkt.route,
                character: pkt.character,
            };

            let mut guard = slot.lock().unwrap();
            if let Some((_, writer)) = guard.as_mut() {
                if write_msg(writer, &msg).is_err() {
                    *guard = None;
                } else {
                    log_msg("->", "tablet", &msg);
                }
            }
        }
    });
}

fn main() -> Result<(), Box<dyn std::error::Error>> {
    // `--log` (or `-l`) enables console logging. Without it nothing is logged.
    for arg in env::args().skip(1) {
        if arg == "--log" || arg == "-l" {
            LOGGING.store(true, Ordering::Relaxed);
        }
    }

    let running = Arc::new(AtomicBool::new(true));
    let slot: ClientSlot = Arc::new(Mutex::new(None));
    let cmd_sock = UdpSocket::bind("127.0.0.1:0")?;

    spawn_tcp_server(Arc::clone(&slot), cmd_sock, Arc::clone(&running))?;
    spawn_adb_watcher(Arc::clone(&slot), Arc::clone(&running));
    spawn_telemetry_listener(Arc::clone(&slot), Arc::clone(&running));

    log_line("GTA V Infotainment PC server running.");
    log_line(&format!("  Tablet TCP  : 127.0.0.1:{PORT}"));
    log_line(&format!("  Telemetry in: {TELEMETRY_BIND_ADDR}"));
    log_line(&format!("  Command out : {COMMAND_TARGET_ADDR}"));
    log_line("Press Esc or Ctrl+C to quit.");

    while running.load(Ordering::Relaxed) {
        if event::poll(Duration::from_millis(100))? {
            if let Event::Key(key) = event::read()? {
                let is_ctrl_c =
                    key.code == KeyCode::Char('c') && key.modifiers.contains(KeyModifiers::CONTROL);
                if key.code == KeyCode::Esc || is_ctrl_c {
                    running.store(false, Ordering::Relaxed);
                }
            }
        }
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_unlock_report_from_gta_asi() {
        let json = r#"{"type":"radio_unlocked","stations":[{"id":"RADIO_21_DLC_XM17","name":"Blonded Los Santos 97.8 FM"}]}"#;
        let report: UnlockReportPacket = serde_json::from_str(json).unwrap();
        assert_eq!(report.kind, "radio_unlocked");
        assert_eq!(
            report.stations,
            vec![UnlockReportEntry {
                id: "RADIO_21_DLC_XM17".to_owned(),
                name: "Blonded Los Santos 97.8 FM".to_owned(),
            }]
        );
    }
}
