//! The input channel: mouse and keyboard input from the phone, applied to this PC.
//!
//! The wire format is described in `docs/input-protocol.md`.

use std::io::{self, BufReader, ErrorKind, Read};
use std::sync::Mutex;
use std::time::Duration;

use crate::desktop::Routed;
use crate::hub::{self, Hub};
use crate::keys::{self, WindowsKey};
use crate::secure::{self, Cut, Stream};
use crate::system_input::SystemInput;

/// The first bytes of an input connection, which tell it apart from logs.
pub const MAGIC: [u8; 4] = *b"CFXI";
pub const VERSION: u8 = 2;

/// The phone pings twice a second, so this much silence means it is gone.
const SILENCE_LIMIT: Duration = Duration::from_secs(2);

const MOVE: u8 = 1;
const BUTTON: u8 = 2;
const SCROLL: u8 = 3;
const RELEASE_ALL: u8 = 4;
const PING: u8 = 5;
const KEY: u8 = 6;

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

    /// The button whose number, counted from zero, is `index`.
    pub fn from_index(index: usize) -> Option<Button> {
        Button::ALL.get(index).copied()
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
    Move {
        dx: i16,
        dy: i16,
    },
    Button {
        button: Button,
        pressed: bool,
    },
    Scroll {
        vertical: i16,
        horizontal: i16,
    },
    ReleaseAll,
    Ping(u16),
    /// `code` is the Linux key code of a physical key.
    Key {
        code: u16,
        pressed: bool,
    },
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
            KEY => {
                let mut payload = [0u8; 3];
                reader.read_exact(&mut payload)?;
                Ok(Message::Key {
                    code: u16::from_le_bytes([payload[0], payload[1]]),
                    pressed: payload[2] != 0,
                })
            }
            other => Err(invalid(format!("unknown message type {other}"))),
        }
    }

    /// Text for the event list. Movement and pings are too frequent to list.
    /// Keys are left out so that what is typed does not show up on screen; only
    /// a key the receiver cannot inject is reported, which no text consists of.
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
            Message::Key {
                code,
                pressed: true,
            } if keys::windows_key(code).is_none() => {
                Some(format!("key code {code} has no Windows key and is ignored"))
            }
            Message::Move { .. } | Message::Ping(_) | Message::Key { .. } => None,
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

/// Where the input ends up. A trait so that tests need not touch the real
/// cursor and keyboard.
pub trait Injector {
    fn move_by(&mut self, dx: i32, dy: i32);
    fn button(&mut self, button: Button, pressed: bool);
    fn scroll(&mut self, vertical: i32, horizontal: i32);
    fn key(&mut self, key: WindowsKey, pressed: bool);
}

/// Applies messages and remembers which buttons and keys it pressed, so that
/// they can be released however the connection ends.
pub struct Session<I: Injector> {
    injector: I,
    held_buttons: [bool; Button::ALL.len()],
    /// Linux key codes of the keys that are down.
    held_keys: Vec<u16>,
}

impl<I: Injector> Session<I> {
    pub fn new(injector: I) -> Self {
        Session {
            injector,
            held_buttons: [false; Button::ALL.len()],
            held_keys: Vec::new(),
        }
    }

    pub fn apply(&mut self, message: &Message) {
        match *message {
            Message::Move { dx, dy } => self.injector.move_by(dx.into(), dy.into()),
            Message::Button { button, pressed } => {
                // A second press, or a release of a button that is not down,
                // would leave Windows and the phone disagreeing about the state.
                let held = &mut self.held_buttons[button as usize];
                if *held != pressed {
                    *held = pressed;
                    self.injector.button(button, pressed);
                }
            }
            Message::Scroll {
                vertical,
                horizontal,
            } => self.injector.scroll(vertical.into(), horizontal.into()),
            Message::Key { code, pressed } => self.apply_key(code, pressed),
            Message::ReleaseAll => {
                self.release_all();
            }
            Message::Ping(_) => {}
        }
    }

    fn apply_key(&mut self, code: u16, pressed: bool) {
        let Some(key) = keys::windows_key(code) else {
            return;
        };
        let held = self.held_keys.iter().position(|&held| held == code);
        match (pressed, held) {
            (true, None) => {
                self.held_keys.push(code);
                self.injector.key(key, true);
            }
            // A press of a key that is down is its auto-repeat. Windows does
            // not repeat injected keys by itself, so the repeat is passed on.
            (true, Some(_)) => self.injector.key(key, true),
            (false, Some(index)) => {
                self.held_keys.swap_remove(index);
                self.injector.key(key, false);
            }
            // The key went down before the session saw it, so Windows never did.
            (false, None) => {}
        }
    }

    /// Releases every button and key this session holds and returns how many
    /// it was.
    pub fn release_all(&mut self) -> usize {
        let mut released = 0;
        for button in Button::ALL {
            if std::mem::take(&mut self.held_buttons[button as usize]) {
                self.injector.button(button, false);
                released += 1;
            }
        }
        for code in std::mem::take(&mut self.held_keys) {
            if let Some(key) = keys::windows_key(code) {
                self.injector.key(key, false);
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

/// Serves one input connection whose magic bytes have already been read,
/// until it ends or the receiver cuts it.
pub fn run(stream: &mut Stream, peer: &str, hub: &Mutex<Hub>, cut: &Cut) {
    let _ = stream.sock.set_read_timeout(Some(SILENCE_LIMIT));
    let mut reader = BufReader::new(stream);

    let mut version = [0u8; 1];
    if let Err(error) = reader.read_exact(&mut version) {
        hub::lock(hub).note(&format!("input from {peer} sent no version: {error}"));
        return;
    }
    if version[0] != VERSION {
        hub::lock(hub).note(&format!(
            "input from {peer} refused: it uses protocol version {}, and this receiver \
             needs version {VERSION}",
            version[0]
        ));
        return;
    }

    let link = {
        let mut hub = hub::lock(hub);
        hub.input_connected(peer);
        std::sync::Arc::clone(&hub.desktop)
    };
    // Input goes to the desktop this receiver is on, and through the helper
    // while the secure desktop has it.
    let mut session = Session::new(Routed::new(SystemInput, link));
    let reason = loop {
        let message = match Message::read(&mut reader) {
            Ok(message) => message,
            Err(error) => break describe_end(&error),
        };
        // Input that arrives after the receiver ended the connection is not
        // applied, however it got here.
        if cut.is_set() {
            break secure::ENDED_BY_RECEIVER.to_string();
        }
        if let Message::Ping(id) = message {
            let [low, high] = id.to_le_bytes();
            if let Err(error) = secure::send(reader.get_mut(), &[PING, low, high]) {
                break error.to_string();
            }
        }
        // Pings pass through here as well, so switching input off in the
        // window releases what is held within half a second.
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

        fn key(&mut self, key: WindowsKey, pressed: bool) {
            let state = if pressed { "down" } else { "up" };
            self.0.push(match key {
                WindowsKey::Scan {
                    code,
                    extended: false,
                } => format!("key {code:#04x} {state}"),
                WindowsKey::Scan {
                    code,
                    extended: true,
                } => format!("key e0 {code:#04x} {state}"),
                WindowsKey::Virtual(code) => format!("virtual key {code:#04x} {state}"),
            });
        }
    }

    fn read_all(mut bytes: &[u8]) -> Vec<Message> {
        let mut messages = Vec::new();
        while !bytes.is_empty() {
            messages.push(Message::read(&mut bytes).unwrap());
        }
        messages
    }

    fn key(code: u16, pressed: bool) -> Message {
        Message::Key { code, pressed }
    }

    // The same bytes are checked on the Android side in InputQueueTest.
    const SAMPLE: &[u8] = &[
        1, 0xFB, 0xFF, 0x0C, 0x00, // move -5, 12
        2, 1, 1, // left down
        2, 2, 0, // right up
        3, 0x88, 0xFF, 0x78, 0x00, // scroll -120, 120
        4,    // release all
        5, 0x34, 0x12, // ping 0x1234
        6, 0x1E, 0x00, 1, // key 30 down
        6, 0x64, 0x00, 0, // key 100 up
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
                key(30, true),
                key(100, false),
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
        // "right up" and "key 100 up" are skipped because neither was pressed,
        // "release all" lets go of the left button, and the end of the session
        // lets go of key 30.
        assert_eq!(
            recorder.0,
            [
                "move -5 12",
                "left down",
                "scroll -120 120",
                "left up",
                "key 0x1e down",
                "key 0x1e up"
            ]
        );
    }

    #[test]
    fn ignores_repeated_button_presses() {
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
    fn passes_key_repeats_on_and_releases_each_key_once() {
        let mut recorder = Recorder::default();
        let mut session = Session::new(&mut recorder);
        session.apply(&key(29, true)); // left Ctrl
        session.apply(&key(105, true)); // Left
        session.apply(&key(105, true)); // its auto-repeat
        session.apply(&key(105, false));
        session.apply(&key(105, false));
        assert_eq!(session.release_all(), 1);
        drop(session);
        assert_eq!(
            recorder.0,
            [
                "key 0x1d down",
                "key e0 0x4b down",
                "key e0 0x4b down",
                "key e0 0x4b up",
                "key 0x1d up"
            ]
        );
    }

    #[test]
    fn ignores_keys_without_a_windows_key() {
        let mut recorder = Recorder::default();
        let mut session = Session::new(&mut recorder);
        session.apply(&key(240, true));
        session.apply(&key(240, false));
        assert_eq!(session.release_all(), 0);
        drop(session);
        assert!(recorder.0.is_empty());
        assert!(key(240, true).describe().is_some());
        assert_eq!(key(30, true).describe(), None);
    }

    #[test]
    fn releases_held_buttons_and_keys_when_the_session_ends() {
        let mut recorder = Recorder::default();
        {
            let mut session = Session::new(&mut recorder);
            for button in [Button::Left, Button::Forward] {
                session.apply(&Message::Button {
                    button,
                    pressed: true,
                });
            }
            session.apply(&key(42, true)); // left Shift
        }
        assert_eq!(
            recorder.0,
            [
                "left down",
                "forward down",
                "key 0x2a down",
                "left up",
                "forward up",
                "key 0x2a up"
            ]
        );
    }
}
