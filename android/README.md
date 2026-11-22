# Conflux Mouse Probe

The Android app of [ROADMAP.md](../ROADMAP.md). It captures a physical mouse and keyboard connected to the phone and sends their input to the [receiver](../receiver/README.md) on the PC, which is stages 2 and 3. It shows the image of the PC that the receiver sends, which is stage 4. It also shows the mouse events it receives, with and without pointer capture, and sends them to the PC as logs, which was stage 1.

## Building

The project needs the Android SDK with the `android-37.2` platform and JDK 17 or newer. From a terminal you can use the JDK bundled with Android Studio:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat assembleDebug
```

The APK is created at `app\build\outputs\apk\debug\app-debug.apk`. In Android Studio, open the `android` folder and choose `Build > Generate App Bundles or APKs > Generate APKs`.

To have every build copy the APK somewhere else, for example to a folder synced to the phone, add `apk.copy.dir=<folder>` to `local.properties`. Backslashes and colons in the path are written with a backslash in front, as in `sdk.dir`.

Tool versions: Android Gradle Plugin 9.5.2 with built-in Kotlin support, Gradle 9.6.0, `minSdk` 26, `compileSdk` 37.2.

## Usage

- **Capture input** turns pointer capture on. From then on the mouse and the keyboard control the PC instead of the phone. The button is operated by touch, and the input is released the same way.
- **Show PC screen** shows the image of the PC behind the controls and hides the controls. **Controls**, at the bottom of the screen, brings them back. The image is independent of the input: either can be on without the other.
- **Monitor 1 of 2: show the next one** appears while the image is on and the PC has more than one monitor. It moves on to the next monitor, and the choice is remembered.
- **Clear** resets the counters and the event list on the screen.
- **Connect** opens the input and the log connection to the address entered as `host` or `host:port`. The default port is 47800. The address is remembered, and the connections resume when the app is started again.

A further button opens the accessibility settings of the phone. It is shown only while Conflux key capture is off, which the section on system shortcuts explains.

The top panel shows the capture state, the connected mice, the sum of relative movement, the number of events and samples, the pressed buttons, the sum of scrolling and the state of both connections to the PC. For the input connection it also shows the round trip of the last ping. The list below holds the last 200 events, newest first. Movement does not go to the list, only to the counters and the logs.

The back gesture and button are ignored, because the right button of an uncaptured mouse reaches the app as "back". Close the app with the home button.

## Input

Input is sent only while it is captured. Movement, button changes, wheel steps and keys go to the PC over their own connection, in the format described in [docs/input-protocol.md](../docs/input-protocol.md).

Keys are sent as physical keys, so the keyboard layout set in Windows decides what they type. Only keys of a keyboard connected to the phone are sent, not the phone's own buttons or the on-screen keyboard. A key that is sent does nothing on the phone.

### System shortcuts

Android handles some keys and shortcuts itself before an app sees them. In the test on a Xiaomi phone with Android 15 these were the Windows key, Windows+Tab and Alt+Tab. All other keys of the keyboard reached the app.

An accessibility service receives key events before the system does, so the app contains one, **Conflux key capture**. With it turned on, those shortcuts go to the PC as well, which a second test on the same phone confirmed. The service asks for key events only. It does not receive accessibility events and does not read the content of windows, and like the rest of the app it takes keys only while input is captured.

Only the user can turn the service on, in the accessibility settings of the phone. The app shows a button that opens them while the service is off. For an app installed from an APK file, Android may first require allowing restricted settings on the app's page in the system settings.

Input produced while there is no connection is dropped, so nothing is replayed after a reconnect. When capture ends or an input device is removed, the app tells the PC to release all buttons and keys.

## Image

The image of the PC arrives over a connection of its own, in the format described in [docs/image-protocol.md](../docs/image-protocol.md). The app decodes it with the hardware decoder of the phone and fits it to the window, keeping the proportions of the PC screen. Turning the phone sideways gives a monitor more room.

The connection exists only while the image is shown. With the image off, or the app in the background, the PC captures and encodes nothing.

## Logs

The app connects to the receiver on the PC over TCP and sends UTF-8 text lines ending in `\n`. The fields of a line are separated by tabs:

```
seq    wall clock [ms]    time since boot [µs]    tag    message
```

| Tag | Message |
|---|---|
| `SESSION` | App start, phone model and Android version |
| `DEVICE` | Input devices present at start, added, removed and changed |
| `CAPTURE` | Capture request, release requested with the button, and state change with the buttons held at that moment |
| `CAP` | Mouse event received while capture is on |
| `UNCAP` | Mouse event received without capture |
| `KEY` | Key event, with `forwarded` saying whether it was sent to the PC and `via` saying whether the accessibility service or the activity received it. A key that types a character is logged as `(character)` without its code, so that typed text never reaches a log |
| `KEYSERVICE` | The accessibility service was turned on or off |
| `VIDEO` | Start and end of the image stream, and every five seconds its size, pictures per second and bit rate |
| `BACK` | The "back" action was invoked |
| `FOCUS` | Window focus change |
| `LIFECYCLE` | Activity state change |
| `NET` | Connection to and disconnection from the receiver, for logs |
| `INPUT` | Connection and disconnection of the input channel, and the round trip of its pings, summarised every ten pings |
| `CRASH` | Uncaught exception, line by line |

Mouse events have the fields `act` (action), `src` (source), `dev` (device id), `t` (event time in ms, from Android 14 also `tn` in ns), `x`, `y`, `relx`, `rely`, `btn` (button state) and optionally `ab` (the button the action refers to), `vscroll`, `hscroll` and `hist`. The `hist` field holds the earlier samples of the same batch as `time:x:y`.

Lines produced without a connection go to a file in the app's storage (up to 16 MB) and are sent first after the next connect. The record of an uncaught exception goes to the same file.

## Known limitations

- Lines sent just before a connection drops can be lost. This shows up as a gap in the `seq` numbers.
- The app does not detect a silent loss of connectivity in which the system does not close the connection. Sending then waits, and once the queue is full further lines are dropped and counted as lost.
- The `seq` numbers start from 1 each time the app is started. The `SESSION` line marks the start of a session.
