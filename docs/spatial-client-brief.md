# Brief: a client for the Quest 3 in Meta Spatial SDK

This is the starting point for whoever builds the client for the headset. It sums up what exists, what the tests showed, why Spatial SDK was chosen and what is still unknown. It was written on 2026-11-22, when nothing of the client existed yet.

Read [README.md](../README.md) and [ROADMAP.md](../ROADMAP.md) first. The client belongs to stages 6 to 8 of the roadmap.

## The task

Build an app for the Quest 3 that shows the monitors of several PCs as screens placed in space and sends them the input of a mouse and a keyboard connected to the headset. The target is described under "Target work environment" in the README: an active PC in a main work area that keeps its place, passive PCs as previews, and a quick switch between them.

The Windows side and the protocols exist and are not part of this task. The client talks to the same receiver as the phone app.

## What exists

| Part | Where | State |
|---|---|---|
| Receiver for Windows, v0.1.1 | [receiver](../receiver/README.md), Rust with egui | Applies input, sends the image of one monitor per connection, answers the question for its version |
| Android app, v0.1.7 | [android](../android/README.md), Kotlin, no UI framework | Input, image, several PCs, switching. Runs on a phone and, unchanged, on the Quest 3 as a flat panel |
| Input protocol, version 2 | [input-protocol.md](input-protocol.md) | Mouse and keyboard to the PC over TCP |
| Image protocol, version 2 | [image-protocol.md](image-protocol.md) | H.264 of one monitor from the PC over TCP |
| Info protocol, version 1 | [info-protocol.md](info-protocol.md) | The receiver's version, asked over a connection of its own |
| Versioning | [versioning.md](versioning.md) | `vX.Y.Z`. The same `X.Y` means app and receiver work together |

Every connection goes to one port of the receiver, 47800 by default, and is told apart by its first four bytes. The connections carry no authentication and no encryption, so a PC outside the local network is reached through Tailscale.

### The code of the Android app

All of it is in one Gradle module, `android/app`, package `hypnagogia.conflux.mouseprobe`, about 2600 lines.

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

## Unknown, in the order to find out

1. **Does a Spatial SDK project build next to this one.** The Android project uses Android Gradle Plugin 9.5.2, Gradle 9.6.0, `compileSdk` 37.2, `minSdk` 26 and Kotlin built into the plugin. What Spatial SDK requires was not looked up.
2. **Does the surface of a video panel take the output of `MediaCodec`.** If it does, `VideoLink` works as it is.
3. **Does an immersive app get the mouse.** Pointer capture works for a flat panel. Whether an immersive activity can capture the pointer, and through which view, is open. If it cannot, the phone stays as a bridge for input, which works today.
4. **Do keys arrive in an immersive app**, and does the Windows key behave as in a panel.
5. **Can the accessibility service be turned on in the headset**, and does it keep the Windows key from the system. Otherwise another key has to stand in for it.
6. **Two monitors of one PC at once.** The image protocol sends one monitor per connection. The receiver does not refuse a second image connection, and each one starts its own ffmpeg, but this was never tried, and the window of the receiver shows one stream only. How many streams the headset decodes at once is not known either. Two were decoded at once on the phone.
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
