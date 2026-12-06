//! Mouse and keyboard input injected into Windows.

use std::mem::size_of;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_KEYBOARD, INPUT_MOUSE, KEYBDINPUT, KEYEVENTF_EXTENDEDKEY,
    KEYEVENTF_KEYUP, KEYEVENTF_SCANCODE, MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN,
    MOUSEEVENTF_LEFTUP, MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE,
    MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_WHEEL, MOUSEEVENTF_XDOWN,
    MOUSEEVENTF_XUP, MOUSEINPUT, SendInput,
};

use crate::input::{Button, Injector};
use crate::keys::WindowsKey;

// Which extra button an X button event refers to.
const XBUTTON1: i32 = 1;
const XBUTTON2: i32 = 2;

/// One thing to inject. It is a value of its own because the receiver hands
/// it to its helper while the input is on the secure desktop, and the helper
/// injects it there.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Event {
    Move { dx: i32, dy: i32 },
    Button { button: Button, pressed: bool },
    Scroll { vertical: i32, horizontal: i32 },
    Key { key: WindowsKey, pressed: bool },
}

/// The size of an event on its way to the helper: its kind, a byte of flags
/// and two numbers.
pub const RECORD: usize = 10;

const MOVE: u8 = 1;
const BUTTON: u8 = 2;
const SCROLL: u8 = 3;
const KEY: u8 = 4;

const PRESSED: u8 = 1;
const EXTENDED: u8 = 2;
const VIRTUAL: u8 = 4;

impl Event {
    /// Hands the event to Windows with `SendInput`, which treats it like
    /// that of a mouse or keyboard connected to the PC. Returns whether
    /// Windows took it. It takes none from a thread that is not on the
    /// desktop that has the input.
    pub fn inject(&self) -> bool {
        match *self {
            Event::Move { dx, dy } => send_mouse(MOUSEEVENTF_MOVE, dx, dy, 0),
            Event::Button { button, pressed } => {
                let (down, up, data) = match button {
                    Button::Left => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
                    Button::Right => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
                    Button::Middle => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
                    Button::Back => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, XBUTTON1),
                    Button::Forward => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, XBUTTON2),
                };
                send_mouse(if pressed { down } else { up }, 0, 0, data)
            }
            Event::Scroll {
                vertical,
                horizontal,
            } => {
                let mut taken = true;
                if vertical != 0 {
                    taken &= send_mouse(MOUSEEVENTF_WHEEL, 0, 0, vertical);
                }
                if horizontal != 0 {
                    taken &= send_mouse(MOUSEEVENTF_HWHEEL, 0, 0, horizontal);
                }
                taken
            }
            Event::Key { key, pressed } => {
                let (virtual_key, scan, mut flags) = match key {
                    WindowsKey::Scan { code, extended } => {
                        let prefix = if extended { KEYEVENTF_EXTENDEDKEY } else { 0 };
                        (0, code, KEYEVENTF_SCANCODE | prefix)
                    }
                    WindowsKey::Virtual(virtual_key) => (virtual_key, 0, 0),
                };
                if !pressed {
                    flags |= KEYEVENTF_KEYUP;
                }
                send(INPUT {
                    r#type: INPUT_KEYBOARD,
                    Anonymous: INPUT_0 {
                        ki: KEYBDINPUT {
                            wVk: virtual_key,
                            wScan: scan,
                            dwFlags: flags,
                            time: 0,
                            dwExtraInfo: 0,
                        },
                    },
                })
            }
        }
    }

    /// The event as the receiver writes it to its helper.
    pub fn to_bytes(self) -> [u8; RECORD] {
        let (kind, flags, first, second) = match self {
            Event::Move { dx, dy } => (MOVE, 0, dx, dy),
            Event::Button { button, pressed } => {
                (BUTTON, u8::from(pressed) * PRESSED, button as i32, 0)
            }
            Event::Scroll {
                vertical,
                horizontal,
            } => (SCROLL, 0, vertical, horizontal),
            Event::Key { key, pressed } => {
                let pressed = u8::from(pressed) * PRESSED;
                match key {
                    WindowsKey::Scan { code, extended } => (
                        KEY,
                        pressed | (u8::from(extended) * EXTENDED),
                        i32::from(code),
                        0,
                    ),
                    WindowsKey::Virtual(code) => (KEY, pressed | VIRTUAL, i32::from(code), 0),
                }
            }
        };
        let mut bytes = [0u8; RECORD];
        bytes[0] = kind;
        bytes[1] = flags;
        bytes[2..6].copy_from_slice(&first.to_le_bytes());
        bytes[6..10].copy_from_slice(&second.to_le_bytes());
        bytes
    }

    /// Reads an event again. `None` is for bytes that are no event.
    pub fn from_bytes(bytes: &[u8; RECORD]) -> Option<Event> {
        let flags = bytes[1];
        let first = i32::from_le_bytes([bytes[2], bytes[3], bytes[4], bytes[5]]);
        let second = i32::from_le_bytes([bytes[6], bytes[7], bytes[8], bytes[9]]);
        let pressed = flags & PRESSED != 0;
        match bytes[0] {
            MOVE => Some(Event::Move {
                dx: first,
                dy: second,
            }),
            BUTTON => Some(Event::Button {
                button: Button::from_index(usize::try_from(first).ok()?)?,
                pressed,
            }),
            SCROLL => Some(Event::Scroll {
                vertical: first,
                horizontal: second,
            }),
            KEY => {
                let code = u16::try_from(first).ok()?;
                let key = if flags & VIRTUAL != 0 {
                    WindowsKey::Virtual(code)
                } else {
                    WindowsKey::Scan {
                        code,
                        extended: flags & EXTENDED != 0,
                    }
                };
                Some(Event::Key { key, pressed })
            }
            _ => None,
        }
    }
}

/// Injects into the desktop this process is on. Windows ignores the events
/// for windows of programs running with higher privileges than the receiver.
pub struct SystemInput;

impl Injector for SystemInput {
    fn move_by(&mut self, dx: i32, dy: i32) {
        Event::Move { dx, dy }.inject();
    }

    fn button(&mut self, button: Button, pressed: bool) {
        Event::Button { button, pressed }.inject();
    }

    fn scroll(&mut self, vertical: i32, horizontal: i32) {
        Event::Scroll {
            vertical,
            horizontal,
        }
        .inject();
    }

    fn key(&mut self, key: WindowsKey, pressed: bool) {
        Event::Key { key, pressed }.inject();
    }
}

fn send_mouse(flags: u32, dx: i32, dy: i32, data: i32) -> bool {
    send(INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT {
                dx,
                dy,
                // Wheel amounts are signed, and Windows reads them back as such.
                mouseData: data as u32,
                dwFlags: flags,
                time: 0,
                dwExtraInfo: 0,
            },
        },
    })
}

fn send(input: INPUT) -> bool {
    // SAFETY: `input` is one fully initialised INPUT and the size matches it.
    unsafe { SendInput(1, &input, size_of::<INPUT>() as i32) == 1 }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn an_event_comes_back_from_its_bytes_as_it_went() {
        let events = [
            Event::Move {
                dx: -300,
                dy: 70_000,
            },
            Event::Button {
                button: Button::Forward,
                pressed: true,
            },
            Event::Button {
                button: Button::Left,
                pressed: false,
            },
            Event::Scroll {
                vertical: -120,
                horizontal: 240,
            },
            Event::Key {
                key: WindowsKey::Scan {
                    code: 0x5B,
                    extended: true,
                },
                pressed: true,
            },
            Event::Key {
                key: WindowsKey::Scan {
                    code: 0x1E,
                    extended: false,
                },
                pressed: false,
            },
            Event::Key {
                key: WindowsKey::Virtual(0x13),
                pressed: true,
            },
        ];
        for event in events {
            assert_eq!(Event::from_bytes(&event.to_bytes()), Some(event));
        }
    }

    #[test]
    fn bytes_that_are_no_event_are_none() {
        assert_eq!(Event::from_bytes(&[0u8; RECORD]), None);
        // A button that does not exist.
        let mut button = Event::Button {
            button: Button::Left,
            pressed: true,
        }
        .to_bytes();
        button[2] = 9;
        assert_eq!(Event::from_bytes(&button), None);
        // A key code that no keyboard has.
        let mut key = Event::Key {
            key: WindowsKey::Virtual(1),
            pressed: true,
        }
        .to_bytes();
        key[4] = 1;
        assert_eq!(Event::from_bytes(&key), None);
    }
}
