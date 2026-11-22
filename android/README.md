# Conflux Mouse Probe

The Android app of [ROADMAP.md](../ROADMAP.md). It captures a physical mouse and keyboard connected to the phone and sends their input to the [receiver](../receiver/README.md) on the PC, which is stages 2 and 3. It also shows the mouse events it receives, with and without pointer capture, and sends them to the PC as logs, which was stage 1.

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
- **Clear** resets the counters and the event list on the screen.
- **Connect** opens the input and the log connection to the address entered as `host` or `host:port`. The default port is 47800. The address is remembered, and the connections resume when the app is started again.

The top panel shows the capture state, the connected mice, the sum of relative movement, the number of events and samples, the pressed buttons, the sum of scrolling and the state of both connections to the PC. For the input connection it also shows the round trip of the last ping. The list below holds the last 200 events, newest first. Movement does not go to the list, only to the counters and the logs.

The back gesture and button are ignored, because the right button of an uncaptured mouse reaches the app as "back". Close the app with the home button.

## Input

Input is sent only while it is captured. Movement, button changes, wheel steps and keys go to the PC over their own connection, in the format described in [docs/input-protocol.md](../docs/input-protocol.md).

Keys are sent as physical keys, so the keyboard layout set in Windows decides what they type. Only keys of a keyboard connected to the phone are sent, not the phone's own buttons or the on-screen keyboard. A key that is sent does nothing on the phone.

Android handles some keys and shortcuts itself before an app sees them, and it has no public way for an app to receive them. Which ones reach the app is what the `KEY` lines of the log show.

Input produced while there is no connection is dropped, so nothing is replayed after a reconnect. When capture ends or an input device is removed, the app tells the PC to release all buttons and keys.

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
| `KEY` | Key event, with `forwarded` saying whether it was sent to the PC. A key that types a character is logged as `(character)` without its code, so that typed text never reaches a log |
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
