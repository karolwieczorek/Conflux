//! Keys of the input protocol and what Windows needs to inject them.
//!
//! The protocol carries Linux key codes, which is what Android reports as the
//! scan code of a key. They name physical keys, so the keyboard layout set in
//! Windows decides which character a key produces.

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WindowsKey {
    /// A scan code of keyboard set 1. `extended` marks the keys that keyboards
    /// send with an E0 prefix.
    Scan { code: u16, extended: bool },
    /// A virtual key, for a key whose scan code sequence cannot be injected.
    Virtual(u16),
}

const VK_PAUSE: u16 = 0x13;

/// Returns `None` for keys that have no place on a PC keyboard.
pub fn windows_key(linux_code: u16) -> Option<WindowsKey> {
    let plain = |code: u16| {
        Some(WindowsKey::Scan {
            code,
            extended: false,
        })
    };
    let extended = |code: u16| {
        Some(WindowsKey::Scan {
            code,
            extended: true,
        })
    };
    match linux_code {
        // The main block, F1 to F12 and the numeric keypad, Num Lock included,
        // have the same numbers in Linux as in scan code set 1.
        1..=83 | 86..=88 => plain(linux_code),
        96 => extended(0x1C),  // keypad Enter
        97 => extended(0x1D),  // right Ctrl
        98 => extended(0x35),  // keypad /
        99 => extended(0x37),  // Print Screen
        100 => extended(0x38), // right Alt
        102 => extended(0x47), // Home
        103 => extended(0x48), // Up
        104 => extended(0x49), // Page Up
        105 => extended(0x4B), // Left
        106 => extended(0x4D), // Right
        107 => extended(0x4F), // End
        108 => extended(0x50), // Down
        109 => extended(0x51), // Page Down
        110 => extended(0x52), // Insert
        111 => extended(0x53), // Delete
        113 => extended(0x20), // Mute
        114 => extended(0x2E), // Volume down
        115 => extended(0x30), // Volume up
        // Keyboards send Pause as a sequence with an E1 prefix, which
        // SendInput cannot express.
        119 => Some(WindowsKey::Virtual(VK_PAUSE)),
        125 => extended(0x5B),                         // left Windows
        126 => extended(0x5C),                         // right Windows
        127 => extended(0x5D),                         // Menu
        163 => extended(0x19),                         // Next track
        164 => extended(0x22),                         // Play/pause
        165 => extended(0x10),                         // Previous track
        166 => extended(0x24),                         // Stop
        183..=193 => plain(0x64 + (linux_code - 183)), // F13 to F23
        194 => plain(0x76),                            // F24
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn plain(code: u16) -> Option<WindowsKey> {
        Some(WindowsKey::Scan {
            code,
            extended: false,
        })
    }

    fn extended(code: u16) -> Option<WindowsKey> {
        Some(WindowsKey::Scan {
            code,
            extended: true,
        })
    }

    #[test]
    fn maps_the_main_block_to_the_same_numbers() {
        assert_eq!(windows_key(1), plain(0x01)); // Esc
        assert_eq!(windows_key(30), plain(0x1E)); // A
        assert_eq!(windows_key(57), plain(0x39)); // Space
        assert_eq!(windows_key(71), plain(0x47)); // keypad 7
        assert_eq!(windows_key(86), plain(0x56)); // the extra key of ISO keyboards
        assert_eq!(windows_key(88), plain(0x58)); // F12
    }

    #[test]
    fn marks_navigation_and_right_hand_modifiers_as_extended() {
        assert_eq!(windows_key(100), extended(0x38)); // right Alt, AltGr on Polish layouts
        assert_eq!(windows_key(102), extended(0x47)); // Home, as opposed to keypad 7
        assert_eq!(windows_key(111), extended(0x53)); // Delete
        assert_eq!(windows_key(125), extended(0x5B)); // left Windows
    }

    #[test]
    fn handles_the_keys_with_irregular_codes() {
        // Num Lock is plain 0x45. Windows does not know the extended variant,
        // checked by injecting both.
        assert_eq!(windows_key(69), plain(0x45));
        assert_eq!(windows_key(119), Some(WindowsKey::Virtual(VK_PAUSE)));
        assert_eq!(windows_key(183), plain(0x64)); // F13
        assert_eq!(windows_key(194), plain(0x76)); // F24
    }

    #[test]
    fn ignores_keys_without_a_pc_equivalent() {
        assert_eq!(windows_key(0), None);
        assert_eq!(windows_key(84), None);
        assert_eq!(windows_key(116), None); // Power
        assert_eq!(windows_key(240), None);
    }
}
