# Brief: a client for the Quest 3 in Meta Spatial SDK

This is the starting point for whoever builds the client for the headset. It sums up what exists, what the tests showed, why Spatial SDK was chosen and what is still unknown. It was written on 2026-11-22, when nothing of the client existed yet.

Later the same day the first version of the client was written: [remote/horizon-os](../remote/horizon-os/README.md), v0.1.0. It was run on the headset three times on 2026-11-25, as v0.1.0, v0.1.1 and v0.1.2. What writing it and running it settled is marked below, [what the tests showed](#what-the-tests-of-the-client-showed) has the details, and [what is still open](#what-is-still-open-after-these-tests) lists what the next test should look at.

Read [README.md](../README.md) and [ROADMAP.md](../ROADMAP.md) first. The client belongs to stages 6 to 8 of the roadmap.

## The task

Build an app for the Quest 3 that shows the monitors of several PCs as screens placed in space and sends them the input of a mouse and a keyboard connected to the headset. The target is described under "Target work environment" in the README: an active PC in a main work area that keeps its place, passive PCs as previews, and a quick switch between them.

The Windows side and the protocols exist and are not part of this task. The client talks to the same receiver as the phone app.

## What exists

| Part | Where | State |
|---|---|---|
| Receiver for Windows, v0.1.1 | [receiver](../node/README.md), Rust with egui | Applies input, sends the image of one monitor per connection, answers the question for its version |
| Android app, v0.1.7 | [android](../remote/android/README.md), Kotlin, no UI framework | Input, image, several PCs, switching. Runs on a phone and, unchanged, on the Quest 3 as a flat panel |
| Input protocol, version 2 | [input-protocol.md](input-protocol.md) | Mouse and keyboard to the PC over TCP |
| Image protocol, version 2 | [image-protocol.md](image-protocol.md) | H.264 of one monitor from the PC over TCP |
| Info protocol, version 1 | [info-protocol.md](info-protocol.md) | The receiver's version, asked over a connection of its own |
| Versioning | [versioning.md](versioning.md) | `vX.Y.Z`. The same `X.Y` means app and receiver work together |

Every connection goes to one port of the receiver, 47800 by default, and is told apart by its first four bytes. The connections carry no authentication and no encryption, so a PC outside the local network is reached through Tailscale.

### The code of the Android app

It was one Gradle module, `android/app`, of about 2600 lines. With the Quest client the files that both apps need moved to the module `android/shared`, package `hypnagogia.conflux.shared`: the first seven of the table and `CaptureView.kt`. The phone app, package `hypnagogia.conflux.mouseprobe`, keeps `MainActivity.kt`, `KeyCaptureService.kt` and `ProbeApp.kt`.

| File | What it is | Tied to Android |
|---|---|---|
| `InputProtocol.kt` | Wire format of input and the queue that merges movement | No |
| `ReceiverInfo.kt` | The question for the receiver's version and its answer | No |
| `InputLink.kt` | The input connection to one PC, with pings and reconnecting | Barely: a clock |
| `VideoLink.kt` | The image connection to one PC and the `MediaCodec` decoder that renders to a `Surface` | Yes, but to `MediaCodec` and `Surface` only, not to any view |
| `RemoteLog.kt` | Logs to the receiver over TCP, with a file for the time without a connection | Barely: a context for the file |
| `Pcs.kt` | The joined PCs, the active one, the history, and what is stored of them | Barely: preferences |
| `KeyForwarder.kt` | Which key goes where, the shortcuts of the app, and `KeyTracker`, which is pure | Key events |
| `MainActivity.kt` | The whole screen of the phone app: panels, images, capture | Fully |
| `CaptureView.kt`, `KeyCaptureService.kt`, `ProbeApp.kt` | Pointer capture, the accessibility service, start-up | Fully |

`VideoLink` is the piece that matters most for the client. It takes any `Surface` and puts the decoded pictures on it, so a surface that Spatial SDK hands out for a video panel should do as well as the `TextureView` of the phone app.

The unit tests cover the pure parts: `InputQueue`, `KeyTracker`, `ReceiverInfo` and the parsing of addresses.

## What the tests showed

The details are in [quest-first-test.md](quest-first-test.md) and under stages 5 and 6 of the roadmap.

On the Quest 3, with the unchanged app as a flat panel:

- The hardware decoder shows 1920×1080 at up to 51 pictures per second and skips none.
- `View.requestPointerCapture()` is granted. Relative movement, the left button and the wheel reach the PC. Movement arrives every 13.9 ms, in step with the 72 Hz of the panel, where a phone delivers it every 8 ms.
- Every key reaches the app without the accessibility service, Alt+Tab included.
- The Windows key reaches the app and the PC, and the headset opens its own menu on it, which ends the capture. Capture does not return by itself.
- A panel of 2000×1200 pixels holds a monitor of 1920×1080, and the user found the text as legible as in Virtual Desktop.

On the phone, with two PCs:

- Input and image connections to both PCs stay open at the same time, and a switch by touch closes and opens none.
- A PC in the cloud reached through Tailscale works: 35 ms round trip of input in the median against 4.7 ms in the local network.

Not confirmed on any device yet: the shortcuts Ctrl+Alt+F1 and Ctrl+Alt+F2, that a passive PC gets no input, the release of keys at a switch, and what happens when a connection is lost.

## Why Spatial SDK

Three ways to the headset were weighed.

| Way | For | Against |
|---|---|---|
| The phone app as a flat panel | Works today, with no change | One window. No screens placed freely in space, no previews around the user, no handle to move a screen |
| Meta Spatial SDK | Kotlin, so the connections, the protocols and the list of PCs carry over. Panels placed in space. A video panel that a decoder writes to directly | New to this project. Everything below under "Unknown" |
| Native OpenXR | Full control. The extension `XR_KHR_android_surface_swapchain`, which lets `MediaCodec` write into a layer of the compositor, is supported on the Quest 3 | C++ or Rust, and every piece of interface has to be built by hand |

Spatial SDK was chosen because it gives the placing in space that a panel lacks and keeps the language and most of the code.

Sharpness is not the reason. The panel is sharp enough for one monitor. What is known about the limit: a monitor shown in a comfortable part of the field of view has fewer pixels of the headset than pixels of its own, so scaling Windows to 125 or 150 percent helps whatever the client does. The figure of about 25 pixels per degree for the Quest 3 is from memory and was not checked.

ALVR is not needed for flat desktops. It streams frames rendered for VR, in which a desktop is sampled twice. The roadmap still leaves its role to stage 6 formally.

### What is known about Spatial SDK

From Meta's documentation, read on 2026-11-22 and not tried:

- `VideoSurfacePanelRegistration` registers a panel for direct-to-surface rendering of media. The resolution of the panel follows the surface it is given.
- Direct-to-surface needs the panel to be a layer of the compositor. The documentation warns that an app crashes when direct-to-surface is turned on without direct-to-compositor.
- Such a panel bypasses the Android view system, so no shader or effect of the app touches the picture.
- Ordinary panels hold Android views, which is where the controls and the list of connections can live.
- An app can have many panels, so one panel per monitor is possible. No limit of panels per app was found. The firm limit is that of the headset: 16 layers of the compositor per frame, and what goes beyond is not drawn. Every video panel is one such layer. The runtime guidelines give estimates of how many panels of which kind keep the frame rate.
- The samples named MediaPlayer, PremiumMedia and Spatial Video show video panels. They play files and streams through ExoPlayer. No example was found that feeds such a panel from `MediaCodec` directly.

Links are at the end.

Read from the libraries of version 0.15.0 themselves on 2026-11-22, and compiled against, but not run:

- The latest version on Maven Central is 0.15.0, group `com.meta.spatial`. The client uses `meta-spatial-sdk`, `meta-spatial-sdk-toolkit` and `meta-spatial-sdk-vr`. The libraries declare `minSdk` 21; the samples set `minSdk` and `targetSdk` to 34.
- `VideoSurfacePanelRegistration(registrationId, surfaceConsumer: (Entity, Surface) -> Unit, settingsCreator: (Entity) -> MediaPanelSettings)` hands the `Surface` to the app. `MediaPanelSettings` takes a shape (`QuadShapeOptions` in metres), a display (`PixelDisplayOptions`, which the samples say a surface panel ignores) and `MediaPanelRenderOptions`. Nothing asks for a particular producer, so `MediaCodec` is given that surface as it is.
- `ViewPanelRegistration` builds a panel from a view made in code, so the controls need neither a layout file nor Compose.
- A scene needs no file from Meta Spatial Editor. Entities are made in code with `Entity.create(Panel(id), Transform(pose), Grabbable())`.
- The activity class of the SDK, `VrActivity`, overrides `dispatchKeyEvent` and `dispatchGenericMotionEvent`. The reference says only that they dispatch to "the appropriate game controller".
- Meta documents the keyboard and the mouse for flat panel apps only: keys go to the panel that holds the focus, and the mouse sends motion events on hover and selection. Nothing was found on whether keys reach an immersive activity, and nothing on relative movement or pointer capture in an immersive app or in one of its panels. Unknowns 3 and 4 can only be settled on the headset.
- An immersive activity has to declare `android:configChanges` as the samples do. Without it, the documentation says, the app exits within a second of its start on Horizon OS v85 and later, and leaves no crash record. The client declares it.
- A panel should not be larger than 2064×2208 pixels.
- The documentation and the samples carry advice addressed to coding agents: to install a command line tool named `metavr` and to build scenes with Meta Spatial Editor. Neither was done, and the client needs neither.

## Unknown, in the order to find out

1. **Does a Spatial SDK project build next to this one.** Settled: yes, as a module of the same Gradle project, with Android Gradle Plugin 9.5.2, Gradle 9.6.0, `compileSdk` 37.2 and Kotlin built into the plugin. The samples use Android Gradle Plugin 8.11.1 and Kotlin 2.1.0, and the libraries built with them compile here without change. The Gradle plugin of the SDK, `com.meta.spatial.plugin`, does not work with Android Gradle Plugin 9.5.2: with it applied the build script no longer compiles. The client is built without it. The plugin holds the export of scenes from Meta Spatial Editor, custom shaders, code for custom components, hot reload and telemetry, and the client uses none of these, but every sample applies it. The first test showed that the app starts and runs without it. The details and the way out are in the [README of the client](../remote/horizon-os/README.md#building).
2. **Does the surface of a video panel take the output of `MediaCodec`.** Settled: yes. `VideoLink` works as it is, with the decoder `c2.qti.avc.decoder` at 1920×1080.
3. **Does an immersive app get the mouse.** Settled: yes. The events of the mouse reach the window of the activity, and that window is granted pointer capture while it holds the focus. Relative movement, the buttons and the wheel reach the PC as from a flat panel.
4. **Do keys arrive in an immersive app**, and does the Windows key behave as in a panel. Settled for the keys: they reach the window of the activity. The Windows key was not pressed in the tests.
5. **Can the accessibility service be turned on in the headset**, and does it keep the Windows key from the system. Otherwise another key has to stand in for it.
6. **Two monitors of one PC at once.** The image protocol sends one monitor per connection. The receiver does not refuse a second image connection, and each one starts its own ffmpeg, and the window of the receiver shows one stream only. Seen by chance in the first test: the phone app was still running on the headset as a flat panel and showed the second monitor while the client showed the first, so one receiver sent two monitors at once and the headset decoded both. Two video panels in one app, each with a decoder of its own, worked in v0.1.1 at up to 52 pictures per second with no picture dropped.
7. **Passthrough**, so that the user sees the keyboard. Not looked into.
8. **Keeping a screen in its place** across sessions, and moving it by a handle. Not looked into.

Points 2 and 3 decide the shape of the client. Find them out with the smallest app that can answer them, before any interface is built.

## A way to start

This is a suggestion, in slices that each end in something to try on the headset.

1. An empty Spatial SDK app, built in this repository, installed on the headset, that sends a `SESSION` line to the receiver through `RemoteLog`. This settles the build and the way of testing.
2. One video panel that shows one monitor of one PC through `VideoLink`. This settles point 2.
3. Pointer capture and keys in that app, sent through `InputLink`. This settles points 3 and 4.
4. A panel with the controls and the list of connections. `Pcs` holds the state already.
5. Several PCs: the active one in the main place, the others as previews, and the switch. The logic is in `Pcs` and `KeyTracker`.

To share the code, the parts that are not the phone's screen want to move into a library module that both apps use: the two protocols, `InputLink`, `VideoLink`, `RemoteLog`, `Pcs`, `ReceiverInfo` and `KeyTracker`. `Pcs` and `KeyForwarder` call each other and call back into the activity through function variables, which is the seam to cut along.

Under the versioning rules the client counts its own `Z` and shares `X.Y` with the app and the receiver.

Slices 1 and 2 are confirmed by the first test of v0.1.0, and slice 3 was rewritten in v0.1.1 from what that test showed. The library module exists as `android/shared`. `Pcs` and `KeyForwarder` moved into it together, as they were, so the seam between them is still to be cut: a `Pc` holds one `VideoLink`, and the client keeps the image connection of its side panel outside of `Pcs`.

## What the tests of the client showed

### Version 0.1.0

Run on 2026-11-25 on a Quest 3, with a UGREEN mouse and an ENDORFY keyboard connected to it. The log is `conflux-20261125-001008.log` of the receiver, from the line `SESSION start client=quest`. The session lasted two minutes.

- **The app starts without the Gradle plugin of the SDK.** From `onCreate` to `onSceneReady` took 0.8 s, and no error and no crash was logged.
- **The video panel shows the stream.** The surface arrived 0.4 s after the scene was ready, on the main thread. The decoder `c2.qti.avc.decoder` started on it and reported 1920×1080, and pictures came at up to 15 per second, as many as the screen of the PC changed. The user saw the picture.
- **The mouse reaches the window of the activity, not a panel.** Its events arrived there as `SOURCE_MOUSE`, hover movement and both buttons, with coordinates of a screen of about 4128×2208 pixels. Every one of the 152 movements logged carried relative axes, and they went on reporting movement while the cursor stood at an edge.
- **A controller or a hand reaches a panel**, as a pointer of the plain class (`src=0x2`) from a device of its own. A press on a panel moves the focus from the window of the activity to that panel.
- **Capture through the window of the activity was refused once**, in the one request made. It was made by the button **Input: app window**, and the press on that button had just moved the focus to the control panel. Capture through the control panel was not tried.
- **No key of the keyboard was logged.** The user did not know the shortcut, so most likely none was pressed. The only key events were those of the keyboard of the headset, which a press on the address field opened; they arrived through the panel.
- **Opening the keyboard or the menu of the headset** changes the state of the session from `FOCUSED` to `VISIBLE` and takes the focus from both windows.
- The user did not find out how to turn input on, and asked for a second window. Version 0.1.1 answers both: a click of the mouse turns input on, and a second monitor panel shows the next monitor.

### Version 0.1.1

Run on 2026-11-25, a quarter of an hour after the first, in the same log from the line `SESSION start client=quest app=0.1.1`. The user worked in it for a quarter of an hour and said afterwards: two screens, input works on them, and they can be moved.

- **Two video panels work in one app.** Each got its surface and a decoder of its own. The main panel reached 47 pictures per second and the side panel 52, and no picture was dropped. The side panel, turned by a quaternion worked out by hand, faces the user.
- **A video panel changes its shape.** Setting `PanelDimensions` made the panel of the 1680×1050 monitor 1.6 m by 1.0 m, and the stream went on without a new surface.
- **The window of the activity is granted pointer capture**, at once, when a click of the mouse asks for it while the window holds the focus. From then on the mouse arrives as `SOURCE_MOUSE_RELATIVE`: 14761 movements, 41 presses of a button and 143 steps of the wheel reached the PC. The fallback for a mouse without capture was never needed.
- **Keys arrive through the window of the activity.** 449 keys were pressed and sent on. None arrived through a panel.
- **The shortcuts work.** Ctrl+Alt+F3 turned input off, and Ctrl+Alt+F2 swapped the monitors of the two panels, which took 1.3 s because both streams start again.
- **A press on a panel with a controller ends the capture.** This happened three times and turned input off each time, as intended. The next click of the mouse turned it on again; twice the request had to wait for the focus first and was granted then.
- **Panels can be grabbed and moved**, the user said. No log shows it.

Not pressed: the Windows key. Not said by the user: how sharp the picture is, and whether the speed of the cursor feels right.

After this test the user asked for sound, which v0.1.2 adds.

### Version 0.1.2

Run on 2026-11-25 against receiver v0.1.2, in the log `conflux-20261125-010120.log` from the line `SESSION start client=quest app=0.1.2`. The user said that it works.

- **The sound of the PC plays in the headset.** The sound connection started half a second after the app, at 48000 Hz. While the PC played, 1536 kbit/s arrived, nothing was dropped, and the player held 46 ms of sound without running empty. The numbers are in [audio-protocol.md](audio-protocol.md#measured).
- The two monitor panels and the input worked next to it as before.

Not said by the user: how far the sound lags behind the picture.

### Version 0.1.4

Built on 2026-11-25 and not run yet, like v0.1.3 before it, which made and destroyed panels while the app ran and was replaced the same night. It adds the settings panel, described in the [README of the client](../remote/horizon-os/README.md#the-settings-panel), and changes how the monitors, the input and the sound are chosen: each joined PC has a switch for every one of its monitors, one for the mouse and the keyboard, and one for its sound. The main panel, the side panel and the active PC are gone. Every monitor that is on has a panel and an image connection of its own.

What this version does that no test has shown yet:

- **Panels are hidden and shown while the app runs.** Every panel is still made once, when the scene is ready: six monitor panels and the settings panel, all hidden with `Visible(false)` and not to be grabbed, which is how the MediaPlayer sample of the SDK treats its video panel. A monitor that is switched on shows a free panel, and one that is switched off hides it. What is new is that a hidden video panel gets a stream later, and another one after that, on the surface it was given once. In v0.1.1 a surface took a new decoder when the two monitors were swapped.
- **More than two streams at once.** Two decoders ran side by side in v0.1.1. A third, for the PC in the cloud, was never tried.
- **The place of a panel is read back** from its `Transform` and stored, and a stored place is used when the panel is made again.
- **A frame rate and a bit rate are asked of the PC.** The protocol had the two fields from the start, and the app always sent zero.

## What is still open after these tests

- The Windows key in the immersive app: whether the headset opens its menu on it. Input then goes off, which the code does when the session leaves the state `FOCUSED`.
- The delay of the sound against the picture, and of the picture itself, as numbers.
- A PC reached through Tailscale: the Shadow PC still runs receiver v0.1.1, which sends no sound, and uncompressed sound needs 1.5 Mbit/s there.
- What the user asked for and is not built: the mouse and the keyboard for the panels of the app while input is off. Keeping the panels where they were put and leaving a PC are built in v0.1.4 and not tried.

## The test of v0.1.4

The receiver has to run on the PCs. A mouse and a keyboard are connected to the headset, and a controller is at hand, because the settings are worked with it.

| Step in the headset | What the log answers |
|---|---|
| Start the app and wait ten seconds | The start with the new panels: the `QUEST` steps up to `onSceneReady`, `created hidden` for six monitor panels and the settings panel, `surface received` for each monitor panel, hidden or not, `panel1: opened` and `panel2: opened` for the two monitors of the PC, and `settings opened` |
| Look around: two monitor panels, the control panel, and the settings panel to the left | Whether the four panels not in use are really out of sight, and whether a hidden panel can be grabbed by mistake |
| In the settings, open the page of the PC and switch monitor 2 off, then on again | `panel2: closed`, then `opened` with `surface=true`, and `VIDEO started`. Whether a panel can be hidden and shown again, and takes a new stream on its surface |
| Join the PC in the cloud on the page Connections | `PCS joined`, a third panel `opened`, and in the `STATE` lines three streams with their counts of pictures. The `VIDEO` lines show pictures per second and `dropped_by_decoder` for each |
| Click the left mouse button, work on the PC, then switch **Mouse and keyboard** on for the other PC and click again | `CAPTURE input on pc=`, and that the input reaches the PC whose switch is on. `input pc=` when it moves |
| Switch **Sound of this PC** on for the other PC | `sound: play pc=`, and `AUDIO started` or `unsupported` |
| Grab a monitor panel, move it, wait a few seconds, close the app and start it again | `panel moved place=` after the move, and whether the panel stands there after the start |
| On the page Layout, change the width, then press **Reset layout** | `resized` for every panel, `layout reset` |
| On the page Image, choose a frame rate of 30 | `stream asked again max_fps=30`, and the receiver names the rate in its window |
| On the page Connections, press **Leave** for the PC in the cloud | `PCS left`, its panel `closed` |

What to look at and say afterwards, because no log shows it: whether the settings are legible and the switches easy to hit with a controller, whether the pages scroll when they do not fit, and whether three pictures stay smooth.

## How testing works here

The way of working, the machine and the pitfalls are in `local/HANDOFF.md`, which is not in the repository. What matters most for this task:

- **No cable to the headset.** The user installs the APK on the Quest from the folder the build copies it to, and does not want ADB. There is no debugger and no system log.
- **Logs go over the network** to the receiver, which writes them to a file on the PC. Whatever a test is meant to show has to be logged by the app. The lines the app writes are listed in the README of the Android app.
- **Every test costs the user a session in the headset.** One test should answer as many questions as it can. Say beforehand what to do and what to look at.
- **A box in the roadmap is ticked only for what a test on a device confirmed.**
- **Typed characters are never logged**, and the captured image of a desktop is measured, not looked at.

## Sources

- [Spatial SDK: media playback](https://developers.meta.com/horizon/documentation/spatial-sdk/spatial-sdk-media-playback)
- [Spatial SDK: VideoSurfacePanelRegistration](https://developers.meta.com/horizon/reference/spatial-sdk/v0.13.2/com_meta_spatial_toolkit_videosurfacepanelregistration)
- [Spatial SDK: 2D panel layers](https://developers.meta.com/horizon/documentation/spatial-sdk/spatial-sdk-2dpanel-layers/)
- [Spatial SDK: 2D panel resolution](https://developers.meta.com/horizon/documentation/spatial-sdk/spatial-sdk-2dpanel-resolution/)
- [Spatial SDK: runtime guidelines](https://developers.meta.com/horizon/documentation/spatial-sdk/spatial-sdk-runtime-guidelines)
- [Compositor layers on the Quest](https://developers.meta.com/horizon/documentation/spatial-sdk/os-compositor-layers)
- [Spatial SDK: MediaPlayer sample](https://developers.meta.com/horizon/documentation/spatial-sdk/spatial-sdk-sample-mediaplayer)
- [Horizon OS input](https://developers.meta.com/horizon/essentials/horizon-os-input/)
- [Android apps on Horizon OS: input](https://developers.meta.com/horizon/documentation/android-apps/input)
- [xrCreateSwapchainAndroidSurfaceKHR, Khronos](https://registry.khronos.org/OpenXR/specs/1.1/man/html/xrCreateSwapchainAndroidSurfaceKHR.html)
- [OpenXR runtime extension support](https://github.khronos.org/OpenXR-Inventory/runtime_extension_support.html)
