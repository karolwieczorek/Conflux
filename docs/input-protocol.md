# Input protocol

How a remote sends mouse and keyboard input to a node, which is stages 2 and 3 of [ROADMAP.md](../ROADMAP.md) for Windows and stage 10 for Android. The choices follow from the [stage 1 results](stage-1-results.md).

## Transport

Input travels over its own TCP connection, separate from the log connection, so that logging cannot delay the cursor. Both connections go to the same port of the node, 47800 by default. One port means one address to enter in the app and one firewall rule.

The node tells the two apart by the first four bytes. An input connection starts with the bytes `CFXI`. Anything else is a log connection, which starts with a line of text. The same port also takes the image connection of the [image protocol](image-protocol.md), which starts with `CFXV`, and the question of the [info protocol](info-protocol.md), which starts with `CFXQ`.

Since v0.2.0 every connection runs inside TLS and opens with the two lines of the [pairing protocol](pairing-protocol.md), and only a paired device gets further. The four bytes and everything described here follow those lines.

TCP was chosen because button presses and releases must arrive, and arrive in order. Both ends turn on `TCP_NODELAY`, so small messages are sent at once. Whether delays on Wi-Fi make a different transport necessary is to be judged from the round-trip times the app measures.

## Messages

After `CFXI` the phone sends one byte with the protocol version, currently `2`. The node closes the connection if it does not support the version. Version 2 added the key message.

Every message is one type byte followed by a fixed payload. Numbers are little-endian.

| Type | Name | Payload | Meaning |
|---|---|---|---|
| `1` | Move | `dx: i16`, `dy: i16` | Relative movement in the units reported by Android |
| `2` | Button | `button: u8`, `pressed: u8` | A button went down (`1`) or up (`0`) |
| `3` | Scroll | `vertical: i16`, `horizontal: i16` | Wheel movement, 120 per wheel step |
| `4` | Release all | none | Capture ended, so no button or key is held any more |
| `5` | Ping | `id: u16` | Sent by the phone twice a second |
| `6` | Key | `code: u16`, `pressed: u8` | A key went down (`1`) or up (`0`) |

Buttons are `1` left, `2` right, `3` middle, `4` back and `5` forward. Positive vertical scrolling is away from the user and positive horizontal scrolling is to the right, as in both Android and Windows.

A key is identified by its Linux key code, which Android reports as the scan code of a key event. The code names a physical key, not a character. The node turns it into a Windows scan code, so the keyboard layout set in Windows decides what the key types, as with a keyboard connected to the PC. Modifiers are ordinary keys and have no message of their own.

A key message with `pressed` set for a key that is already down is the auto-repeat of that key. Android generates the repeats, and they are sent on, because Windows does not repeat injected keys by itself.

The only message from the node is the reply to a ping: the same three bytes, sent back at once.

## Rules for the phone

- Send button changes from `ACTION_BUTTON_PRESS` and `ACTION_BUTTON_RELEASE`.
- Add up all samples of a movement event, and merge movement that has not been sent yet. Never reorder movement and button changes.
- Do not send zero movement.
- Send keys only while input is captured, and only keys of a keyboard connected to the phone. Consume them, so that they do nothing on the phone.
- Send "release all" when capture ends for any reason and when an input device is removed.
- Send nothing that was produced while there was no connection. Old input must not be replayed.
- Close the connection when no ping reply arrives for two seconds, then connect again.

## Rules for the node

- Remember which buttons and keys it pressed, and release them on "release all", when the connection ends for any reason, and when no message arrives for two seconds.
- Ignore a press of a button that is already down and a release of a button or key that is not.
- Ignore keys that have no Windows scan code.
- Do not show or store which keys were pressed, so that typed text is not recorded.
- Apply movement as relative mouse movement, so Windows treats it like a mouse connected to the PC, including its pointer speed and acceleration settings.

## The input on Android

Android lets an app act on other apps only through an accessibility service, which the user turns on by hand. The node for Android has one, **Conflux input**. While it is off the node keeps the connection and answers the pings, and does nothing with the rest. A phone knows fingers and text fields, so the messages mean something else there:

| Message | On the phone |
|---|---|
| Move | Moves an arrow that the node draws, one pixel for each unit |
| Left button | A finger that comes down and goes up with the button, so a click taps, a held button presses long, and movement in between drags |
| Right button, back button | The Back of Android |
| Scroll | A finger that pushes the content under the arrow, 64 dp for each step of the wheel |
| Key | Types into the text field that has the cursor, from Android 13 on |

- **Keys become characters in the node**, because Android has no keyboard layout for an app that types. The layout is the US one with the Polish letters on the right Alt key, as in Polish (Programmers).
- **Keys that type nothing** reach the text field with Shift and Ctrl, so selecting, copying and pasting are up to the field. Enter does what the field asks for, such as starting a search.
- **Without a text field** the arrows and Enter move and choose what is selected, Escape is Back, the Windows key is Home, and Alt+Tab shows the recent apps.
- **There is no** hover, no right click and no other shortcut of the system.
- **A touch of the user** on the phone ends the one of the remote, and so does Android when it wants to. The next press works again.
