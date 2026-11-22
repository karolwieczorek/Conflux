//! The input channel: mouse input from the phone, applied to this PC.
//!
//! The wire format is described in `docs/input-protocol.md`.

use std::io::{self, BufReader, ErrorKind, Read, Write};
use std::net::TcpStream;
use std::sync::Mutex;
use std::time::Duration;

use crate::hub::{self, Hub};
use crate::mouse::SystemMouse;

/// The first bytes of an input connection, which tell it apart from logs.
pub const MAGIC: [u8; 4] = *b"CFXI";
const VERSION: u8 = 1;

/// The phone pings twice a second, so this much silence means it is gone.
const SILENCE_LIMIT: Duration = Duration::from_secs(2);

const MOVE: u8 = 1;
const BUTTON: u8 = 2;
const SCROLL: u8 = 3;
const RELEASE_ALL: u8 = 4;
const PING: u8 = 5;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Button {
    Left,
    Right,
    Middle,
    Back,
    Forward,
}

impl Button {
    const ALL: [Button; 5] = [
        Button::Left,
        Button::Right,
        Button::Middle,
        Button::Back,
        Button::Forward,
    ];

    fn from_wire(value: u8) -> Option<Button> {
        Button::ALL.get(usize::from(value).checked_sub(1)?).copied()
    }

    fn name(self) -> &'static str {
        match self {
            Button::Left => "left",
            Button::Right => "right",
            Button::Middle => "middle",
            Button::Back => "back",
            Button::Forward => "forward",
        }
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum Message {
    Move { dx: i16, dy: i16 },
    Button { button: Button, pressed: bool },
    Scroll { vertical: i16, horizontal: i16 },
    ReleaseAll,
    Ping(u16),
}

impl Message {
    pub fn read(reader: &mut impl Read) -> io::Result<Message> {
        let mut kind = [0u8; 1];
        reader.read_exact(&mut kind)?;
        match kind[0] {
            MOVE => {
                let [dx, dy] = read_i16_pair(reader)?;
                Ok(Message::Move { dx, dy })
            }
            BUTTON => {
                let mut payload = [0u8; 2];
                reader.read_exact(&mut payload)?;
                let button = Button::from_wire(payload[0])
                    .ok_or_else(|| invalid(format!("unknown button {}", payload[0])))?;
                Ok(Message::Button {
                    button,
                    pressed: payload[1] != 0,
                })
            }
            SCROLL => {
                let [vertical, horizontal] = read_i16_pair(reader)?;
                Ok(Message::Scroll {
                    vertical,
                    horizontal,
                })
            }
            RELEASE_ALL => Ok(Message::ReleaseAll),
            PING => {
                let mut id = [0u8; 2];
                reader.read_exact(&mut id)?;
                Ok(Message::Ping(u16::from_le_bytes(id)))
            }
            other => Err(invalid(format!("unknown message type {other}"))),
        }
    }

    /// Text for the event list. Movement and pings are too frequent to list.
    pub fn describe(&self) -> Option<String> {
        match *self {
            Message::Button { button, pressed } => Some(format!(
                "{} button {}",
                button.name(),
                if pressed { "down" } else { "up" }
            )),
            Message::Scroll {
                vertical,
                horizontal,
            } => Some(format!(
                "scroll vertical={vertical} horizontal={horizontal}"
            )),
            Message::ReleaseAll => Some("release all".to_string()),
            Message::Move { .. } | Message::Ping(_) => None,
        }
    }
}

fn read_i16_pair(reader: &mut impl Read) -> io::Result<[i16; 2]> {
    let mut bytes = [0u8; 4];
    reader.read_exact(&mut bytes)?;
    Ok([
        i16::from_le_bytes([bytes[0], bytes[1]]),
        i16::from_le_bytes([bytes[2], bytes[3]]),
    ])
}

fn invalid(message: String) -> io::Error {
    io::Error::new(ErrorKind::InvalidData, message)
}

/// Where the input ends up. A trait so that tests need not move the real cursor.
pub trait Injector {
    fn move_by(&mut self, dx: i32, dy: i32);
    fn button(&mut self, button: Button, pressed: bool);
    fn scroll(&mut self, vertical: i32, horizontal: i32);
}

/// Applies messages and remembers which buttons it pressed, so that they can
/// be released however the connection ends.
pub struct Session<I: Injector> {
    injector: I,
    held: [bool; Button::ALL.len()],
}

impl<I: Injector> Session<I> {
    pub fn new(injector: I) -> Self {
        Session {
            injector,
            held: [false; Button::ALL.len()],
        }
    }

    pub fn apply(&mut self, message: &Message) {
        match *message {
            Message::Move { dx, dy } => self.injector.move_by(dx.into(), dy.into()),
            Message::Button { button, pressed } => {
                // A second press, or a release of a button that is not down,
                // would leave Windows and the phone disagreeing about the state.
                let held = &mut self.held[button as usize];
                if *held != pressed {
                    *held = pressed;
                    self.injector.button(button, pressed);
                }
            }
            Message::Scroll {
                vertical,
                horizontal,
            } => self.injector.scroll(vertical.into(), horizontal.into()),
            Message::ReleaseAll => {
                self.release_all();
            }
            Message::Ping(_) => {}
        }
    }

    /// Releases every button this session holds and returns how many it was.
    pub fn release_all(&mut self) -> usize {
        let mut released = 0;
        for button in Button::ALL {
            if std::mem::take(&mut self.held[button as usize]) {
                self.injector.button(button, false);
                released += 1;
            }
        }
        released
    }
}

impl<I: Injector> Drop for Session<I> {
    /// Covers the paths that skip the normal end of a connection, such as a panic.
    fn drop(&mut self) {
        self.release_all();
    }
}

/// Serves one input connection whose magic bytes have already been read.
pub fn run(stream: TcpStream, peer: &str, hub: &Mutex<Hub>) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(SILENCE_LIMIT));
    let mut writer = match stream.try_clone() {
        Ok(writer) => writer,
        Err(error) => {
            hub::lock(hub).note(&format!("input from {peer} failed to start: {error}"));
            return;
        }
    };
    let mut reader = BufReader::new(stream);

    let mut version = [0u8; 1];
    if let Err(error) = reader.read_exact(&mut version) {
        hub::lock(hub).note(&format!("input from {peer} sent no version: {error}"));
        return;
    }
    if version[0] != VERSION {
        hub::lock(hub).note(&format!(
            "input from {peer} refused: protocol version {} is not supported",
            version[0]
        ));
        return;
    }

    hub::lock(hub).input_connected(peer);
    let mut session = Session::new(SystemMouse);
    let reason = loop {
        let message = match Message::read(&mut reader) {
            Ok(message) => message,
            Err(error) => break describe_end(&error),
        };
        if let Message::Ping(id) = message {
            let [low, high] = id.to_le_bytes();
            if let Err(error) = writer.write_all(&[PING, low, high]) {
                break error.to_string();
            }
        }
        // Pings pass through here as well, so switching input off in the
        // window releases held buttons within half a second.
        if hub::lock(hub).input_message(&message) {
            session.apply(&message);
        } else {
            session.release_all();
        }
    };
    let released = session.release_all();
    hub::lock(hub).input_disconnected(peer, &reason, released);
}

fn describe_end(error: &io::Error) -> String {
    match error.kind() {
        ErrorKind::TimedOut | ErrorKind::WouldBlock => format!(
            "no message from the phone for {} s",
            SILENCE_LIMIT.as_secs()
        ),
        ErrorKind::UnexpectedEof => "the phone closed the connection".to_string(),
        _ => error.to_string(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Records what would have been injected.
    #[derive(Default)]
    struct Recorder(Vec<String>);

    impl Injector for &mut Recorder {
        fn move_by(&mut self, dx: i32, dy: i32) {
            self.0.push(format!("move {dx} {dy}"));
        }

        fn button(&mut self, button: Button, pressed: bool) {
            let state = if pressed { "down" } else { "up" };
            self.0.push(format!("{} {state}", button.name()));
        }

        fn scroll(&mut self, vertical: i32, horizontal: i32) {
            self.0.push(format!("scroll {vertical} {horizontal}"));
        }
    }

    fn read_all(mut bytes: &[u8]) -> Vec<Message> {
        let mut messages = Vec::new();
        while !bytes.is_empty() {
            messages.push(Message::read(&mut bytes).unwrap());
        }
        messages
    }

    // The same bytes are checked on the Android side in InputProtocolTest.
    const SAMPLE: &[u8] = &[
        1, 0xFB, 0xFF, 0x0C, 0x00, // move -5, 12
        2, 1, 1, // left down
        2, 2, 0, // right up
        3, 0x88, 0xFF, 0x78, 0x00, // scroll -120, 120
        4,    // release all
        5, 0x34, 0x12, // ping 0x1234
    ];

    #[test]
    fn decodes_the_sample_bytes() {
        assert_eq!(
            read_all(SAMPLE),
            [
                Message::Move { dx: -5, dy: 12 },
                Message::Button {
                    button: Button::Left,
                    pressed: true
                },
                Message::Button {
                    button: Button::Right,
                    pressed: false
                },
                Message::Scroll {
                    vertical: -120,
                    horizontal: 120
                },
                Message::ReleaseAll,
                Message::Ping(0x1234),
            ]
        );
    }

    #[test]
    fn rejects_unknown_types_buttons_and_cut_messages() {
        let unknown_type = Message::read(&mut [9u8].as_slice()).unwrap_err();
        assert_eq!(unknown_type.kind(), ErrorKind::InvalidData);

        let unknown_button = Message::read(&mut [2u8, 0, 1].as_slice()).unwrap_err();
        assert_eq!(unknown_button.kind(), ErrorKind::InvalidData);
        assert!(Message::read(&mut [2u8, 6, 1].as_slice()).is_err());

        let cut = Message::read(&mut [1u8, 0, 0].as_slice()).unwrap_err();
        assert_eq!(cut.kind(), ErrorKind::UnexpectedEof);
    }

    #[test]
    fn applies_messages_in_order() {
        let mut recorder = Recorder::default();
        let mut session = Session::new(&mut recorder);
        for message in read_all(SAMPLE) {
            session.apply(&message);
        }
        drop(session);
        // "right up" is skipped because the right button was never pressed,
        // and "release all" lets go of the left button.
        assert_eq!(
            recorder.0,
            ["move -5 12", "left down", "scroll -120 120", "left up"]
        );
    }

    #[test]
    fn ignores_repeated_presses() {
        let mut recorder = Recorder::default();
        let mut session = Session::new(&mut recorder);
        let press = Message::Button {
            button: Button::Left,
            pressed: true,
        };
        session.apply(&press);
        session.apply(&press);
        assert_eq!(session.release_all(), 1);
        assert_eq!(session.release_all(), 0);
        drop(session);
        assert_eq!(recorder.0, ["left down", "left up"]);
    }

    #[test]
    fn releases_held_buttons_when_the_session_ends() {
        let mut recorder = Recorder::default();
        {
            let mut session = Session::new(&mut recorder);
            for button in [Button::Left, Button::Forward] {
                session.apply(&Message::Button {
                    button,
                    pressed: true,
                });
            }
        }
        assert_eq!(
            recorder.0,
            ["left down", "forward down", "left up", "forward up"]
        );
    }
}
