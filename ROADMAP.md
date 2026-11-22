# Conflux roadmap

The goal of the project is described in [README.md](README.md).

The work reaches the headset by way of an Android phone. Stages 1 to 4 build input and image between a phone and one PC, where each step is quick to try. Stage 5 brings them to the Quest 3, and stages 6 and 7 turn that into the work environment.

In stage 1 the PC only receives logs. Controlling the Windows desktop starts in stage 2.

## 1. Mouse capture on Android

**Goal:** confirm that an app on a smartphone receives the physical mouse events needed to control a PC.

- [x] Run a minimal app that shows the mouse events it receives.
- [x] Check relative movement after capturing the pointer, including a long movement in one direction.
- [x] Check the left and right buttons, holding them and releasing them.
- [x] Check scrolling.
- [x] Allow capture to be turned on and off without a physical keyboard, for example by touch.
- [x] Check loss of focus and identify the events intercepted by the system.
- [ ] Check disconnecting the mouse while it is captured.
- [x] Send logs from the phone over the network to a simple receiver on the PC that shows them in a window and writes them to a file.
- [x] Timestamp events on the phone, so that the intervals between them can be read from the logs.
- [x] Buffer logs in a file on the phone and send them after reconnecting.
- [ ] Check that the record of an uncaught exception reaches the PC.
- [x] Write down the results, the limitations and the set of devices used.

**Done when:** the app receives relative movement that is not limited by the screen edges, as well as buttons and scrolling, the user can return to operating the phone, and the logs from test runs end up in a file on the PC.

The results are in [docs/stage-1-results.md](docs/stage-1-results.md). They cover what the app receives on the phone, not sending it to the PC. The completion criterion is met, and the two open items are edge cases left for later.

We install the app from an APK file transferred through Google Drive, without an ADB connection. Logcat and the debugger are not available that way, which is why logs go to the PC over the network. The event view on the phone screen also works without a connection to the PC.

To begin with, logs are lines of text sent over TCP, and the PC address is typed into the app by hand. The log receiver is the starting point for the event receiver in stage 2.

## 2. MVP: Android → Windows mouse

**Goal:** a physical mouse connected to the smartphone controls the desktop of one Windows computer.

- [x] Choose the transport and a minimal event format based on the experiment. They are described in [docs/input-protocol.md](docs/input-protocol.md).
- [x] Build the sender on Android and the receiver on Windows.
- [x] Send input events over a separate connection from the logs, so that logging does not delay cursor movement.
- [x] Reproduce relative movement, the left and right buttons and scrolling.
- [x] Preserve the order of button presses and releases, so that holding and dragging work.
- [ ] Release buttons on the PC when the connection drops or capture ends, including when the app loses focus or the mouse is disconnected.
- [x] Show the connection state.
- [ ] Allow reconnecting without leaving buttons pressed.
- [ ] Describe how to run it and the limitations observed in tests on Windows 11.
- [ ] Let input from the phone work with the On-Screen Keyboard and Task Manager, which block it today.

**Done when:** the PC monitor shows that the mouse connected to the phone can point, click, drag and scroll. If the connection drops during a drag, the button is released. After capture is turned off, the mouse operates the phone again.

Observed on Windows 11: the On-Screen Keyboard and Task Manager block the input sent from the phone, the mouse as well as the keyboard. Both run with higher privileges than the receiver, and Windows does not let a program inject input into the windows of a more privileged one. Starting the receiver as administrator is the first thing to try. It has not been tried yet.

This stage does not cover image streaming, a physical keyboard, the Quest or ALVR integration.

## 3. Android → Windows physical keyboard

**Goal:** extend the working input path with a keyboard.

- [x] Send key presses and releases and the state of the modifiers.
- [x] Check typing, key combinations and key repeat while a key is held.
- [x] Define the behaviour for keyboard layouts and national characters.
- [x] Check the shortcuts intercepted by Android and describe the limitations.
- [ ] Check the shortcuts intercepted by Windows, such as Ctrl+Alt+Del and Windows+L, and describe the limitations.
- [ ] Release keys and modifiers when capture ends or the connection is lost.

**Done when:** it is possible to type and use an agreed set of shortcuts on the PC, and an interrupted session does not leave keys pressed.

Keys travel over the input connection of stage 2 as physical keys, as described in [docs/input-protocol.md](docs/input-protocol.md).

In the first test, on a Xiaomi phone with Android 15, every key of the keyboard reached the app except the Windows key, and Android handled Windows+Tab and Alt+Tab itself. An activity cannot get these, but an accessibility service receives key events before the system does. The app therefore contains one, which the user has to turn on in the accessibility settings. With it on, the Windows key, Windows+Tab and Alt+Tab reached the PC and worked there.

## 4. PC screen on Android

**Goal:** show the screen of the PC in the Android app. The app then works as a remote desktop, and the image path is proven on the phone before it moves to the Quest.

The image and the input are independent of each other. The app can send input only, show the image only, or do both.

- [x] Capture one monitor on Windows together with the mouse cursor.
- [x] Encode it with a hardware encoder and send it over its own connection.
- [x] Decode it in the app and display it fitted to the screen of the phone.
- [x] Let the image and the input be turned on and off independently.
- [x] Capture and encode nothing on the PC while no image is requested, so that using the app for input alone costs nothing.
- [ ] Choose the monitor when the PC has more than one.
- [ ] Recover from a lost connection and from a change of the monitor's resolution.
- [x] Check the legibility of text and measure the bandwidth used.
- [ ] Measure the delay from a mouse movement to its appearance on the phone.

**Done when:** the PC can be operated from the phone alone with its mouse and keyboard, text in the image is legible enough to work with, and each of the three modes works: input only, image only, and both.

The capture method, the encoder, the codec and the transport are chosen from measurements. They depend on the graphics card of the PC. The first choices and the numbers behind them are in [docs/image-protocol.md](docs/image-protocol.md): ffmpeg captures with Windows Graphics Capture and encodes H.264 on the graphics card, and the pictures travel over TCP.

From this stage on the receiver also sends, and the app is more than a probe. Their names are to be reviewed here.

## 5. Quest 3: image and input in the headset

**Goal:** bring what works on the phone to the Quest 3, with the PC screen as a flat screen in VR.

- [ ] Display the stream of stage 4 as a flat screen in VR and compare its legibility and delay with Virtual Desktop.
- [ ] Decide the role of ALVR: the base of the Quest client, or a source of parts for a client of our own.
- [ ] Check that input sent through the phone works alongside the VR session.
- [ ] Verify capturing a physical USB mouse and keyboard on the Quest 3 while the VR client is running, including system shortcuts.
- [ ] Ensure capture, input release and connection recovery in a VR session.
- [ ] Check operation without VR controllers when the PC is in another room.

**Done when:** the Windows desktop can be seen and operated in the headset with a mouse and keyboard, without reaching for the computer and without Virtual Desktop.

The input can come from a mouse and keyboard connected to the Quest, or stay with the phone as a bridge. Which it is depends on what the Quest allows an app to capture.

The existing ALVR + SteamVR + Desktop+ setup is the reference point for tests. ALVR streams frames rendered for VR, in which a desktop is sampled twice and text loses sharpness, so a stream of the monitor itself may suit desktops better. The comparison in this stage decides.

## 6. Comfortable work with one PC in VR

**Goal:** get a stable environment for daily work before adding more computers.

- [ ] Display one and two PC monitors in the VR space.
- [ ] Keep the monitors in place regardless of head movement.
- [ ] Allow screens to be moved by a handle below the window, modelling the interaction on the Quest interface.
- [ ] Give access to the work screens without having to keep restoring an interface that disappears.
- [ ] Check stability and comfort during longer work.

**Done when:** it is possible to work comfortably on the monitors of one PC, operate them with the mouse and keyboard and change their position.

## 7. Multiple PCs and quick switching

**Goal:** combine several computers into one work environment.

- [ ] Maintain connections with several computers at the same time.
- [ ] Display the monitors of the active PC in the main work area.
- [ ] Display passive PCs as previews in chosen places in the space.
- [ ] Separate monitoring whether computers are available from how often their image is updated.
- [ ] Route input only to the active PC.
- [ ] On a quick role swap, show the monitors of the new active PC in the same work area. Move the previously active PC to a preview.
- [ ] Release buttons and keys on the previous PC when the active computer changes.
- [ ] Handle the disconnection of an active or passive PC.
- [ ] Measure the cost of multiple streams and choose the quality parameters.

**Done when:** the user sees the screens of at least two computers, can swap their roles without setting the session up again by hand, and input reaches the right PC.

For measurements we assume about 30–60 FPS for the desktop stream of the active computer and about 1 FPS for preview streams. For previews we will also test a lower resolution.

## Open decisions

- The capture method, encoder, codec and transport of the image. Stage 4 decides.
- The role of ALVR in the Quest client. Stage 5 decides.
- Whether input in the headset comes from devices connected to the Quest or stays with the phone as a bridge. Stage 5 decides.
- How a connection to the chosen PC is set up, beyond typing its address by hand.
- The gesture or action that switches the active PC and how the layout of its monitors behaves.
- The target quality parameters, the number of simultaneous computers and how screens are anchored.

We make each decision in the stage that provides the data needed to assess it. Settled so far: Kotlin for the Android app, Rust with egui for the Windows side, and TCP for input, whose round trip measured 4 to 7 ms while the mouse was moving.

The next task is the PC screen on Android. Stages 2 and 3 work and each has a few open edge cases, listed above.
