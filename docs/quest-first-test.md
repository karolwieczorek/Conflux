# First test on the Quest 3

The Android app, unchanged, was installed on a Quest 3 and run there as an ordinary flat panel, on 2026-11-22. The question was what the headset gives an app: the image, and the input of a mouse and a keyboard connected to the headset. This belongs to stage 6 of [ROADMAP.md](../ROADMAP.md).

Everything below is read from the logs the app sent to the receiver, except where it says that the user saw it. The raw log is not in the repository.

## Test setup

| Part | What was used |
|---|---|
| Headset | Quest 3, Android 14, SDK 34 |
| Mouse | UGREEN Mouse, connected to the headset |
| Keyboard | Telink ENDORFY Thock V2 TKL 2.4Ghz, connected to the headset |
| App | [Conflux Mouse Probe](../remote/android/README.md) v0.1.5, installed from the APK file and shown as a panel |
| Receiver | [Conflux Receiver](../node/README.md) v0.1.1 on Windows 11, with monitors of 1920×1080 and 1680×1050 |
| Network | Headset and PC on the same local network |

The headset was not connected to the PC by a cable, so there was no debugger and no system log.

## What the app gets

### Window

- The panel started at 500×800 pixels. The user enlarged it in steps to 1563×1103, 1802×1103 and 2000×1200, with a density of 1.25 and a refresh rate of 72 Hz.
- At 2000×1200 a monitor of 1920×1080 fits and is enlarged a little. In the smaller sizes its image was scaled down. Whether the panel can be made larger still was not tried.

### Image

- The hardware decoder of the headset, `c2.qti.avc.decoder`, decoded the stream of both monitors. It is the decoder the phone uses.
- The app received up to 51 pictures per second at 1920×1080, 18 in the median, depending on how much changed on the screen. No picture was skipped in 97 reports of five seconds each.
- The user found the text legible, with no noticeable loss against Virtual Desktop on the same headset.

### Pointer capture and the mouse

- `View.requestPointerCapture()` was granted every time it was asked for, four times in the session. The mouse changed its source from `0x2002` to `0x20004` (`SOURCE_MOUSE_RELATIVE`), as on the phone.
- Captured movement arrived as `ACTION_MOVE` with relative values, in nearly 9000 events. The median interval between them was 13.9 ms, which is the refresh of the panel, where the phone delivers them every 8 ms. More than half of the events carried earlier samples in their history, so movement is batched and not lost.
- The left button arrived as `ACTION_BUTTON_PRESS` and `ACTION_BUTTON_RELEASE`, 13 times. The wheel arrived as `ACTION_SCROLL` with `AXIS_VSCROLL` of `1.0` or `-1.0`, 40 times, and the user saw the PC scroll.
- Without capture the mouse moved a pointer over the panel and produced hover events, as on the phone.

### Keys

- Every key of the keyboard reached the activity and was sent to the PC, the right Alt key included. The accessibility service was not turned on.
- Alt+Tab reached the app as four events, Alt down, Tab down, Tab up and Alt up, and was sent to the PC. The headset did not act on it: the window kept its focus. On the phone the system keeps Alt+Tab for itself.
- The Windows key reached the app too, press and release, and was sent to the PC. The headset acted on it as well: 45 ms after the release the capture ended, the window lost its focus for 1.6 seconds, and the user saw the menu of the headset open. Capture did not return by itself.

The effect of Alt+Tab and of the Windows key on the PC was not watched, because the image showed the other monitor at that moment.

### Connection

- The round trip of the input pings was 4.5 ms in the median, the same as from the phone.

## Consequences

- An app on the Quest 3 can capture a mouse and a keyboard connected to the headset. The phone is not needed as a bridge for that.
- The Windows key is the one key found so far that the headset does not leave to the app. It needs either a way to keep it from the system or another key that stands in for it.
- A panel is large and sharp enough for one monitor of 1920×1080. Sharpness is not what a panel lacks. What it lacks is several screens placed freely in space, which is what a client of its own is for.
- Movement arrives 72 times a second instead of 125. Whether that is felt when working remains to be judged.

## Not tested

- The delay of the image, and how it compares with Virtual Desktop.
- Whether the accessibility service can be turned on in the headset, and whether it keeps the Windows key from the system.
- The middle, back and forward buttons and horizontal scrolling.
- Losing the connection, and leaving and returning to the app.
- Several PCs and switching between them in the headset.
- An immersive app. Everything here is the app as a flat panel.
