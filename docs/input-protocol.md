# Input protocol

How the Android app sends mouse input to the Windows receiver in stage 2 of [ROADMAP.md](../ROADMAP.md). The choices follow from the [stage 1 results](stage-1-results.md).

## Transport

Input travels over its own TCP connection, separate from the log connection, so that logging cannot delay the cursor. Both connections go to the same port of the receiver, 47800 by default. One port means one address to enter in the app and one firewall rule.

The receiver tells the two apart by the first four bytes. An input connection starts with the bytes `CFXI`. Anything else is a log connection, which starts with a line of text.

TCP was chosen because button presses and releases must arrive, and arrive in order. Both ends turn on `TCP_NODELAY`, so small messages are sent at once. Whether delays on Wi-Fi make a different transport necessary is to be judged from the round-trip times the app measures.

## Messages

After `CFXI` the phone sends one byte with the protocol version, currently `1`. The receiver closes the connection if it does not support the version.

Every message is one type byte followed by a fixed payload. Numbers are little-endian.

| Type | Name | Payload | Meaning |
|---|---|---|---|
| `1` | Move | `dx: i16`, `dy: i16` | Relative movement in the units reported by Android |
| `2` | Button | `button: u8`, `pressed: u8` | A button went down (`1`) or up (`0`) |
| `3` | Scroll | `vertical: i16`, `horizontal: i16` | Wheel movement, 120 per wheel step |
| `4` | Release all | none | Capture ended, so no button is held any more |
| `5` | Ping | `id: u16` | Sent by the phone twice a second |

Buttons are `1` left, `2` right, `3` middle, `4` back and `5` forward. Positive vertical scrolling is away from the user and positive horizontal scrolling is to the right, as in both Android and Windows.

The only message from the receiver is the reply to a ping: the same three bytes, sent back at once.

## Rules for the phone

- Send button changes from `ACTION_BUTTON_PRESS` and `ACTION_BUTTON_RELEASE`.
- Add up all samples of a movement event, and merge movement that has not been sent yet. Never reorder movement and button changes.
- Do not send zero movement.
- Send "release all" when capture ends for any reason and when a mouse is removed.
- Send nothing that was produced while there was no connection. Old input must not be replayed.
- Close the connection when no ping reply arrives for two seconds, then connect again.

## Rules for the receiver

- Remember which buttons it pressed, and release them on "release all", when the connection ends for any reason, and when no message arrives for two seconds.
- Ignore a press of a button that is already down and a release of one that is not.
- Apply movement as relative mouse movement, so Windows treats it like a mouse connected to the PC, including its pointer speed and acceleration settings.
