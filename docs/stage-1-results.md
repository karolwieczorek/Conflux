# Stage 1 results: mouse capture on Android

These are the results of the first experiment from [ROADMAP.md](../ROADMAP.md), run on 2026-11-22.

Everything below describes events **received by the app on the phone** and written to its log. Forwarding those events to a PC and reproducing them on Windows was not part of this experiment. That is stage 2, and nothing here says how it behaves.

## Test setup

| Part | What was used |
|---|---|
| Phone | Xiaomi 23049PCD8G (POCO F5), Android 15, SDK 35 |
| Mouse | UGREEN Mouse, vendor and product ID `2b89:0043` |
| Keyboard | Telink ENDORFY Thock V2 TKL 2.4Ghz, vendor and product ID `3738:00c1`, which also exposes a mouse interface |
| App | [Conflux Mouse Probe](../remote/android/README.md) 0.1 |
| Receiver | [Conflux Receiver](../node/README.md) on Windows 11 |
| Network | Phone and PC on the same local network |

The data is one app session of about 21 minutes: 5521 log lines numbered 1 to 5521 with no gaps and no duplicates. The raw log is not in the repository.

## What the app receives

### Pointer capture

- Capture is requested with `View.requestPointerCapture()` on a focused view and was granted every time, four times in the session.
- While capture is on, the mouse changes its input source from `0x2002` (`SOURCE_MOUSE`) to `0x20004` (`SOURCE_MOUSE_RELATIVE`), and Android reports this as a change of the input device. The change is reversed when capture ends. The mouse interface of the keyboard does the same, from `0x2103` to `0x20105`.
- When the app left the foreground, the system ended capture by itself. The order was: activity paused, capture off, window focus lost.
- Capture was not restored when the app came back. It has to be requested again.

Three more times capture ended while the window had focus and with no lifecycle event. The app did not log whether a release was requested with its button, so this session cannot show whether the system ever ends capture on its own. The app now logs `release requested by user` to tell the two apart.

### Movement

- Captured movement arrives as `ACTION_MOVE`. `getX()` and `getY()` carry the relative movement as whole numbers, and `AXIS_RELATIVE_X` and `AXIS_RELATIVE_Y` carried the same values in all 3689 movement events.
- The median interval between events was 8.00 ms, which is about 125 events per second. Between the 10th and 90th percentile it ranged from 7.97 to 8.08 ms.
- 199 of the movement events carried earlier samples of the same batch in their history. The movement is the sum over all samples of an event.
- Movement is not limited by the screen edges. The longest run in one horizontal direction added up to 1925 units on a screen 1080 pixels wide.
- Movement with a button held arrives as `ACTION_MOVE` with the button in the button state, 207 events with the left button and 180 with the right.

### Buttons

- A click arrives as four events: `ACTION_DOWN`, `ACTION_BUTTON_PRESS`, `ACTION_BUTTON_RELEASE`, `ACTION_UP`. The action button is `0x1` for the left button and `0x2` for the right.
- The session has 21 captured press and release pairs, short clicks and holds of about one second.
- Twice the left button was released and the right pressed in the same instant. Android then sent `ACTION_BUTTON_RELEASE` and `ACTION_BUTTON_PRESS` with no `ACTION_UP` or `ACTION_DOWN` between them.

### Scrolling

- A wheel step arrives as `ACTION_SCROLL` with `AXIS_VSCROLL` of `1.0` or `-1.0`. The session has 57 of them. `AXIS_HSCROLL` was always zero.
- Every scroll event was preceded by an `ACTION_MOVE` with zero movement and the same event time.

### Without capture

- The mouse produces `ACTION_HOVER_MOVE` with absolute screen coordinates, which stop at the screen edges.
- Clicks arrive with the same four events as under capture, and dragging as `ACTION_MOVE`.
- The right button arrived as the secondary button `0x2`. It did not trigger the back action and produced no key event. The session contains no back action at all.

### Input devices

- One physical receiver appears as several input devices. The mouse showed up as three and the keyboard as three, and they are added and removed one by one.
- The mouse was unplugged twice. Both times capture had been off for several seconds, so unplugging a captured mouse was not observed.

## Logs

- The first 2711 lines were produced without a connection, because a firewall on the PC blocked the receiver. They were kept in the spool file on the phone and delivered in one batch after the first connect.
- When the app went to the background, the phone dropped the connection. After returning, the app reconnected by itself and sent the spooled lines. The numbering stayed continuous.
- The timestamps set on the phone are enough to read the intervals between events.
- The logs say nothing about delivery delay. The clocks of the phone and the PC are not synchronised: the receive time on the PC was about 0.65 s behind the wall clock of the phone for lines sent live.

## Consequences for stage 2

- Read button changes from `ACTION_BUTTON_PRESS` and `ACTION_BUTTON_RELEASE` with the action button. `ACTION_DOWN` and `ACTION_UP` do not appear for every change.
- Add up the historical samples of a movement event before sending the movement.
- Skip movement events with zero movement.
- Treat the end of capture as the moment to release all buttons on the PC. Whether Android reports a release for a button held at that moment was not tested.
- Expect the connection to drop whenever the app is in the background, and release the buttons on the PC when it does.
- Offer capture again after the app returns to the foreground, because the system does not restore it.

## Not tested

- Forwarding events to Windows and reproducing them there. This is stage 2.
- Unplugging the mouse while it is captured.
- Losing focus while a button is held.
- The middle, back and forward buttons and horizontal scrolling.
- The record of an uncaught exception reaching the PC.
- Whether capture can end on its own while the window has focus.
- Delivery delay.
- Other phones and Android versions. The Quest 3 is stage 6.
