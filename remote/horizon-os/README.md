# Conflux Remote Horizon OS

Conflux Remote for Horizon OS, the system of the Quest 3, built with [Meta Spatial SDK](https://developers.meta.com/horizon/documentation/spatial-sdk/). It belongs to stages 6 to 8 of [ROADMAP.md](../../ROADMAP.md), and [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md) is its starting point.

**Version 0.2.10:**

- Look and click: turn your head to a screen of another PC, and a left click or a tap of Ctrl moves the mouse and the keyboard there. The screen has an amber frame when the click would do that.
- While input is off, a click starts it on the PC whose screen you look at.
- A switch for it on the page **Input** of the settings. It is on by default.
- The release of the click that starts input no longer goes to the PC.

What a test should look at is in [the test of v0.2.10](#the-test-of-v0210).

**Version 0.2.9:**

- An upright screen, such as that of a phone, is as tall as a 16:9 monitor and narrower. Other screens keep their size.

**Version 0.2.8:**

- The version number is the same as that of Remote Android.

**Version 0.2.7:**

- The app is called Conflux Remote, and what was called the receiver of a PC is called its node.

**Version 0.2.6:**

- The page **Battery** says how much of the processor this app uses, and which of its threads use it.
- A switch for the performance the app asks of the headset, low or high. It is an experiment.

What a test should look at is in [the test of v0.2.6](#the-test-of-v026).

**Version 0.2.5:**

- The temperature of the battery says where it stands: cold, normal, warm or hot.
- Two buttons on the page **Battery** open the pages of Android's settings that say how much of the battery each app used.

What a test should look at is in [the test of v0.2.5](#the-test-of-v025).

**Version 0.2.4:**

- A page **Battery** in the settings: the level of the battery of the headset, the power source, the rate at which it gains or loses charge, and details of the battery and of the heat of the headset.
- The header of the settings shows the battery. It is yellow while the headset is plugged in and loses charge, and red and pulsing while the battery is low.
- The readings of the battery go to the log.

What a test should look at is in [the test of v0.2.4](#the-test-of-v024).

**Version 0.2.3:**

- The dash of the pairing code appears right after the fourth and the eighth character.

**Version 0.2.2:**

- The field for the pairing code groups the characters and makes the letters capital ones as they are typed, and ends at twelve characters.

**Version 0.2.1:**

- Switching a monitor or the sound off no longer ends the app.

**Version 0.2.0:**

- Every connection is TLS 1.3.
- The headset has to be paired with the node of a PC, on the page of that PC in the settings. A pairing lasts a week.
- The control panel and the column of the settings say how the headset stands with each PC.
- It works only with a node of v0.2, and a node of v0.2 only with it.

What a test should look at is in [the test of v0.2.0](#the-test-of-v020).

**Version 0.1.8:**

- A frame around the screens of the PC that has the input. It is made of plain objects of the scene, the first in this app that are not panels.
- A monitor panel has the shape of its monitor, from the second build on.

**Version 0.1.7:**

- A row in the settings for how Android treats the restricted settings of the app. The headset refuses that question, so the row shows an error.

**Version 0.1.6:**

- A button of the settings that could not work is gone.

**Version 0.1.5:**

- The key service that keeps the Windows key from the headset.
- A key that can stand in for the Windows key.

**Versions 0.1.3 and 0.1.4:**

- The settings panel.
- A panel for every monitor that is switched on.

**Versions 0.1.0 to 0.1.2:**

- Two monitor panels that can be moved.
- Input from a mouse and a keyboard connected to the headset.
- The sound of the PC, from v0.1.2 on.

## What it does

The app is an immersive app with passthrough: the room stays visible, and panels stand in it.

- **A monitor panel for every monitor that is switched on**, of every joined PC. It is a video panel of Spatial SDK (`VideoSurfacePanelRegistration`), and the H.264 decoder of a `VideoLink` writes straight into its surface. Every monitor has an image connection of its own. Six such panels are made when the app starts and stay hidden until a monitor needs one, so six monitors can be on at a time. How many streams the headset decodes at once is not known.
- **A frame around every screen of the PC that has the input.** It is bright while the mouse and the keyboard go to that PC, and dim while that PC is chosen for the input but the input is off. The screens of the other PCs have none. A frame is four thin boxes around the panel that hang on it, so they move with it. They are objects of the scene and not panels: the headset draws at most 16 layers in a picture, every monitor panel is one of them, and a frame takes none. A screen of another PC gets an amber frame while [look and click](#look-and-click) would move the input there.
- **The control panel** shows the state of the connections, of the monitor panels and of the input as text, and has the button that opens and closes the settings.
- **The settings panel** is where everything is changed. It is described below.

A monitor panel is meant to take the proportions of its monitor. Up to the first build of v0.1.8 it did not, and every one of them was 16:9, as [the test of v0.1.8](#what-it-showed) found. The [second build](#the-second-build) reshapes the panel, and on the headset the screen of 1680×1050 then had its own shape. Every panel can be grabbed and moved with a controller or a hand, and the app keeps the place it was moved to.

On its very first start the app joins the PC named by `horizon-os.default.pc` in `remote/local.properties`, so that a test needs no typing. After that it remembers the joined PCs like Remote Android does.

### The settings panel

A column on the left chooses the page. The panel is worked with a controller or a pinch of the hand, so every control takes a plain click: switches, buttons, and numbers with a button on each side.

- **Connections** lists the joined PCs, each with the state of its connection, the round trip of the last ping and the version of its node. **Leave** ends the connections to that PC. Below are the field that joins a PC by its address, and the addresses joined before, each with **Join** and **Forget**.
- **A page for every joined PC**, named PC 1, PC 2 and so on:
  - **Pairing**: how the headset stands with the node of that PC, the field for the code that the node shows, with **Pair**, and **Unpair**, which makes the headset forget that node. The section [Pairing](#pairing) says more.
  - **Monitors**: a switch for each monitor the PC has. A monitor that is on gets a panel and a stream, and one that is off costs nothing. The first monitor of a newly joined PC is shown at once, and when the PC has listed its monitors, all of them are switched on. After that the choice is kept for that PC.
  - **Mouse and keyboard**: makes this PC the one that gets the input. One PC has it at a time, so switching it on for one switches it off for the other. With every switch off no PC gets the input.
  - **Sound of this PC**: plays its sound. One PC is heard at a time. With a node from before v0.1.2 the page says that the node sends no sound.
- **Layout**: the width of a monitor panel, from which an upright screen takes its height instead, the distance of the starting layout, whether the places of the panels are kept across starts, whether the room is shown, and **Reset layout**, which puts every panel back in front of the user. Below them, whether the screens of the PC with the input get a frame, and how wide the bars of every frame are: 3, 6 or 12 mm.
- **Input**: whether a left click turns input on, whether [look and click](#look-and-click) moves it, the pointer speed, whether the sound follows the input to another PC, whether the key service is on, with the buttons that open the settings of Android where it is turned on, a key that can stand in for the Windows key, and the two shortcuts.
- **Image**: the highest frame rate and bit rate asked of the PCs, and **Lower rate**, which asks for one picture per second from the monitors of a PC that does not have the input.
- **Battery**: the level of the battery of the headset and what it is doing, the power source, and the charge rate, which is the current into the battery as the mean of the last half minute. Below them the temperature and the voltage of the battery, its health and its charge cycles, the heat of the headset and whether its battery saver is on. A value the headset does not report says `not reported`. The temperature carries a word for where it stands on the scale that chargers of lithium-ion batteries are built to, the JEITA guideline: `normal` from 10 to 45 °C, `warm` from 45 °C, where such a battery is charged slower or not at all, `hot` from 60 °C, where it is not charged, and `cold` below 10 °C. Where the headset draws its own lines is not known. **Processor used by this app** is the share of one core that this app keeps busy, as the mean of the last half minute, so an app that fills two cores says 200%. **Where it goes** splits it by what the threads of the app do: the picture of each monitor, the sound, the input and the logs, the main thread, and any other thread under the name the system has for it. The headset does not tell an app how busy its processor is as a whole, and the pictures are decoded by the decoder of the headset, outside the app, so neither is in these numbers. **All apps** opens the page of Android's settings that says how much of the battery each app used, and **This app** the one about this app. Under **Save power**, **Performance asked of the headset** chooses between the high level, which Spatial SDK asks for by itself, and the low one. The row is marked `[experimental]`: what the low level saves and what it costs was not measured. Then the switches: whether the header shows the battery, the level from which it counts as low (off, 10% or 20%), whether losing charge while plugged in is a warning, and whether the readings go to the log.
- **About**: the versions, the PC that gets the logs, and how many log lines were lost.

The header of the panel shows the battery next to **Close**, as `84% · charging`. While the headset is plugged in and loses charge all the same, as with a hub that brings less than the headset uses, it is yellow. While the battery is low and nothing fills it, it is red and pulses. A warning is shown also when the switch for the header is off.

In the column, next to the name of a PC, `input` and `sound` say which PC has them, `not paired` marks a PC the headset is not paired with, and `pair again` one whose pairing ends within a day.

### Pairing

A node lets in only the devices that are paired with it. The headset is paired with every PC by itself, and a pairing lasts a week. How pairing works for the user is described for Remote Android in [its README](../android/README.md#pairing), and for the node in [its README](../../node/README.md#pairing). In the headset it is the same with these differences:

- The code is typed on the page of the PC in the settings, into the field under **Pairing**. The field is worked like the field for the address of a PC, with the keyboard of the headset. A keyboard connected to the headset does not reach the panels, so it cannot type the code yet.
- The control panel has a line `pairing:` for every PC. It says for how long the headset is paired, or why it is not, and in the last day of a pairing when it ends.
- The first pairing of a PC needs its screen, which the headset does not show before it is paired: at the PC itself, or for a cloud PC through its own client. To pair again before the week is over, the code can be read in the headset, on the screen of the PC that is still paired.
- While the headset is not paired with the PC that gets its logs, the logs wait in the headset and are sent after pairing.

### Input

The switch **Mouse and keyboard** chooses the PC. The input itself then starts with **a left click of the mouse**, which is not sent to the PC, and **Ctrl+Alt+F3** turns it off and on. **Ctrl+Alt+F1** moves the input to the next PC. Both shortcuts reach no PC. Without the keyboard or the settings, [look and click](#look-and-click) moves the input to any PC whose screen is shown.

The switch does not start the input by itself, and this follows from the tests. A mouse connected to the headset sends its events to the window of the activity, wherever the user looks, and never to a panel. That window is granted pointer capture only while it holds the focus, and a press on a panel, which is what works a switch, has just moved the focus to that panel. The click of the mouse brings the focus back.

When input comes on, the app asks for pointer capture through the window of the activity, and the headset grants it. Should it not, the app sends the movement, the buttons and the wheel as the mouse reports them without capture.

Input goes off by itself when the system takes the capture away, which a press on a panel with a controller or a hand does, and when the menu of the headset or its keyboard opens. A click of the mouse turns it on again.

The keys of a keyboard connected to the headset reach the window of the activity and go to the PC from there.

### Look and click

Turn your head to a screen of a PC that does not have the input. After 0.3 seconds the screen gets an amber frame, and then a **left click** or a **tap of Ctrl** moves the mouse and the keyboard to that PC. The way back is the same.

- **Looking alone moves nothing.** Without the click you can read another screen and go on typing on the PC that has the input.
- **The click reaches neither PC**, its press and its release alike. The Ctrl goes to the PC that is left, as any key does, and the new one gets none of it.
- **A tap of Ctrl** is either Ctrl key pressed alone for at most 0.3 seconds. With another key, a button or the wheel in between, as in Ctrl+C, it is none. Nor is Right Ctrl while it stands in for the Windows key.
- **While a button of the mouse is held there is no amber frame** and nothing moves, so a drag is safe.
- **While input is off**, the click starts it on the PC whose screen you look at, without the wait, and on the PC that had it last when you look at no screen. A tap of Ctrl does the same, but nothing when you look at no screen. Both need **A left click turns input on** in the settings.
- **The nearest panel counts.** The control panel and the settings hide a screen that is behind them. A PC whose input is not connected cannot be chosen.

The headset has no eye tracking, so what counts is the point straight ahead of the head and not of the eyes. Near an edge the look stays on the screen it was on until it has left that screen by 4 cm or is that far inside the next one.

The direction of the head is read about seven times per second, and only while a screen is shown whose PC could take the input over. A click and a tap of Ctrl read it once more. The switch **Look and click moves the input** on the page **Input** of the settings turns all of it off. The amber frame is shown also when the frames of the page **Layout** are off, because nothing else says that a click is not for the PC with the input.

### The Windows key

The Windows key is the one key the headset does not leave to an app. It reaches the app and the PC, but about a tenth of a second after it is let go the headset opens its own menu and takes the pointer capture away, which turns the input off. This was seen on every one of nine presses in the logs.

The way to keep the key from the headset is the one Remote Android uses for Android: an accessibility service, **Conflux key capture**, which gets key events before the system does. A key it takes never reaches the system. It asks for key events only, takes them only while input to a PC is on and this app is in front, and otherwise lets every key through, so the Windows key still opens the menu of the headset while no PC is being controlled.

Only the user can turn the service on, in the accessibility settings of Android. The headset has Android's settings app but does not show it in its menus, and it answers the usual request for these settings with its own settings instead: a first build that asked that way opened the settings of the headset. So the page **Input** of the settings names the pages of Android's settings app outright, with two buttons. **Accessibility** opens its accessibility page, and **App info** its page about this app, which is where a phone keeps "Allow restricted settings" for an app installed from an APK file. Every press logs which page was asked for and whether the system accepted it, and the first press also logs which such pages the settings app of the headset has.

This was tried on a Quest 3 on 2026-11-26. The usual request has two takers on the headset, `com.oculus.vrshell/.intents.AndroidIntentsRelayActivity`, which shows the settings of the headset, and the page of Android's settings app. Named outright, `com.android.settings/.Settings$AccessibilitySettingsActivity` and `com.android.settings/.applications.InstalledAppDetails` both opened, and the user turned the service on there. The first page of that app, `com.android.settings.Settings`, is closed to other apps on the headset, so v0.1.6 dropped the button that v0.1.5 had for it.

Installing an update switches the service off again, and Android blocks it anew, as it does for every app installed from a file. This was seen when v0.1.6 was installed over v0.1.5, and again with v0.1.7. Turning it back on takes three steps in this order, which worked all three times it was done, and in another order the second one offers nothing:

1. **Accessibility**, and a tap on Conflux key capture, which is greyed out. Android shows a dialog that says the setting is restricted.
2. **App info**. Only now does the page have a menu with three dots, and in it "Allow restricted settings".
3. **Accessibility** again, where the service can be switched on.

v0.1.7 was meant to make the row with **App info** say which of these steps is next, by asking Android how it treats the restricted settings of the app: blocked, blocked with the dialog shown, or allowed. On the Quest 3 the question is refused with a security error, so the row shows `unknown:SecurityException` and not the state. The code for it is still there. What does work is the note in the logs of whether Android has the service switched on. After that, ten presses of the Windows key came through the service and went to the PC, and the headset took nothing away: the capture stayed, the session stayed in focus, and the input stayed on. Before, every press had ended the capture within an eighth of a second.

In case it cannot be turned on, the same page can make another key stand in: Right Ctrl, Menu or Caps Lock then goes to the PC as its Windows key, alone for the Start menu and held down with other keys for shortcuts, and the Windows key itself is not sent, so that a press of it does not open the Start menu and the menu of the headset at once. This is off unless it is chosen. A key sent under another code carries `sent_as=125` in its `KEY` line.

The sound is played through the [audio protocol](../../docs/audio-protocol.md). Its volume is that of the headset.

## What is not there yet

- **The mouse and the keyboard for the panels of the app** while input is off. A mouse connected to the headset does not reach the panels at all, so the settings are worked with a controller or a pinch of the hand.
- **The sound of more than one PC at a time**, a volume of its own, and a codec for slow connections.
- **Changing the shortcuts.** The settings show them and cannot change them. Ctrl+Alt+F2, which swapped the two monitor panels up to v0.1.2, is still taken by the app and does nothing.
- **A warning about the battery outside the settings.** It is in the header of the settings panel and nowhere else.
- **The battery of the controllers.** Spatial SDK 0.15.0 has no call for it.
- A handle to move a panel, modelled on the interface of the headset.
- A panel that is resized by hand. One width applies to all monitor panels.

## Building

The app is the module `horizon-os` of the Gradle project in [remote](../README.md#building) and is built there with:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat :horizon-os:assembleDebug
```

The APK is created at `horizon-os\build\outputs\apk\debug\horizon-os-debug.apk`, about 63 MB, most of it the native library of the SDK. When `horizon-os.apk.copy.dir` is set in `local.properties`, every build copies it there under a name with the version, as `conflux-remote-horizon-os-v0.2.7.apk`. Without that line it goes to the folder of Remote Android, `apk.copy.dir`. The two apps have different application ids (`hypnagogia.conflux.quest` and `hypnagogia.conflux.mouseprobe`) and install side by side.

Tool versions: Meta Spatial SDK 0.15.0 (`meta-spatial-sdk`, `-toolkit` and `-vr` from Maven Central), `minSdk` and `targetSdk` 34 as in the samples of the SDK, and otherwise those of Remote Android: Android Gradle Plugin 9.5.2, Gradle 9.6.0, `compileSdk` 37.2.

The Gradle plugin of the SDK (`com.meta.spatial.plugin`) is not applied, and every sample of the SDK applies it, but the first test showed that the app starts and runs without it.

- It was tried: with `id("com.meta.spatial.plugin") version "0.15.0"` the build script of this module no longer compiles. Gradle reports an unresolved reference at the block `compileSdk { version = release(37) { ... } }`, which is the way Android Gradle Plugin 9 writes it. The plugin is made for Android Gradle Plugin 8.11.1, which the samples use together with Kotlin 2.1.0 and Gradle 9.4.1.
- What it holds, read from its jar: the export of scenes from Meta Spatial Editor, the compiling of custom shaders, the generation of code for custom components described in XML, hot reload over ADB, and usage telemetry. The app has no scene file, no shader and no component of its own, and its scene is built in code. Nothing in the jar adds anything to an app that has none of these.
- Should the plugin be needed later, for a scene from the editor or a shader, the way out is a Gradle project of its own for this module, in a sibling directory, with the tool versions of the samples. Remote Android keeps its versions. The module `shared` can be included in that project by its path.

The libraries themselves, built with the older tools, compile here without change.

The connections, the protocols, the list of PCs and the handling of keys come from the module [shared](../shared), which Remote Android uses as well.

## Logs

The headset is not connected by cable, so the logs sent to the node are the only view of a test. The app writes the lines of Remote Android, listed in [its README](../android/README.md#logs), and these of its own:

| Tag | Meaning |
|---|---|
| `SESSION` | Carries `client=quest` and the version of Spatial SDK, which tells its sessions from those of Remote Android |
| `QUEST` | A step of the start-up and of the panels, in order: `registerFeatures`, `onCreate before the SDK`, `onCreate after the SDK`, `asset loader set up`, `settings` with every stored value, `registerPanels`, `onSceneReady`, and `created hidden` for each monitor panel and for the settings panel. For a monitor panel, named `panel1` to `panel6`: `settings asked`, `surface received`, `opened` with the PC and the monitor, `picture` with the size the decoder reported and, as `coded=`, the size of what it writes to the surface, `reshaped` with the shape the panel had and the one it has now, `shape kept` when it had the right one, `not reshaped` with the reason, `stream asked again` when the frame rate or bit rate changed, `closed`. `pc=N lists` when a PC named its monitors. `setting` for every change made in the settings panel, `settings opened` and `closed`, `panel shown` with the place a panel stands at, `panel moved` with the new one, `layout reset`. `battery usage` and `app battery usage` for the two buttons of the page of the battery, each with the page of Android's settings that was started or refused. `performance level asked=` with the level and, as `taken=`, whether the headset took the request. For the frame of a monitor panel: `frames created hidden` with the numbers of its objects, `frame laid out` with the size of the panel and the width of the bars, `frame live`, `frame paused`, `frame target` or `frame off` with what it was before, and after each of the first three and after every move of the panel a line with `top_bar_from_middle_m` and `expected_m`, which agree while the bars follow the panel |
| `STATE` | Every five seconds: input, whether it is switched on for a PC and for which, capture, focus of the window and of the two panels, every monitor panel in use with its PC, its monitor, the state of its stream and its count of pictures, the state of the frame of each of them, as `look=` the panel the head points at with the fields of a `LOOK` line, also when that is a screen of the PC with the input, the sound, the counters of movement with and without capture, and how many keys arrived through the window and through a panel |
| `CAPTURE` | `input on` with the PC and what turned it on, `request` with the focus at that moment, `deferred` when the window has no focus yet, `state=on` or `state=off`, `not granted` when no answer came within a second, `input off` with the reason |
| `CAP`, `UNCAP`, `KEY` | As in Remote Android, with `route=` or `via=` saying whether the event came through the `window` of the activity or through the `control` or the `settings` panel. Of uncaptured movement every twentieth event is logged. `forwarded=true` on an `UNCAP` line marks an event that was sent to the PC without capture. `forwarded=false` marks the press or the release of a click that started the input or moved it, on both kinds of lines |
| `LOOK` | `target` when a screen got the amber frame, and `target gone` with how long it had it. `moved` when a click or a tap of Ctrl moved the input to the PC that was looked at, `started` when it turned input on there, and `kept on` when a screen of another PC was looked at but not for long enough or with a button held, so that the click went to the PC it always does. `by=` is `look-click` or `look-ctrl`, as in the `SWITCH` line that follows, and `tap_ms=` says for how long Ctrl was down. Each has the panel, the PC and the monitor, where on the panel the head pointed as `x=` and `y=`, from 0 at the left and the top to 1 at the right and the bottom, the size of the panel and its distance, `on_pc_ms=` and `on_panel_ms=` for how long that PC and that panel had been looked at, and the place of the head and its direction as `head=` and `along=` |
| `FOCUS` | Focus of the window of the activity (`window=`), of the control panel (`control=`) and of the settings panel (`settings=`) |
| `LIFECYCLE` | Activity state changes, and `session=` for the state of the VR session. `resume` also carries the state of the key service, as do the `QUEST` lines of the two buttons that open Android's settings: `keyservice=` for whether it runs, `listed=` for whether Android has it switched on, and `restricted_settings=`, which was meant to say `allowed`, `ignored` when the dialog was shown, or `errored` when the setting is blocked, and on the Quest 3 always says `unknown:SecurityException` |
| `AUDIO` | `started` with the sample rate and the size of the player's buffer, `ended` with the reason, `unsupported` for a node without sound. Every five seconds: the bit rate, `received_ms`, `dropped_ms` for sound thrown away because the player was full, `waiting_ms` for sound in the player, `starts` for how often sound began on an empty player, and `underruns` |
| `BATTERY` | Every value the headset gives about its battery, as it gave it, with `none` for one it does not give: the level, the status, the power source, the current now and as the headset's own mean, the voltage, the temperature, the health, the charge cycles, the charge and the energy the battery holds, the time until it is full, the thermal status and the battery saver. With them `temp=`, the word for where the temperature stands, `rate_ma`, the mean current of the last half minute, `losing` and `warning`. `reason=` says why the line was written: `start`, `minute`, `plugged_in` or `unplugged`. A line with `warning=` and `was=` when a warning begins or ends. `unreadable` once for a call that failed |
| `CPU` | Once a minute, with the same switch as the lines of the battery: `app_pct=`, the share of one core this app kept busy over `window_s=` seconds, `cores=`, and `parts=` with up to sixteen groups of its threads and the share of each. A thread that belongs to no group of the app stands there under the name the system has for it, with its numbers replaced by `#` |
| `ERROR` | A caught exception with the step it happened in |

An uncaught exception is written to a file on the headset and sent as `CRASH` lines on the next start, so after a crash the app has to be started once more. A crash inside the native library of the SDK leaves no such record; the last `QUEST` line then shows how far the start got.

As everywhere in the project, a key that types a character is logged without saying which one.

## The test of v0.2.10

It needs two PCs with a screen each in the headset, and input on.

1. **Does the amber frame come?** Turn your head to a screen of the other PC. Its frame should come after a moment, on that one screen, go when you look away, and be easy to tell from the blue and the grey one.
2. **Does a click move the input?** With the amber frame there, click the left button. The blue frame should move to the screens of that PC, and nothing should be clicked on either PC. Then go back the same way.
3. **Does a tap of Ctrl do the same?** Then press Ctrl+C while a screen has the amber frame: it should copy on the PC with the input and move nothing.
4. **Can you read another screen while you type**, without the input moving?
5. **Is a drag safe?** Hold the left button on a window, look at a screen of the other PC and let go there. There should be no amber frame while the button is down, and the input should stay.
6. **Does a click start the input where you look?** Turn input off with Ctrl+Alt+F3, look at a screen of the other PC and click. Then once more while you look at no screen: it should start on the PC that had it last. Then with a tap of Ctrl instead of the click.
7. **Is the direction of the head good enough?** Does the amber frame come where you look, or do you have to turn your head further than feels natural? Does it flicker between two screens that touch? Above all: does it come on the other PC while you work on this one? A click then moves the input although it was meant for this PC.
8. **Does the switch work?** With **Look and click moves the input** off on the page **Input**, no amber frame should come, and every click should go to the PC with the input.

After these steps, work as usual for a while. The `LOOK` lines hold every frame and every move, and the `STATE` lines every five seconds where the head points while you work, which shows how far that is from what the eyes look at.

### What it showed

Run on 2027-01-02 for twenty minutes of work with two nodes: a PC with two monitors and a phone, whose upright screen stands right next to one of them. The user likes it a lot. The log has no error.

- A click moved the input 32 times and started it 3 times, and a tap of Ctrl moved it twice, once each way, with the key down for 59 and 39 ms. Ctrl+Alt+F1 was not used once. The press and the release of these clicks were kept from both nodes.
- The direction of the head is good enough, also for the screen of the phone, which is 0.41 m wide. Of the readings taken every five seconds while input was on, nine in ten were on a screen of the PC with the input. On that screen the head points a little above the middle.
- The click came half a second after the amber frame, as the median, and 0.12 seconds after it at the soonest. One click came too soon, after 0.26 of the 0.3 seconds, and went to the PC with the input.
- That click was held for 3.8 seconds with the head turned to the other PC. No amber frame came and the input stayed.
- Sixteen amber frames were not followed by a click, fifteen of them on the phone, most for less than a second. Whether the user looked there on purpose is not known.
- A shortcut with Ctrl moved nothing. No amber frame was there at the time.
- Not tried: the switch in the settings, a shortcut with Ctrl while an amber frame is there, and starting the input with a tap of Ctrl.

## The test of v0.2.6

1. **Does Processor used by this app show a number**, and does it fall when a monitor is switched off?
2. **Which threads does Where it goes name?** The threads of the SDK are not known, so they stand there under the names the system has for them. The `CPU` line of the log has more of them than the page.
3. **Does the headset take the request for the low performance level?** The row says so, and the log has `performance level asked=SUSTAINED_LOW taken=`. If it does: is the picture still smooth, and do the share of the processor and the charge rate change?

### What it showed

Run on 2026-12-06 for four minutes, with one PC and two of its monitors. The log has no error.

- The headset lets the app read the times of its threads, and gives it six cores. The app kept 51 to 88% of one core busy, and 95% in its first five seconds, a quarter of that for the compiler of Android.
- Most of it is not the connections. The main thread took 24 to 41%, and the threads of the engine of Spatial SDK, named `HSR:Sync-#` and `HSR:Async-#`, 14 to 19% and 2 to 3%. A thread without a name, `unknown-thread`, took 4 to 5%.
- The picture of the monitor that ran at 46 pictures per second took 2 to 3%, and the one at 5 pictures per second less than 1%. The sound took 1 to 4%, the input and the logs 1 to 2%, and `MediaCodec_loop`, which serves the decoder, 2 to 3%.
- Reading these times costs about 1% of one core: the thread that does it, `processor-read`, stood at 1% in two of the four lines.
- The switch for the performance level was not touched.

## The test of v0.2.5

1. **Does All apps open the battery usage of Android?** The log has `battery usage: started` with the page that was asked for, or `refused` for each one tried. The first press of either button also lists the pages of Android's settings app that have to do with power and the battery.
2. **Does This app open the battery usage of this app?** If the headset has no such page, the page about this app opens in its place, which has the entry "App battery usage".
3. **Is the word next to the temperature the right one** for the number it stands next to?

### What it showed

Run on 2026-12-06. **All apps** opened the battery usage of Android at the first press, as `com.android.settings/.Settings$PowerUsageSummaryActivity`. The page named two apps, Meta Horizon Shell and Conflux Remote Horizon OS, and gave everything else less than 1%. **This app** was not pressed. The page it asks for is there on the headset, as `com.android.settings.fuelgauge.AdvancedPowerUsageDetailActivity`. The log has `temp=normal` at 42 and 43 °C.

## The test of v0.2.4

Nothing about the battery was run on a headset before this version. What the headset has to show:

1. **Which values does it report?** The line `BATTERY ... reason=start` has `none` for every value the headset does not give, and the page **Battery** says `not reported` for it.
2. **Does the current have the sign and the unit that Android defines?** `current_ua` should be positive while the battery charges and negative on battery, in microamperes. **Charge rate** and the warning about losing charge rest on that. Pulling the cable out and putting it back gives the lines `reason=unplugged` and `reason=plugged_in` to compare.
3. **Does the header warn?** Yellow while the headset is plugged in and loses charge. Red and pulsing needs a battery at 20% or below that nothing fills.
4. **Does the row of the battery saver follow the battery saver of the headset?**

### What it showed

Run on 2026-12-06 for half an hour, with the power source reported as `ac` for all but about four minutes of it. The log has no error and no call that failed.

- The headset reports every value the page shows except the time until the battery is full, which may come only while it charges. Its own mean of the current and the energy the battery holds are not reported either.
- The current has the sign and the unit that Android defines, as far as a battery that only lost charge can show. The charge the battery holds fell by 6663 µAh in 47 seconds, which is 512 mA, and `current_ua` said −543836 at their start.
- Pulling the cable out and putting it back gave `reason=unplugged` and `reason=plugged_in`.
- With the cable in, the status stayed `discharging` throughout, at a battery of 42 to 46 °C, and the headset never charged. For twenty minutes the charge the battery holds stood still, with a current between 0 and −45 mA. At other times it fell with the cable in: by about 0.5 A in the first three minutes, and by 0.3 to 0.65 A in the last eight. Over the 37 minutes of this run and of the test of v0.2.5 after it, the level went from 96 to 92%, a mean of 307 mA.
- The yellow warning stays on while the battery stands still. It is held until the mean current is zero or above, and the current of a battery at rest stays slightly below zero. The user chose to leave it so.
- Not seen: a battery that charges, the red and pulsing header, and the row of the battery saver with the battery saver on.

## The test of v0.2.0

What the headset has to show:

1. **Does the headset make its key?** After the start the control panel should say `pairing: not paired with this PC` for every PC. A line about a key that could not be made means that the key store of Android refused, and its text says how.
2. **Does TLS come up between the headset and the node?** If it does not, the line `input:` of the PC carries the error of the headset, and the window of the node shows under **Refused** what it made of the try. Both texts are worth writing down, because the logs of the headset do not reach the PC before it is paired.
3. **Does it pair?** With **Pair a device** pressed in the window of the node, type the code into the page of the PC and press **Pair**. The page should say `Last try: paired for 6 d 23 h`, the connections should come up within a second, and the window of the node should name the headset.
4. **What does the node say afterwards?** **Paired devices** in its window lists the headset with the version of the app and the key exchange it got. The log has the lines `PAIR key ready`, `PAIR tried ... result=Paired` and `PAIR standing ... paired=true kx=...`, sent once the headset is paired.
5. **Is working as quick as before?** The round trip of the input, the pictures per second, and the time a monitor takes to appear after it is switched on in the settings, which is when a new connection is opened.

Installing this version switches the key service off, as every update does, and the three steps that turn it on are needed again.

## The test of v0.1.8

What is known from the library of the SDK, read before this was written: it has boxes with a colour of their own that are not panels, an object can hang on another, and a monitor panel is drawn as a layer of the compositor. What only the headset can show:

1. **Is there a frame at all?** With input on, every screen of the PC that has it should stand in a thin blue frame, and the screens of another PC in none. The logs say `frame live` for those panels either way, so this one is for the eyes.
2. **Does it sit right?** Four bars that touch the edges of the screen and meet at the corners, with no gap and nothing over the picture. A monitor of other proportions, such as 1680×1050, shows whether the frame takes the shape of its panel.
3. **Does it follow?** Grab a framed screen with a hand and move it. The frame should stay on it while it moves. After the move the log has `top_bar_from_middle_m` next to `expected_m`.
4. **Does it change?** Ctrl+Alt+F3 turns input off, and the frame should turn grey. A click turns it blue again. Ctrl+Alt+F1 should move it to the screens of the other PC.
5. **Does it flicker or get in the way** of the picture or of grabbing the panel?

Should the frame be wrong in a way that disturbs, the page **Layout** of the settings switches it off.

### What it showed

Run on 2026-12-05 with two PCs, one of them with monitors of 1920×1080 and 1680×1050. The user: the frame works and is fine, except that on 1680×1050 it has a gap at the top and at the bottom. The logs show the frame grey before the first click, blue after it, moved to the screen of the other PC and back, and no error. No panel was moved in that run, so step 3 is still open.

The gap is the panel's, not the frame's. The frame was laid out for a panel of 1.6 × 1.0 m, which is the shape of that monitor, and the panel is 1.6 × 0.9 m, the shape every panel is made with. The app asks for the other shape by setting `PanelDimensions`, and in SDK 0.15.0 that component is read only when the panel is made: `PanelDimensionsSystem` stores the size, and nothing but the constructor of `PanelSceneObject` looks it up. Since v0.1.4, which makes every panel at the start, a monitor that is not 16:9 has therefore been shown in a 16:9 panel, its picture stretched sideways by about a ninth. The frame only made that visible.

The SDK has a call for an existing panel, `PanelSceneObject.reshape`, which builds the shape anew and keeps the surface.

### The second build

A second build of v0.1.8, of 2026-12-05 23:38, uses that call. A panel is reshaped when its monitor is switched on, when the decoder reports other proportions, and when the width of the panels is changed in the settings.

What it showed:

- The user: the screen of 1680×1050 now fills the gaps, and the frame touches it.
- The log has `reshaped from_m=1.6x0.90000004 to_m=1.6x1.0` for that panel and `shape kept` for the two of 1920×1080. No panel got a new surface, and the stream of the reshaped one went on.
- The decoder writes more than the picture: `coded=1920x1088` for 1920×1080, and `coded=1680x1056` for 1680×1050. That is eight and six rows of padding, which fits the small black bar under every screen.
- No panel was moved in this run either, so point 3 is still open.

What there was to look at:

1. **Does the screen of 1680×1050 have its shape?** It should be taller than before, 1.0 m at a width of 1.6 m, its picture no longer stretched, and the frame should touch it all round. The log has `reshaped from_m=1.6x0.9… to_m=1.6x1.0` for that panel, read back from the panel after the call, and `shape kept` for a panel that had the right shape already.
2. **Does the picture go on?** The reshape is meant to keep the surface. A new one would show as a second `surface received` for that panel, followed by a stream that starts again.
3. **Is the panel still grabbed and moved as before**, and does the frame follow it? This is step 3 of the first run, which is still open.
4. **The small black bar under every screen.** The `picture size` line now also carries `coded=`, the size of what the decoder writes to the surface. If that is 1920×1088 for a picture of 1920×1080, the bar is the padding of the codec, eight rows the panel shows because nothing crops them. This build only reports it. The SDK has `PanelSceneObject.setCrop` for a panel, which is not used.

## The next test

The steps of the test of v0.1.4, and what each of them answers in the logs, are in [docs/spatial-client-brief.md](../../docs/spatial-client-brief.md#the-test-of-v014). What was open before it is listed [above them](../../docs/spatial-client-brief.md#what-is-still-open-after-these-tests).
