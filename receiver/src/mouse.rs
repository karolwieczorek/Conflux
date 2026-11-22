//! Mouse input injected into Windows.

use std::mem::size_of;

use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
    INPUT, INPUT_0, INPUT_MOUSE, MOUSEEVENTF_HWHEEL, MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP,
    MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, MOUSEEVENTF_MOVE, MOUSEEVENTF_RIGHTDOWN,
    MOUSEEVENTF_RIGHTUP, MOUSEEVENTF_WHEEL, MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, MOUSEINPUT,
    SendInput,
};

use crate::input::{Button, Injector};

// Which extra button an X button event refers to.
const XBUTTON1: i32 = 1;
const XBUTTON2: i32 = 2;

/// Injects with `SendInput`, so Windows handles the events like those of a
/// mouse connected to the PC. Windows ignores them for windows of programs
/// running with higher privileges than the receiver.
pub struct SystemMouse;

impl Injector for SystemMouse {
    fn move_by(&mut self, dx: i32, dy: i32) {
        send(MOUSEEVENTF_MOVE, dx, dy, 0);
    }

    fn button(&mut self, button: Button, pressed: bool) {
        let (down, up, data) = match button {
            Button::Left => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            Button::Right => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            Button::Middle => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            Button::Back => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, XBUTTON1),
            Button::Forward => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, XBUTTON2),
        };
        send(if pressed { down } else { up }, 0, 0, data);
    }

    fn scroll(&mut self, vertical: i32, horizontal: i32) {
        if vertical != 0 {
            send(MOUSEEVENTF_WHEEL, 0, 0, vertical);
        }
        if horizontal != 0 {
            send(MOUSEEVENTF_HWHEEL, 0, 0, horizontal);
        }
    }
}

fn send(flags: u32, dx: i32, dy: i32, data: i32) {
    let input = INPUT {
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
    };
    // SAFETY: `input` is one fully initialised INPUT and the size matches it.
    unsafe {
        SendInput(1, &input, size_of::<INPUT>() as i32);
    }
}
