# Conflux Mouse Probe

The Android app of [ROADMAP.md](../ROADMAP.md). It captures a physical mouse and keyboard connected to the phone and sends their input to the [receiver](../receiver/README.md) on the PC, which is stages 2 and 3. It shows the image of the PC that the receiver sends, which is stage 4. It connects to several PCs at the same time and switches between them, which is stage 5. It also shows the mouse events it receives, with and without pointer capture, and sends them to the PC as logs, which was stage 1.

## Building

The project needs the Android SDK with the `android-37.2` platform and JDK 17 or newer. From a terminal you can use the JDK bundled with Android Studio:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat assembleDebug
```

The APK is created at `app\build\outputs\apk\debug\app-debug.apk`. In Android Studio, open the `android` folder and choose `Build > Generate App Bundles or APKs > Generate APKs`.

To have every build copy the APK somewhere else, for example to a folder synced to the phone, add `apk.copy.dir=<folder>` to `local.properties`. The copy is named after the version, as `conflux-android-debug-v0.2.1.apk`, so a new version does not replace the one before, and old ones stay until they are deleted by hand. Two builds of the same version do replace each other. The APK of the Quest client goes to the folder named by `quest.apk.copy.dir`, and to that of the phone app when there is no such line. Backslashes and colons in the path are written with a backslash in front, as in `sdk.dir`.

Tool versions: Android Gradle Plugin 9.5.2 with built-in Kotlin support, Gradle 9.6.0, `minSdk` 29, `compileSdk` 37.2. The lowest Android version is 10, the first with TLS 1.3, which every connection uses.

The Gradle project has three modules:

| Module | What it is |
|---|---|
| `app` | This app, for a phone: its screen, the accessibility service and the start-up |
| `shared` | What this app and the Quest client have in common: the protocols, `SecureLink`, which opens every connection inside TLS and pairs, `InputLink`, `VideoLink`, `AudioLink`, `RemoteLog`, `ReceiverInfo`, `Pcs`, `KeyForwarder` with `KeyTracker`, and `CaptureView`. The unit tests are here |
| `quest` | The client for the Quest 3 in Meta Spatial SDK, described in [quest/README.md](quest/README.md) |

`assembleDebug` builds both apps, and `:app:assembleDebug` or `:quest:assembleDebug` one of them.

## Usage

The app has three views: the screen of the PC, and two panels that lie over it, the controls and the connections. Two buttons at the bottom of the window, **Connections** and **Controls**, bring a panel up, and touching the button of the panel that is shown puts it away. While the image is off there is nothing behind the panels, so one of them stays.

### Controls

- **Capture input** turns pointer capture on. From then on the mouse and the keyboard control the PC instead of the phone. While the image is on, the panel is put away at the same moment, so that the screen of the PC is what is left. The button is operated by touch, and the input is released the same way: **Controls** brings the panel back, and the button now reads **Release input**.
- **Show PC screen** shows the image of the PC and puts the panels away. The image is independent of the input: either can be on without the other.
- **Monitor 1 of 2: show the next one** appears while the image is on and the active PC has more than one monitor. It moves on to the next monitor, and the choice is remembered.
- **Hide the previews of the other PCs** appears while the image is on and more than one PC is joined. It leaves only the image of the active PC on the screen, and the same button brings the previews back. The other PCs go on sending their image either way, so that a switch stays instant.
- **Clear** resets the counters and the event list on the screen.

The buttons are at the top of the panel, with the status and the event list below them. The panel scrolls when it does not fit the window, which is the case when the phone lies on its side.

A further button opens the accessibility settings of the phone. It is shown only while Conflux key capture is off, which the section on system shortcuts explains.

### Connections

- **Join**, next to the address field, connects to the PC at the address entered as `host` or `host:port`. The default port is 47800. The PCs that are joined stay as they are.
- **Joined** lists the PCs the app is connected to, each with the version of its receiver, the state of its input connection, the round trip of the last ping and the state of its image. **Leave** ends the connections to that PC only. **Control** makes it the active PC. **Logs** sends the logs of the app to that PC from then on; the PC that gets them is marked `(logs)`.
- Under every joined PC is a field for the pairing code of its receiver, with **Pair** and **Unpair**. The next section says what they do.
- **History** lists every address that was joined before and is not joined now. **Join** connects to it again without typing, and **Forget** removes it from the list.

The joined PCs are remembered, and the app joins them again when it is started.

### Pairing

A receiver lets in only the devices that are paired with it, so the phone has to be paired with every PC once a week. Everything between the two then travels inside TLS 1.3. The exchange is described in [docs/pairing-protocol.md](../docs/pairing-protocol.md).

To pair, press **Pair a device** in the window of the receiver, type the code it shows into the field under that PC, and touch **Pair**. A code has twelve characters, such as `ABCD-EFGH-2345`. Small letters and missing dashes do no harm. The line `pairing:` of the PC then says for how long it is paired, and its connections come up within a second.

The same line says why a PC is not paired, and what the last try came to: a wrong code and how many tries are left, a receiver whose pairing window is closed, or a receiver that did not prove that it knows the code. The last one means that something may sit between the phone and the PC, when the code was typed correctly, and the answer to it is a new code.

A pairing lasts a week. In its last day the line says when it ends, and pairing again before that starts a new week without a break. When it ends, the receiver closes the connections of the phone at that moment.

**Unpair** makes the phone forget the receiver of that PC. The receiver still lists the phone until it is removed there or its week is over.

The phone knows a receiver by its key, not by its address, so a PC that gets another address stays paired, and another PC at a known address does not. Its own key the phone makes on the first start and keeps in the key store of Android. Clearing the data of the app, or removing the app and installing it anew, makes another key, and the phone then has to be paired again.

The version of a receiver is what the receiver answers when the app asks it, as described in [docs/info-protocol.md](../docs/info-protocol.md). A receiver from before v0.1.1 does not answer, and the app then says that it does not say its version. When the first two numbers of the receiver's version differ from those of the app, the app says that the older of the two is to be updated, which follows from [docs/versioning.md](../docs/versioning.md). The version of the app itself is at the end of the panel and in the status of the controls.

Two more buttons stay on top, in the other bottom corner, so that they can be used while the screen of the PC fills the window:

- **Switch PC** appears while more than one PC is joined. It makes the next PC the active one.
- **Switch screen** appears while the image is on and the active PC has more than one monitor. It moves on to the next monitor, like the button in the controls.

While input is captured, both have a shortcut on the keyboard: Ctrl+Alt+F1 switches the PC and Ctrl+Alt+F2 the screen.

### Status

The status in the controls shows the version of the app, the capture state, the connected mice, the sum of relative movement, the number of events and samples, the pressed buttons and the sum of scrolling. Below that it lists the PCs, each with the state of its input connection, the round trip of the last ping and the state of its image. The active PC is marked with `>`. The last line is the state of the log connection. The list below holds the last 200 events, newest first. Movement does not go to the list, only to the counters and the logs.

The back gesture and button are ignored, because the right button of an uncaptured mouse reaches the app as "back". Close the app with the home button.

## Several PCs

The connections to all joined PCs stay open. Joining or leaving one PC does not touch the connections to the others. One PC is the active one. It receives the input, and its image fills the window. The image of every other PC is a small preview at the top, unless the previews are hidden.

A switch makes another PC the active one. It closes and opens no connection: the input goes to the other PC from then on, and the images swap places. There are three ways to switch:

- the **Switch PC** button, by touch, which moves on to the next PC and after the last to the first,
- Ctrl+Alt+F1, while input is captured, which does the same,
- **Control** next to a PC in the connections panel.

Ctrl+Alt+F2 moves on to the next monitor of the active PC in the same way. While input is captured, these two shortcuts belong to the app and reach no PC, whether or not there is another PC or monitor to switch to. Ctrl and Alt themselves go to the PC as they are pressed, and F1 and F2 without them are ordinary keys.

At a switch the PC that is left is told to release all buttons and keys. A key that is held during the switch does not reach the new PC until it is pressed again.

A PC keeps its number for as long as it is joined, and a PC that joins gets the lowest number that is free. The logs of the app go to one PC, the one chosen with **Logs**. While that PC is not joined they go to the joined PC with the lowest number. The receiver of every other PC shows its input and image connections but no log connection, and with it no phone model and no capture state. The monitor shown is remembered for each PC.

Two PCs, one in the local network and one in the cloud, were joined at once and switched by touch. The shortcuts on the keyboard have not been tried yet.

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

The connection exists only while the image is shown. With the image off, or the app in the background, the PC captures and encodes nothing. While the image is on, every connected PC sends its image, the active one and the previews alike. A PC whose screen is still sends next to nothing.

While a PC sends no image, the place of its image shows the number and the address of the PC and the reason, for example that ffmpeg was not found on the PC. The same happens when a stream stops, so that the last picture does not stay as if it were current.

## Logs

The app connects to the receiver of one PC, over a connection that is protected like every other, and sends UTF-8 text lines ending in `\n`. The fields of a line are separated by tabs:

```
seq    wall clock [ms]    time since boot [µs]    tag    message
```

| Tag | Message |
|---|---|
| `SESSION` | App start, phone model and Android version |
| `DEVICE` | Input devices present at start, added, removed and changed |
| `DISPLAY` | The size of the window and of the screen in pixels, the density and the refresh rate, at start and whenever the window changes its size |
| `CAPTURE` | Capture request, release requested with the button, and state change with the buttons held at that moment |
| `CAP` | Mouse event received while capture is on |
| `UNCAP` | Mouse event received without capture |
| `KEY` | Key event, with `forwarded` saying whether it was sent to the PC and `via` saying whether the accessibility service or the activity received it. A key that types a character is logged as `(character)` without its code, so that typed text never reaches a log |
| `KEYSERVICE` | The accessibility service was turned on or off |
| `VIDEO` | Start and end of the image stream of a PC, and every five seconds its size, pictures per second and bit rate |
| `AUDIO` | Start and end of the sound of a PC, and every five seconds its bit rate, how much was dropped and how often the player ran empty. Written by the Quest client; this app plays no sound yet |
| `PCS` | A PC was joined or left |
| `PAIR` | Whether the key of the device is ready, every change in how the device stands with a receiver, and what a try to pair came to. Never the code |
| `SWITCH` | A switch of the active PC: from which to which, whether by key or by touch, and the state of the new PC's connections at that moment |
| `BACK` | The "back" action was invoked |
| `FOCUS` | Window focus change |
| `LIFECYCLE` | Activity state change |
| `NET` | Connection to and disconnection from the receiver, for logs |
| `INPUT` | Connection and disconnection of the input channel of a PC, the version its receiver reported, and the round trip of its pings, summarised every ten pings |
| `CRASH` | Uncaught exception, line by line |

Mouse events have the fields `act` (action), `src` (source), `dev` (device id), `t` (event time in ms, from Android 14 also `tn` in ns), `x`, `y`, `relx`, `rely`, `btn` (button state) and optionally `ab` (the button the action refers to), `vscroll`, `hscroll` and `hist`. The `hist` field holds the earlier samples of the same batch as `time:x:y`.

Lines produced without a connection go to a file in the app's storage (up to 16 MB) and are sent first after the next connect. That includes the time before the phone is paired with the PC that gets the logs. The record of an uncaught exception goes to the same file.

## Known limitations

- Lines sent just before a connection drops can be lost. This shows up as a gap in the `seq` numbers.
- The app does not detect a silent loss of connectivity in which the system does not close the connection. Sending then waits, and once the queue is full further lines are dropped and counted as lost.
- The `seq` numbers start from 1 each time the app is started. The `SESSION` line marks the start of a session.
