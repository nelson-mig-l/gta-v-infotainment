use serde::{de::DeserializeOwned, Deserialize, Serialize};
use std::io::{self, Read, Write};

/// TCP port used on the PC and, through `adb reverse`, on Android.
pub const PORT: u16 = 7888;

/// Maximum size of one JSON frame.
const MAX_FRAME: usize = 1_000_000;

/// Messages sent from the PC to Android.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum PcMsg {
    /// Sent after a connection is accepted to confirm the PC server is present.
    Welcome,
    /// Live vehicle/player telemetry from GTA V.
    Telemetry {
        x: f32,
        y: f32,
        heading: f32,
        in_vehicle: bool,
        radio: String,
        /// Currently playing artist, if available.
        artist: String,
        /// Currently playing track name, if available.
        track: String,
        /// Active GPS route polyline as `[x, y]` world points, empty when none.
        route: Vec<[f32; 2]>,
        /// Active protagonist (`franklin`, `michael`, `trevor`, or `unknown`).
        character: String,
    },
}

/// Messages sent from Android to the PC.
#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum AndroidMsg {
    /// Request to switch to the given GTA V internal radio station name.
    SetRadio { station: String },
    /// Request to open the in-game phone (the PC presses the game's phone key for us).
    OpenPhone,
    /// Request to send an Escape key press (e.g. to close the in-game phone).
    Escape,
    /// Request to set the in-game GPS waypoint (destination) to the given world coordinates.
    Navigate { x: f32, y: f32 },
}

/// Writes a frame: a 4-byte little-endian JSON length followed by the JSON bytes.
pub fn write_msg<W: Write, T: Serialize>(writer: &mut W, msg: &T) -> io::Result<()> {
    let json = serde_json::to_vec(msg)
        .map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))?;
    if json.len() > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "frame too large",
        ));
    }
    let length = u32::try_from(json.len()).map_err(|_| {
        io::Error::new(
            io::ErrorKind::InvalidInput,
            "frame length exceeds protocol limit",
        )
    })?;
    writer.write_all(&length.to_le_bytes())?;
    writer.write_all(&json)?;
    writer.flush()
}

/// Reads and decodes one length-prefixed JSON frame.
pub fn read_msg<R: Read, T: DeserializeOwned>(reader: &mut R) -> io::Result<T> {
    let mut length_bytes = [0u8; 4];
    reader.read_exact(&mut length_bytes)?;
    let length = u32::from_le_bytes(length_bytes) as usize;
    if length > MAX_FRAME {
        return Err(io::Error::new(
            io::ErrorKind::InvalidData,
            "frame too large",
        ));
    }

    let mut json = vec![0u8; length];
    reader.read_exact(&mut json)?;
    serde_json::from_slice(&json).map_err(|error| io::Error::new(io::ErrorKind::InvalidData, error))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    fn round_trips<T>(message: &T)
    where
        T: Serialize + DeserializeOwned + PartialEq + std::fmt::Debug,
    {
        let mut frame = Vec::new();
        write_msg(&mut frame, message).unwrap();
        assert_eq!(read_msg::<_, T>(&mut Cursor::new(frame)).unwrap(), *message);
    }

    #[test]
    fn messages_round_trip() {
        round_trips(&PcMsg::Welcome);
        round_trips(&PcMsg::Telemetry {
            x: 120.5,
            y: -430.25,
            heading: 270.0,
            in_vehicle: true,
            radio: "RADIO_01_CLASS_ROCK".to_owned(),
            artist: "Artist".to_owned(),
            track: "Track".to_owned(),
            route: vec![],
            character: "franklin".to_owned(),
        });
        round_trips(&AndroidMsg::SetRadio {
            station: "RADIO_02_POP".to_owned(),
        });
        round_trips(&AndroidMsg::OpenPhone);
        round_trips(&AndroidMsg::Escape);
        round_trips(&AndroidMsg::Navigate {
            x: 123.0,
            y: -456.0,
        });
    }
}
