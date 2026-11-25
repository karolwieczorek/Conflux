# Conflux Quest

The client for the Quest 3, built with [Meta Spatial SDK](https://developers.meta.com/horizon/documentation/spatial-sdk/). It belongs to stages 6 to 8 of [ROADMAP.md](../../ROADMAP.md), and [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md) is its starting point.

**Versions 0.1.0 to 0.1.2 were run on a Quest 3**, on 2026-11-25. In v0.1.2 the two monitor panels, the mouse, the keyboard, the moving of panels and the sound of the PC work. What the tests showed is in the [brief](../../docs/spatial-client-brief.md#what-the-tests-of-the-client-showed).

## What it does

The app is an immersive app with passthrough: the room stays visible, and three panels stand in it.

- **The main monitor panel** shows the chosen monitor of the active PC. It is a video panel of Spatial SDK (`VideoSurfacePanelRegistration`), and the H.264 decoder of `VideoLink` writes straight into its surface. It is 1.6 m wide and 1.6 m in front of the user.
- **The side monitor panel** shows the next monitor of the same PC, through an image connection of its own. It stands to the right, turned to the user. With a PC that has one monitor it stays empty.
- **The control panel**, below the main one, holds plain Android views: the state of the connections, a field to join a PC by its address, and five buttons.

A monitor panel takes the proportions of its picture once the decoder reports them. Every panel can be grabbed and moved with a controller or a hand.

**The sound of the active PC is played**, through the [audio protocol](../../docs/audio-protocol.md), and follows the active PC as the picture does. **Sound: on** on the control panel turns it off and on, and the choice is kept. The receiver has to be v0.1.2 or later; with an older one the control panel says so and the rest works as before. The volume is that of the headset.

On its very first start the app joins the PC named by `quest.default.pc` in `android/local.properties`, so that a test needs no typing. After that it remembers the joined PCs like the phone app does.

### Input

**A left click of the mouse turns input to the PC on.** From then on the mouse and the keys go to the active PC. The click itself is not sent. **Ctrl+Alt+F3 turns input off** and reaches no PC; it turns it on as well.

This follows from the tests. A mouse connected to the headset sends its events to the window of the activity, wherever the user looks, and never to a panel, so a click of the mouse is free to mean this. The events carry the relative movement also without pointer capture, and go on doing so when the cursor of the headset has reached an edge of its screen.

When input comes on, the app asks for pointer capture through the window of the activity, and the headset grants it. Should it not, the app sends the movement, the buttons and the wheel as the mouse reports them without capture. The window is refused capture while a panel holds the focus, which is the case right after a press on a panel with a controller or a hand; the request then waits until the focus is back.

Input goes off by itself when the system takes the capture away, which a press on a panel with a controller or a hand does, and when the menu of the headset or its keyboard opens. A click of the mouse turns it on again. While input is on, the two input buttons of the control panel read **Input off**. Otherwise **Input: app window** does what the click does, and **Input: this panel** asks for capture through the control panel instead, which was not tried yet.

The keys of a keyboard connected to the headset reach the window of the activity and go to the PC from there.

**Next monitor** and Ctrl+Alt+F2 show the next monitor of the active PC on the main panel, which with two monitors swaps the two panels. **Next PC** and Ctrl+Alt+F1 make the next joined PC the active one. Only the active PC streams its image.

## What is not there yet

Asked for by the user on 2026-11-25, after the first test:

- **Keeping the panels where they were put**, across starts of the app.
- **Leaving a PC**, and with it the history of addresses and the choice of the PC for logs. The logs go to the first joined PC.
- **Input for the headset instead of the PC**: with input off, the mouse and the keyboard should work the control panel. Today a mouse connected to the headset does not reach the panels of the app at all, so its buttons are pressed with a controller or a pinch of the hand.
- **Sound**: there since v0.1.2, see above. Not there: the sound of more than one PC at a time, a volume of its own, and a codec for slow connections.

Also open:

- A panel for each monitor of every PC. There are two monitor panels, both for the active PC, and a PC with more than two monitors shows two of them.
- Previews of passive PCs.
- A handle to move a panel, modelled on the interface of the headset.

## Building

The client is the module `quest` of the Gradle project in [android](../README.md) and is built with it:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat :quest:assembleDebug
```

The APK is created at `quest\build\outputs\apk\debug\quest-debug.apk`, about 63 MB, most of it the native library of the SDK. When `apk.copy.dir` is set in `local.properties`, every build copies it there as `conflux-quest-debug.apk`, next to the `app-debug.apk` of the phone app. The two apps have different application ids (`hypnagogia.conflux.quest` and `hypnagogia.conflux.mouseprobe`) and install side by side.

Tool versions: Meta Spatial SDK 0.15.0 (`meta-spatial-sdk`, `-toolkit` and `-vr` from Maven Central), `minSdk` and `targetSdk` 34 as in the samples of the SDK, and otherwise those of the phone app: Android Gradle Plugin 9.5.2, Gradle 9.6.0, `compileSdk` 37.2.

The Gradle plugin of the SDK (`com.meta.spatial.plugin`) is not applied, and every sample of the SDK applies it, but the first test showed that the app starts and runs without it.

- It was tried: with `id("com.meta.spatial.plugin") version "0.15.0"` the build script of this module no longer compiles. Gradle reports an unresolved reference at the block `compileSdk { version = release(37) { ... } }`, which is the way Android Gradle Plugin 9 writes it. The plugin is made for Android Gradle Plugin 8.11.1, which the samples use together with Kotlin 2.1.0 and Gradle 9.4.1.
- What it holds, read from its jar: the export of scenes from Meta Spatial Editor, the compiling of custom shaders, the generation of code for custom components described in XML, hot reload over ADB, and usage telemetry. The client has no scene file, no shader and no component of its own, and its scene is built in code. Nothing in the jar adds anything to an app that has none of these.
- Should the plugin be needed later, for a scene from the editor or a shader, the way out is a Gradle project of its own for this module, in a sibling directory, with the tool versions of the samples. The phone app keeps its versions. The module `shared` can be included in that project by its path.

The libraries themselves, built with the older tools, compile here without change.

The connections, the protocols, the list of PCs and the handling of keys come from the module [shared](../shared), which the phone app uses as well.

## Logs

The headset is not connected by cable, so the logs sent to the receiver are the only view of a test. The client writes the lines of the phone app, listed in the [README of the Android project](../README.md#logs), and these of its own:

| Tag | Meaning |
|---|---|
| `SESSION` | Carries `client=quest` and the version of Spatial SDK, which tells its sessions from those of the phone app |
| `QUEST` | A step of the start-up and of the panels, in order: `registerFeatures`, `onCreate before the SDK`, `onCreate after the SDK`, `asset loader set up`, `registerPanels`, `onSceneReady`, the entities, `main panel surface received` and `side panel surface received`, `main: show` and `side: show`, `picture` with the size the decoder reported, `panel resized` |
| `STATE` | Every five seconds: input, capture, focus of the two windows, the image of both monitor panels, the counters of movement with and without capture, and how many keys arrived through the window and through the panel |
| `CAPTURE` | `input on` with what turned it on, `request` with the window asked through and the focus at that moment, `deferred` when the window has no focus yet, `state=on` or `state=off`, `not granted` when no answer came within a second, `input off` with the reason |
| `CAP`, `UNCAP`, `KEY` | As in the phone app, with `route=` or `via=` saying whether the event came through the `panel` or the `window` of the activity. Of uncaptured movement every twentieth event is logged. `forwarded=true` on an `UNCAP` line marks an event that was sent to the PC without capture |
| `FOCUS` | Focus of the window of the activity (`window=`) and of the control panel (`panel=`) |
| `LIFECYCLE` | Activity state changes, and `session=` for the state of the VR session |
| `AUDIO` | `started` with the sample rate and the size of the player's buffer, `ended` with the reason, `unsupported` for a receiver without sound. Every five seconds: the bit rate, `received_ms`, `dropped_ms` for sound thrown away because the player was full, `waiting_ms` for sound in the player, `starts` for how often sound began on an empty player, and `underruns` |
| `ERROR` | A caught exception with the step it happened in |

An uncaught exception is written to a file on the headset and sent as `CRASH` lines on the next start, so after a crash the app has to be started once more. A crash inside the native library of the SDK leaves no such record; the last `QUEST` line then shows how far the start got.

As everywhere in the project, a key that types a character is logged without saying which one.

## The next test

What is still open, and what the next test in the headset should look at, is in [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md#what-is-still-open-after-these-tests).
