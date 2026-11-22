# Conflux Quest

The client for the Quest 3, built with [Meta Spatial SDK](https://developers.meta.com/horizon/documentation/spatial-sdk/). It belongs to stages 6 to 8 of [ROADMAP.md](../../ROADMAP.md), and [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md) is its starting point.

**Version 0.1.0 was built and never run.** It compiles and its APK is complete, but when this was written nobody had started it on a headset. Everything below describes what the code is meant to do. The first test decides what of it is true.

## What it does

The app is an immersive app with passthrough: the room stays visible, and two panels stand in it.

- **The monitor panel** shows one monitor of the active PC. It is a video panel of Spatial SDK (`VideoSurfacePanelRegistration`), and the H.264 decoder of `VideoLink` writes straight into its surface. It is 1.6 m wide and 1.6 m in front of the user, and it takes the proportions of the picture once the decoder reports them.
- **The control panel**, below it, holds plain Android views: the state of the connections, a field to join a PC by its address, and four buttons.

Both panels can be grabbed and moved with a controller or a hand.

On its very first start the app joins the PC named by `quest.default.pc` in `android/local.properties`, so that a test needs no typing. After that it remembers the joined PCs like the phone app does.

### Input

**Input: this panel** and **Input: app window** turn input to the PC on, and so does Ctrl+Alt+F3. From then on the keys go to the active PC, and the app asks for pointer capture so that the mouse does too. The two buttons ask through different windows: the control panel, or the window of the activity. Which of them an immersive app is granted, if any, is not known, which is why both exist. Ctrl+Alt+F3 asks through the window the key arrived in.

Keys are forwarded also when capture is refused. Capture that the system takes away, for example on the Windows key, turns input off as a whole. Ctrl+Alt+F3 turns it off by hand and reaches no PC.

**Next monitor** and Ctrl+Alt+F2 show the next monitor of the active PC. **Next PC** and Ctrl+Alt+F1 make the next joined PC the active one. Only the active PC streams its image, because there is one monitor panel so far.

## What is not there yet

- One panel per monitor, and with it two monitors of one PC or several PCs at the same time.
- Previews of passive PCs.
- A place for the panels that is kept across sessions, and a handle to move them.
- Leaving a PC, the history of addresses and the choice of the PC for logs. The logs go to the first joined PC.
- The cursor of the mouse on the panels of the app. Whether a mouse connected to the headset can press the buttons of the control panel is not known; a controller or a pinch of the hand should.

## Building

The client is the module `quest` of the Gradle project in [android](../README.md) and is built with it:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat :quest:assembleDebug
```

The APK is created at `quest\build\outputs\apk\debug\quest-debug.apk`, about 63 MB, most of it the native library of the SDK. When `apk.copy.dir` is set in `local.properties`, every build copies it there as `conflux-quest-debug.apk`, next to the `app-debug.apk` of the phone app. The two apps have different application ids (`hypnagogia.conflux.quest` and `hypnagogia.conflux.mouseprobe`) and install side by side.

Tool versions: Meta Spatial SDK 0.15.0 (`meta-spatial-sdk`, `-toolkit` and `-vr` from Maven Central), `minSdk` and `targetSdk` 34 as in the samples of the SDK, and otherwise those of the phone app: Android Gradle Plugin 9.5.2, Gradle 9.6.0, `compileSdk` 37.2.

The Gradle plugin of the SDK (`com.meta.spatial.plugin`) is not applied, and every sample of the SDK applies it, so this is the first thing to suspect when the app does not start.

- It was tried: with `id("com.meta.spatial.plugin") version "0.15.0"` the build script of this module no longer compiles. Gradle reports an unresolved reference at the block `compileSdk { version = release(37) { ... } }`, which is the way Android Gradle Plugin 9 writes it. The plugin is made for Android Gradle Plugin 8.11.1, which the samples use together with Kotlin 2.1.0 and Gradle 9.4.1.
- What it holds, read from its jar: the export of scenes from Meta Spatial Editor, the compiling of custom shaders, the generation of code for custom components described in XML, hot reload over ADB, and usage telemetry. The client has no scene file, no shader and no component of its own, and its scene is built in code. Nothing in the jar adds anything to an app that has none of these.
- If the first test shows that the app does not start without it, the way out is a Gradle project of its own for this module, in a sibling directory, with the tool versions of the samples. The phone app keeps its versions. The module `shared` can be included in that project by its path.

The libraries themselves, built with the older tools, compile here without change.

The connections, the protocols, the list of PCs and the handling of keys come from the module [shared](../shared), which the phone app uses as well.

## Logs

The headset is not connected by cable, so the logs sent to the receiver are the only view of a test. The client writes the lines of the phone app, listed in the [README of the Android project](../README.md#logs), and these of its own:

| Tag | Meaning |
|---|---|
| `SESSION` | Carries `client=quest` and the version of Spatial SDK, which tells its sessions from those of the phone app |
| `QUEST` | A step of the start-up and of the panels, in order: `registerFeatures`, `onCreate before the SDK`, `onCreate after the SDK`, `asset loader set up`, `registerPanels`, `onSceneReady`, the entities, `monitor panel surface received`, `show`, `picture` with the size the decoder reported |
| `STATE` | Every five seconds: input, capture, focus of the two windows, the image of the active PC and the counters of movement |
| `CAPTURE` | `request` with the window asked through and the focus at that moment, `state=on` or `state=off`, `not granted` when no answer came within a second, `input off` with the reason |
| `CAP`, `UNCAP`, `KEY` | As in the phone app, with `route=` or `via=` saying whether the event came through the `panel` or the `window` of the activity. Of uncaptured movement every twentieth event is logged |
| `FOCUS` | Focus of the window of the activity (`window=`) and of the control panel (`panel=`) |
| `LIFECYCLE` | Activity state changes, and `session=` for the state of the VR session |
| `ERROR` | A caught exception with the step it happened in |

An uncaught exception is written to a file on the headset and sent as `CRASH` lines on the next start, so after a crash the app has to be started once more. A crash inside the native library of the SDK leaves no such record; the last `QUEST` line then shows how far the start got.

As everywhere in the project, a key that types a character is logged without saying which one.

## The first test

What to do in the headset, and what each step answers, is in [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md#the-first-test-of-v010).
