# Conflux roadmap

The goal of the project is described in [README.md](README.md).

The work reaches the headset by way of an Android phone. Stages 1 to 4 build input and image between a phone and one PC, where each step is quick to try. Stage 5 adds more PCs and switching between them, still on the phone. Stage 6 brings all of that to the Quest 3, and stages 7 and 8 turn it into the work environment.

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
- [x] Let input from the phone work with the On-Screen Keyboard and Task Manager, which blocked it.
- [ ] Show the UAC prompt in the image and let it be answered from the phone or the headset. Today it is not in the image and takes no input, so a question for administrator rights stops the work until it is answered at the PC.

**Done when:** the PC monitor shows that the mouse connected to the phone can point, click, drag and scroll. If the connection drops during a drag, the button is released. After capture is turned off, the mouse operates the phone again.

Observed on Windows 11: the On-Screen Keyboard and Task Manager block the input sent from the phone, the mouse as well as the keyboard. Both run with higher privileges than the receiver, and Windows does not let a program inject input into the windows of a more privileged one. Starting the receiver as administrator removes the block: with it the input reached both, tried from the Quest 3 with receiver v0.1.2. The price is described in the [README of the receiver](receiver/README.md#mouse-and-keyboard-input).

That is half of what the block was. The other half is the UAC prompt itself. Windows shows it on a desktop of its own, the secure desktop, which a program of the user does not see and cannot send input to, whatever its rights. A receiver started as administrator changes nothing there. The aim is to show the prompt and to answer it with the input of the headset, as Virtual Desktop and TeamViewer do. Moving the prompt off the secure desktop in the settings of Windows would lower the protection it gives and is not the way.

What is known about the way, from documentation and from how other programs do it, with nothing tried here:

- Only the system account reaches the secure desktop. A service that runs as the system starts a process in the session of the user, and a thread of that process attaches itself to whichever desktop takes the input at the moment.
- Windows Graphics Capture, which the receiver uses, does not capture the secure desktop. Desktop Duplication does, from such a process.
- Input is sent from a thread attached to the secure desktop.
- A receiver that can answer the prompt lets whoever reaches its port take over the PC. The connections have no authentication today, so that has to come first, before such a receiver listens on a network.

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
- [x] Choose the monitor when the PC has more than one.
- [ ] Recover from a lost connection and from a change of the monitor's resolution.
- [x] Check the legibility of text and measure the bandwidth used.
- [ ] Measure the delay from a mouse movement to its appearance on the phone.

**Done when:** the PC can be operated from the phone alone with its mouse and keyboard, text in the image is legible enough to work with, and each of the three modes works: input only, image only, and both.

The capture method, the encoder, the codec and the transport are chosen from measurements. They depend on the graphics card of the PC. The first choices and the numbers behind them are in [docs/image-protocol.md](docs/image-protocol.md): ffmpeg captures with Windows Graphics Capture and encodes H.264 on the graphics card, and the pictures travel over TCP.

From this stage on the receiver also sends, and the app is more than a probe. Their names are to be reviewed here.

## 5. Several PCs on Android

**Goal:** connect the phone to several PCs at the same time and switch the whole computer, its image and its input together. Switching is proven on the phone before it moves to the Quest.

A switch closes and opens no connection. The connections to every PC stay open, and the switch only changes which PC is shown and which one receives the input.

- [x] Keep the addresses of several PCs in the app and show the connection state of each.
- [x] Keep the connections to all of them open at the same time.
- [ ] Send input only to the active PC.
- [x] Switch the active PC by touch.
- [ ] Switch the active PC with a key combination that works while input is captured. The combination stays on the phone and reaches no PC.
- [ ] On a switch, show the image of the new active PC and send the input to it, without closing or opening a connection.
- [ ] Release buttons and keys on the previous PC at the switch, and do not carry a key held during the switch over to the new one.
- [ ] Measure the time from the switch to the first picture of the new PC, and choose from it how a passive PC is kept ready: with its image paused, at a preview rate, or at the full rate.
- [ ] Notice that a passive PC became unavailable, independently of how often its image is sent.
- [ ] Carry on with the other PCs when the active or a passive PC disconnects, and connect to it again when it returns.
- [x] Connect to a PC outside the local network through a private network, Tailscale to begin with.
- [x] Measure the round trip of input and the bit rate of the image over that connection, and compare them with the local network.
- [ ] Measure the delay of the image over that connection.
- [ ] Show in the receiver the address the phone can reach when the PC has more than one network, instead of only the address of the default route.
- [ ] Remember the monitor chosen for each PC.
- [ ] Show a passive PC as a small preview at about one picture per second, and try a lower resolution for it.
- [ ] Measure what several streams cost the phone, the PCs and the network.
- [ ] Decide which PC gets the logs of the app when several are connected.

**Done when:** the phone is connected to two PCs at the same time, one action swaps which of them is shown and controlled, the swap closes no connection, and no button or key stays pressed on the PC that was left.

Every PC runs its own receiver, and the receivers do not know about each other. The phone holds all the connections and decides which PC is active.

The PCs do not have to be in the same network as the phone. The first test uses one PC in the local network and one in the cloud, a Shadow PC. The connections have no authentication and no encryption, so a PC outside the local network is reached through a private network that provides both, and the port of the receiver is never opened to the internet.

In the first test the phone was connected to a PC in the local network and to a Shadow PC through Tailscale, both with input and image, and switched between them by touch three times. No connection was opened or closed around a switch, and the new active PC already had its input connected and its image streaming. Over about a minute the numbers were:

| | PC in the local network | Shadow PC through Tailscale |
|---|---|---|
| Round trip of input, median | 4.7 ms | 35 ms |
| Image, pictures per second, median | 10 | 30 |
| Image, bit rate, median | 0.5 Mbit/s | 2.8 Mbit/s |

The image of each PC depends on what its screen shows, so the two columns compare the connections only for the round trip. The keyboard, the switch by key and a lost connection were not part of this test.

This stage does not cover the layout of screens in space, which is stage 8.

## 6. Quest 3: image and input in the headset

**Goal:** bring what works on the phone to the Quest 3, with the PC screen as a flat screen in VR.

- [x] Run the app of stage 5 on the Quest 3 as a flat panel and check what it gets there: the image, relative mouse movement, buttons, the wheel and keys.
- [x] Display the stream of stage 4 as a flat screen in the headset and compare its legibility with Virtual Desktop.
- [ ] Compare the delay of the image with Virtual Desktop.
- [ ] Decide the role of ALVR: the base of the Quest client, or a source of parts for a client of our own.
- [ ] Check that input sent through the phone works alongside the VR session.
- [ ] Verify capturing a physical USB mouse and keyboard on the Quest 3 while the VR client is running, including system shortcuts.
- [ ] Ensure capture, input release and connection recovery in a VR session.
- [ ] Check operation without VR controllers when the PC is in another room.

**Done when:** the Windows desktop can be seen and operated in the headset with a mouse and keyboard, without reaching for the computer and without Virtual Desktop.

The input can come from a mouse and keyboard connected to the Quest, or stay with the phone as a bridge. Which it is depends on what the Quest allows an app to capture.

The first test, described in [docs/quest-first-test.md](docs/quest-first-test.md), ran the unchanged app as a flat panel. The Quest lets it capture the mouse and the keyboard: relative movement, buttons, the wheel and keys reached the PC, Alt+Tab included. The Windows key reaches the PC too, but the headset also opens its own menu on it and ends the capture. The panel could be enlarged to 2000×1200 pixels, more than a monitor of 1920×1080, and the user found the text as legible as in Virtual Desktop. What a panel cannot do is show several screens placed freely in space.

The client that does is to be built with Meta Spatial SDK. What is known for it, what is not, and a way to start are in [docs/spatial-client-brief.md](docs/spatial-client-brief.md).

The existing ALVR + SteamVR + Desktop+ setup is the reference point for tests. ALVR streams frames rendered for VR, in which a desktop is sampled twice and text loses sharpness, so a stream of the monitor itself may suit desktops better. The comparison in this stage decides.

## 7. Comfortable work with one PC in VR

**Goal:** get a stable environment for daily work before adding more computers.

- [x] Display one and two PC monitors in the VR space.
- [x] Play the sound of the PC in the headset.
- [ ] Keep the monitors in place regardless of head movement.
- [ ] Allow screens to be moved by a handle below the window, modelling the interaction on the Quest interface.
- [ ] Give access to the work screens without having to keep restoring an interface that disappears.
- [ ] Check stability and comfort during longer work.

**Done when:** it is possible to work comfortably on the monitors of one PC, operate them with the mouse and keyboard and change their position.

The two ticked items were confirmed on a Quest 3 on 2026-11-25, with the [Quest client](android/quest/README.md) v0.1.2 and receiver v0.1.2. Two monitors of one PC stood in space as two panels, each fed by a decoder of its own, and the sound of the PC played next to them. A mouse and a keyboard connected to the headset operated the PC, and the user could grab the panels and move them. The details are in [docs/spatial-client-brief.md](docs/spatial-client-brief.md#what-the-tests-of-the-client-showed), and the sound is described in [docs/audio-protocol.md](docs/audio-protocol.md).

## 8. Multiple PCs and quick switching in VR

**Goal:** combine several computers into one work environment in the headset.

The connections, the routing of input and the switch itself come from stage 5. This stage adds what needs the space of VR.

- [ ] Bring the connections and the switching of stage 5 to the headset.
- [ ] Display the monitors of the active PC in the main work area.
- [ ] Display passive PCs as previews in chosen places in the space.
- [ ] On a quick role swap, show the monitors of the new active PC in the same work area. Move the previously active PC to a preview.
- [ ] Check in the headset that input reaches only the active PC, that buttons and keys are released on the previous one, and that a disconnected PC is handled.
- [ ] Measure the cost of multiple streams in the headset and choose the quality parameters.

**Done when:** the user sees the screens of at least two computers, can swap their roles without setting the session up again by hand, and input reaches the right PC.

For measurements, here and in stage 5, we assume about 30–60 FPS for the desktop stream of the active computer and about 1 FPS for preview streams. For previews we will also test a lower resolution.

## Open decisions

- The capture method, encoder, codec and transport of the image. Stage 4 decides.
- The role of ALVR in the Quest client. Stage 6 decides.
- Whether input in the headset comes from devices connected to the Quest or stays with the phone as a bridge. Stage 6 decides.
- How a connection to the chosen PC is set up, beyond typing its address by hand.
- How the connections are protected. Today nothing is encrypted and the receiver does not ask who connects, while the keys sent can spell a password and the image can show one. Both are needed: only devices the user paired may connect, and input, image, sound and logs travel encrypted. This has to be in place before the receiver can answer the UAC prompt.
- The action that switches the active PC. Stage 5 decides it for the phone.
- How the layout of the monitors behaves when the active PC changes in VR.
- How a passive PC is kept ready for a switch. Stage 5 decides.
- The target quality parameters, the number of simultaneous computers and how screens are anchored.

We make each decision in the stage that provides the data needed to assess it. Settled so far: Kotlin for the Android app, Rust with egui for the Windows side, and TCP for input, whose round trip measured 4 to 7 ms while the mouse was moving.

Stages 2 to 4 work and each has a few open items, listed above. Stage 5, several PCs on Android, is under way: two PCs are connected at once and switched by touch, and the rest of its list is open.
