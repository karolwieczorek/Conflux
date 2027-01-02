# Conflux roadmap

The goal of the project is described in [README.md](README.md).

The work reaches the headset by way of an Android phone. Stages 1 to 4 build input and image between a phone and one PC, where each step is quick to try. Stage 5 adds more PCs and switching between them, still on the phone. Stage 6 brings all of that to the Quest 3, and stages 7 and 8 turn it into the work environment. Stage 9 protects the connections and stands apart from that order. So does stage 10, which makes an Android phone one more node.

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
- [x] Build the sender on Android and the node on Windows.
- [x] Send input events over a separate connection from the logs, so that logging does not delay cursor movement.
- [x] Reproduce relative movement, the left and right buttons and scrolling.
- [x] Preserve the order of button presses and releases, so that holding and dragging work.
- [ ] Release buttons on the PC when the connection drops or capture ends, including when the app loses focus or the mouse is disconnected.
- [x] Show the connection state.
- [ ] Allow reconnecting without leaving buttons pressed.
- [ ] Describe how to run it and the limitations observed in tests on Windows 11.
- [x] Let input from the phone work with the On-Screen Keyboard and Task Manager, which blocked it.
- [x] Show the UAC prompt in the image and let it be answered from the headset.
- [ ] Try the UAC prompt and the lock screen from the phone, and on a second PC.

**Done when:** the PC monitor shows that the mouse connected to the phone can point, click, drag and scroll. If the connection drops during a drag, the button is released. After capture is turned off, the mouse operates the phone again.

Observed on Windows 11: the On-Screen Keyboard and Task Manager block the input sent from the phone, the mouse as well as the keyboard. Both run with higher privileges than the node, and Windows does not let a program inject input into the windows of a more privileged one. Starting the node as administrator removes the block: with it the input reached both, tried from the Quest 3 with node v0.1.2. The price is described in the [README of the node](node/README.md#mouse-and-keyboard-input).

That is half of what the block was. The other half is the UAC prompt itself. Windows shows it on a desktop of its own, the secure desktop, which a program of the user does not see and cannot send input to, whatever its rights. A node started as administrator changes nothing there. The aim was to show the prompt and to answer it with the input of the headset, as Virtual Desktop and TeamViewer do. Moving the prompt off the secure desktop in the settings of Windows would lower the protection it gives and is not the way.

What is known about the way, from documentation and from how other programs do it:

- Only the system account reaches the secure desktop. A service that runs as the system starts a process in the session of the user, and a thread of that process attaches itself to whichever desktop takes the input at the moment.
- Windows Graphics Capture, which the node uses, does not capture the secure desktop. Desktop Duplication does, from such a process.
- Input is sent from a thread attached to the secure desktop.
- A node that can answer the prompt lets whoever reaches its port take over the PC. Before v0.2.0 the connections had no authentication, so that has to come first and be confirmed on the devices, before such a node listens on a network. It is planned as stage 9.

A probe tried the first three points on 2026-12-06, on Windows 11, and they hold. It is in [probes/secure-desktop](probes/secure-desktop/README.md) and is not part of the node. Started by a scheduled task of the system account, it put a process into the session of the user. When a UAC prompt came up, that process saw the input go to the secure desktop, attached a thread to it, moved the pointer there, and ffmpeg captured 30 pictures of it with Desktop Duplication in 1.4 seconds, as fast as on the ordinary desktop. Windows Graphics Capture failed there at once, with the error that a service does not exist. A second run the same day showed that it fails for the system account on the ordinary desktop too, so it is the account. That run also encoded what Desktop Duplication captured with NVENC, as the node does, reached the second monitor, and did all of it on the lock screen as well.

It was built into the node the same day, as v0.2.2, and is described in the [README of the node](node/README.md#the-uac-prompt-and-the-lock-screen). The node stays the program of the user that it was. Beside it runs a helper, the same program as the system account, with no window and no network, which a scheduled task without a trigger starts when the node asks for it. While the input is on the secure desktop, the helper captures that desktop and injects the input there, and an image connection changes its source in the middle of the stream. The image protocol did not change: the apps had always answered new parameter sets with a new decoder.

Settled on 2026-12-06:

- Only a node that runs as administrator reaches the helper. A node that any program of the user could pose as must not reach something that answers a UAC prompt.
- The file of the helper lies where only an administrator can write.
- Nothing starts with Windows or at logon. The login screen after a restart of the PC is out of this, and stays with whatever showed it before.
- Two gaps stay open and are described in the README of the node: ffmpeg in a directory the user can write to, and the list of paired devices there.
- The capture of the secure desktop keeps sending pictures only on change, although a character typed into the password field then shows only with the next change. A constant 60 pictures per second would end that and was not wanted for something that is on screen so seldom.

Tried on a Quest 3 on 2026-12-06, with Remote Horizon OS v0.2.6 and node v0.2.2. A UAC prompt and the password screen of the locked PC showed in the headset 0.5 to 0.8 seconds after they came up, on both monitors, and the pointer was in the picture. Two prompts were answered with the mouse and the keyboard of the headset, and the PC was locked and unlocked from it. The phone and a second PC were not part of that test.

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

**Goal:** show the screen of the PC in Remote Android. The app then works as a remote desktop, and the image path is proven on the phone before it moves to the Quest.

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

From this stage on the receiver, as it was called, also sent, and Conflux Mouse Probe was more than a probe. The names were changed on 2026-12-29: every program is named after what it does, Node or Remote, and then after its platform. The rule and the former names are in [docs/versioning.md](docs/versioning.md#names).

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
- [ ] Show in the node the address the phone can reach when the PC has more than one network, instead of only the address of the default route.
- [ ] Remember the monitor chosen for each PC.
- [ ] Show a passive PC as a small preview at about one picture per second, and try a lower resolution for it.
- [ ] Measure what several streams cost the phone, the PCs and the network.
- [ ] Decide which PC gets the logs of the app when several are connected.

**Done when:** the phone is connected to two PCs at the same time, one action swaps which of them is shown and controlled, the swap closes no connection, and no button or key stays pressed on the PC that was left.

Every PC runs its own node, and the nodes do not know about each other. The phone holds all the connections and decides which PC is active.

The PCs do not have to be in the same network as the phone. The first test uses one PC in the local network and one in the cloud, a Shadow PC. At the time of this stage the connections had no authentication and no encryption, so a PC outside the local network is reached through a private network that provides both, and the port of the node is never opened to the internet.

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
- [x] Decide the role of ALVR. It has none: Remote Horizon OS is one of our own and takes no part from ALVR.
- [x] Verify capturing a physical USB mouse and keyboard on the Quest 3 while Remote Horizon OS is running, the Windows key included.
- [x] Check shortcuts with the Windows key, such as Windows+E, in Remote Horizon OS.
- [x] Ensure capture in a VR session: a click of the mouse gets it, and gets it back after the headset took it away.
- [ ] Ensure input release and connection recovery in a VR session.
- [x] Check operation without VR controllers when the PC is in another room. The hands do what a controller does, and a controller is hardly ever needed.

**Done when:** the Windows desktop can be seen and operated in the headset with a mouse and keyboard, without reaching for the computer and without Virtual Desktop.

The input comes from a mouse and a keyboard connected to the Quest. The phone as a bridge for it was the other way. It was not needed and was not tried.

The first test, described in [docs/quest-first-test.md](docs/quest-first-test.md), ran the unchanged app as a flat panel. The Quest lets it capture the mouse and the keyboard: relative movement, buttons, the wheel and keys reached the PC, Alt+Tab included. The Windows key reaches the PC too, but the headset also opens its own menu on it and ends the capture. The panel could be enlarged to 2000×1200 pixels, more than a monitor of 1920×1080, and the user found the text as legible as in Virtual Desktop. What a panel cannot do is show several screens placed freely in space.

The remote that does is [Remote Horizon OS](remote/horizon-os/README.md), built with Meta Spatial SDK. In it a mouse and a keyboard connected to the headset operated the PC on 2026-11-25, with v0.1.1. The headset opened its own menu on the Windows key there too, until v0.1.5 kept the key from it with a key service, tried on 2026-11-26. What the tests showed is in [docs/spatial-client-brief.md](docs/spatial-client-brief.md#what-the-tests-of-the-client-showed) and in its README. On 2026-12-06 the user confirmed, from working with it, that shortcuts with the Windows key work and that the hands make a controller nearly unnecessary.

The UAC prompt, which still needed a walk to the PC then, is answered from the headset since node v0.2.2, as stage 2 tells.

The setup used before, ALVR with SteamVR and Desktop+, streams frames rendered for VR, in which a desktop is sampled twice and text loses sharpness. Remote Horizon OS shows the stream of the monitor itself. The delay of the image is measured as a number in stages 4 and 5, and is not compared with Virtual Desktop.

## 7. Comfortable work with one PC in VR

**Goal:** get a stable environment for daily work before adding more computers.

- [x] Display one and two PC monitors in the VR space.
- [x] Play the sound of the PC in the headset.
- [x] Keep the monitors in place regardless of head movement.
- [x] Allow screens to be moved by a thin handle around the screen, with a hand or a controller.
- [ ] Turn a screen and resize it by hand, modelling the interaction on the Quest interface.
- [x] Check stability and comfort during longer work.

**Done when:** it is possible to work comfortably on the monitors of one PC, operate them with the mouse and keyboard and change their position.

The monitors, the sound and moving the screens were confirmed on a Quest 3 on 2026-11-25, with [Remote Horizon OS](remote/horizon-os/README.md) v0.1.2 and node v0.1.2. Two monitors of one PC stood in space as two panels, each fed by a decoder of its own, and the sound of the PC played next to them. A mouse and a keyboard connected to the headset operated the PC, and the user could grab the panels and move them. The details are in [docs/spatial-client-brief.md](docs/spatial-client-brief.md#what-the-tests-of-the-client-showed), and the sound is described in [docs/audio-protocol.md](docs/audio-protocol.md).

On 2026-12-06 the user confirmed, from working with Remote Horizon OS, that the monitors stay in place, that a thin handle around a screen moves it, and that stability and comfort are high in longer work. A screen cannot yet be turned beyond what grabbing it does, or resized by hand.

The aim is eight to ten hours of work in the headset, and for that the settings of Remote Horizon OS show the battery of the headset and how much of the processor the app uses, from v0.2.4 to v0.2.6 of 2026-12-06. What the first runs showed is in the [README of Remote Horizon OS](remote/horizon-os/README.md#the-test-of-v024).

## 8. Multiple PCs and quick switching in VR

**Goal:** combine several computers into one work environment in the headset.

The connections, the routing of input and the switch itself come from stage 5. This stage adds what needs the space of VR.

The headset has no active PC and no preview. Every joined PC has a switch for each of its monitors, one for the mouse and the keyboard, and one for its sound. A monitor that is on is a panel of its own and stays where the user put it. One PC has the input at a time, and a frame marks its screens. Moving the input moves no screen.

- [x] Bring the connections and the switching of stage 5 to the headset.
- [x] Show the monitors of several PCs at the same time, each as a panel of its own.
- [x] Mark the screens of the PC that has the input.
- [x] Move the input to another PC with the mouse or a single key and without going to another panel: look at its screen, and click or tap Ctrl.
- [ ] Ask the monitors of a PC without the input for one picture per second, and try a lower resolution for them. The first is built as **Lower rate** and was not tried.
- [ ] Check in the headset that input reaches only the PC that has it, that buttons and keys are released on the previous one, and that a disconnected PC is handled.
- [x] Measure what Remote Horizon OS costs the processor of the headset with two monitors of one PC.
- [ ] Measure the cost of the streams of several PCs in the headset and choose the quality parameters.

**Done when:** the user sees the screens of at least two computers, can move the input from one to the other without setting the session up again by hand, and input reaches the right PC.

The first three ticked items were confirmed on a Quest 3 on 2026-12-05, with Remote Horizon OS v0.1.8: three screens of two PCs stood in space, and the input moved to the other PC and back, with the frame following it. What the input did on the PCs was not part of that test. The processor was measured on 2026-12-06 with v0.2.6: the app kept 51 to 88% of one core busy, and the pictures of the two monitors took 2 to 3% and less than 1% of it. The pictures are decoded outside the app, so that is not in these numbers. The details are in the [README of Remote Horizon OS](remote/horizon-os/README.md#the-test-of-v026).

Look and click was confirmed on 2027-01-02 with v0.2.10: in twenty minutes the input moved 34 times between a PC and a phone by looking at a screen and clicking or tapping Ctrl, and never by the shortcut. The direction of the head was precise enough for it. The switch that turns it off was not tried. The details are in the [same README](remote/horizon-os/README.md#the-test-of-v0210).

For measurements, here and in stage 5, we assume about 30–60 FPS for the desktop stream of the computer that has the input and about 1 FPS for the others. For those we will also test a lower resolution.

## 9. Protected connections

**Goal:** only devices the user paired can connect to a node, and everything between them travels encrypted.

Before this stage the node took every connection that reached its port, and nothing was encrypted. The keys sent can spell a password, the image can show one, and whoever connects controls the PC. In the local network that reaches everyone in the network. To a PC elsewhere the connection runs through Tailscale, which encrypts it but does not tell the node which device is allowed.

The number of this stage is not its place in the order. It can be done at any time, and it had to be done before the node answers the UAC prompt, an item of stage 2, because such a node hands the whole PC to whoever reaches it.

It was built on 2026-12-06 and ran on both devices the same day: node v0.2.1, Remote Android and Remote Horizon OS v0.2.3. The exchange is described in [docs/pairing-protocol.md](docs/pairing-protocol.md). The stage is closed for now, and what is left of it is the boxes below that are not ticked.

| | Phone, Android 15, through Tailscale | Quest 3, Android 14, local network |
|---|---|---|
| Key of the app in the key store of Android | made, and kept across an update of the app | made |
| TLS 1.3 with the node | yes, key exchange X25519 | yes, key exchange not read |
| Refused before it was paired | yes | yes |
| Paired with one code | yes | yes |
| Let in without a code afterwards | yes, after a restart of the app and of the node | not tried |
| Cut off when removed from the list while connected | yes, three connections within 0.3 s | not tried |
| Round trip of input, median | about 20 ms | 5.0 ms, against 4.3 ms with v0.1.8 the day before |

Recorded traffic: 45 seconds between the Quest and the PC with two monitors, input and sound running, 5.2 MB of data. None of the bytes that travelled in the open before, no line of text and no start of an H.264 picture was in it, and its entropy was 7.9995 bits per byte. No connection was opened in that time, so the recording does not hold the start of one.

Settled on 2026-12-05:

- Every connection uses TLS 1.3, and no cryptography of our own is written: a TLS library in the node, and the TLS that Android brings in the apps.
- The lowest Android version of Remote Android goes up to one that has TLS 1.3. Today it allows Android 8, which has none.
- A device is paired by a code that the node shows in its window and the user types into the app. The node makes the code at random. A device needs it when it is paired with a node, and not for each connection: afterwards the two know each other by their keys.
- No connection stays unprotected. That includes the question for the version of the node, which the app asks today before it knows the node.

Settled on 2026-12-06:

- The code is random and has 12 characters to begin with, and it is checked with an ordinary proof. Inside TLS each side shows the other a keyed hash, an HMAC, of the code together with the TLS keys of both ends. A proof that covers both keys cannot be passed on by a device in between. This needs nothing beyond HMAC-SHA-256, which Android has and which the TLS library of the node brings.
- What 12 characters hold against, with 32 possible characters each, which is about 10^18 codes. A listener sees nothing of the code. Guessing by connecting is hopeless. A device that puts itself in between at the moment of pairing gets one proof from the app and can then try codes on its own computer, without the node noticing. That is estimated, not measured, at about two years for one strong graphics card. A code is good for five minutes at most, and finding it in that time would take about two hundred thousand such cards. The protection against such a device is the cost and not an impossibility, and with so short a time the cost is out of reach.
- The code is not stretched for now, that is, not put through a slow function such as PBKDF2 before the proof. Stretching would make every guess about a million times dearer, as four more characters would, at the price of a second at pairing, a number of rounds to choose and a salt. Either can be added later.
- A short code checked with a password-authenticated key exchange, as TeamViewer does with SRP, is the step after this one and not part of this stage. It is taken up when the project has users, or when the interest in it grows, and the protection is worth its price. Today nothing is protected at all, so the plain way gives nearly all of the gain, and the exchange would only complicate it.
- The code is typed. The node shows it in three groups of four characters, from an alphabet without characters that are easily taken for each other, such as 0 and O, or 1, I and l. The field in the app puts the dashes in by itself, right after the fourth and the eighth character, makes the letters capital ones and ends at twelve characters. The app does not know which characters a code can have: it sends what was typed, and the node says whether it is the code.
- The first version does without a physical keyboard for the field of the code. In the headset the code is typed the way the address of a PC is typed today. The keyboard is wanted and comes later.
- A wrong try is an attempt to pair with a wrong proof. A connection that ends before it sent a proof is not one. The tries are counted for the code, and not for each device.
- Pairing works only while the node shows its pairing window, and every opening of that window makes a new code. The window shows the code, the time left and a button for a new code, and closes itself after five minutes. While it is closed the node has no code and pairs nothing. A code matters only at pairing, and a new one disconnects no device that is paired.
- A pairing lasts a week to begin with. After that the device is paired again, with a new code. That is long enough not to be a nuisance and short enough not to be too dangerous. An earlier version of this plan gave the week to the code, which was a misunderstanding: it was always meant for the pairing.
- The week counts from the moment of pairing, and not from the last connection. Pairing a device again before the week is over starts a new week. A device that is still paired can do that without a walk to the PC, since it shows the screen with the code.
- When a pairing ends, the node closes the open connections of that device at once. The app warns a day before.
- A pairing window pairs one device and closes with it. The next device gets a new window and a new code. This replaces the first idea of the same day, one code for every device while the window is open.
- After three wrong tries the code stops working, and the node does not make a new one by itself, as had been settled the day before. The window says that there were three wrong tries, and the user makes a new code there. Until then no device can be paired. Someone in the network can so keep the user from pairing while the window is open, and the window is where the user sees it.
- A device that is not paired and connects while the window is closed is told that pairing is not open on that PC.
- The list of paired devices names each one by its model and the kind of app, with the day it was paired and the time it last connected. A device gets no name from the user.
- Removing a device from the list closes its open connections at once.
- When a node shows another key than the one the app paired with, the app gives no warning. It treats the node as one it is not paired with and asks for the code. The key it knew is replaced when the new pairing succeeds.
- The logs of an app need the pairing like every other connection. Until a device is paired its logs wait in the file on the device, as they do today without a connection, so trouble with pairing itself shows only in the log of the node.

Choosing:

- [x] Check that the TLS library builds in the node with the Rust toolchain used here on Windows. It does: rustls with aws-lc-rs, and no further tool had to be installed.
- [x] Check that TLS 1.3 connects from the phone and from the Quest. It does from both.
- [x] Write down exactly what the proof covers, in a document of the protocol. That much is a design of our own, made of parts from libraries. It is in [docs/pairing-protocol.md](docs/pairing-protocol.md#the-proof), for the user to read.

Building:

- [x] Give the node a key of its own, made on its first start and kept, and every app one of its own, kept in the key store of Android.
- [x] Pair a device with one code. Afterwards the node and the device know each other by their keys and connect without a question.
- [ ] End a pairing after a week and close the connections of the device at that moment. Show in the app and in the node how long each pairing still lasts, and warn in the app a day before.
- [ ] After the first version, let the code be typed with a keyboard connected to the headset. Today the keys of such a keyboard reach the window of the activity and no panel, and the settings, where the field will be, are worked with a controller or a hand.
- [ ] Make pairing possible without sitting at the PC. The code is on the screen of the PC, which a device that is not paired does not show yet. The first device of a PC is therefore paired where its screen can be seen some other way, at the PC itself or through the client of a cloud PC. A further device can read the code on a device that is paired already and shows that screen.
- [x] Refuse every connection from a device that is not paired, for all five kinds of connection: input, image, sound, the question for the version, and logs.
- [x] Put all five inside TLS. In the apps every connection is opened in the shared module, in five places, and in the node all arrive in one, so the change has few places to go.
- [x] List the paired devices in the window of the node and let one be removed there.
- [ ] Let the app forget a node. It is built as Unpair and was not tried.
- [ ] Prefer the key exchange that resists a quantum computer, X25519 together with ML-KEM, where both ends have it, and fall back to X25519 where they do not. Show in the app and in the node which one a connection got. The phone got X25519. What the Quest got was not read.
- [x] Say plainly, on both sides, when a connection is refused because the device is not paired.
- [ ] Say it as plainly when a version is too old. An app from before v0.2.0 is refused as one that does not speak TLS, which was not tried on a device.
- [ ] Say in the app when the node did not prove that it knows the code. With the code typed correctly that is the sign of a device in between. Closing the pairing window, or a new code, then makes a guessed one worthless.
- [x] Never log a key or a pairing code. The logs of the day the devices were paired hold nothing of the shape of a code.

Measuring:

- [ ] Measure the time to open a connection in the local network and through Tailscale. A change of the monitor opens a new one, so that is where the user would feel it.
- [x] Measure the round trip of input against the unprotected one. From the Quest it is 5.0 ms in the median, against 4.3 ms the day before.
- [ ] Compare the pictures per second, which depend on what the screen shows, on the same picture.
- [x] Record the traffic and check that it shows no key and no picture.

**Done when:** a device that was not paired cannot connect, recorded traffic shows nothing readable, pairing a new device takes one code, and working is not noticeably slower than before.

Every protocol changes, so an older app and an older node no longer work with the new ones. By [docs/versioning.md](docs/versioning.md) this is the step to v0.2.0 for the node, Remote Android and Remote Horizon OS together.

rustls, the TLS library of the node, has the key exchange with ML-KEM and prefers it, and got it against a client of its own. The phone with Android 15 got X25519, which is encrypted and safe today and not proof against a quantum computer. The exchange with ML-KEM protects recorded traffic from being decrypted years later.

A short code of six to eight digits was the other way, and it needs a password-authenticated key exchange from a library on both sides. The libraries were looked at on 2026-12-06, in documentation and in source, with nothing built:

- For Rust, `spake2` 0.4.0 and `srp` (0.6.0, and 0.7.0-rc.3 not yet released) say themselves that they were never audited. `opaque-ke` 4.0.1 was audited in 2021, in an older version, and has no counterpart for Android.
- Android documents no such exchange of its own. Bouncy Castle 1.87 has SRP-6a and J-PAKE. No Rust library for J-PAKE was found.
- `srp` 0.7.0-rc.3 and Bouncy Castle compute the shared secret alike and the session key and both proofs differently, so they work together only with formulas written by hand.
- What is left is the same Rust library on both ends, compiled for Android, which brings native code and the NDK into apps that have neither. That is not worth a code shorter by four characters that is typed four times a week.

This stage does not protect against someone who already controls the PC, the phone or the headset, and it does not cover the UAC prompt, which stays with stage 2.

## 10. An Android phone as a node

**Goal:** show the screen of an Android phone in the headset as one more screen, and operate it from there.

The node for Android is an app on the phone, in [node/android](node/android). It speaks the protocols of the node for Windows, so a remote joins and pairs it like a PC.

- [x] Pair a remote with the phone, with the code the phone shows.
- [x] Show the screen of the phone in the headset, held upright.
- [x] Give it its new shape when the phone is turned.
- [x] Keep one approval of the screen capture while remotes open and close the image.
- [x] Capture and encode nothing while no remote shows the image.
- [x] Limit the height of an upright screen in the headset, so that a phone does not stand taller than the monitors next to it.
- [x] Move a pointer on the phone, tap, drag and scroll with the mouse.
- [x] Type into the fields of the phone, Polish characters included.
- [ ] Release what is held when a connection ends or falls silent.
- [x] Measure the bit rate of the image and the delay of the encoder.
- [ ] Measure the delay up to the headset, and what the node costs the battery of the phone.
- [ ] Check the pointer on a phone that lies on its side.
- [ ] Build the app in the checks of every push, and publish it with the other nodes.

**Done when:** a phone that was paired once and whose screen capture was approved is seen and operated from the headset without touching it.

The first ticked items were confirmed on 2026-12-30 with node v0.2.4 on a Xiaomi 23049PCD8G with Android 15 and Remote Horizon OS v0.2.9 on a Quest 3. The phone was paired with one code, and its screen of 1080×2400 stood in the headset as a panel of 0.405×0.9 m next to two monitors of a PC, which kept their size. The numbers are in [docs/image-protocol.md](docs/image-protocol.md#the-image-on-android). In a second test the same day, with v0.2.5, the screen of the phone was turned off and on while the headset showed it. The image ended and came back by itself after seven seconds, on the same approval, and nothing was captured in between. The same had happened with v0.2.4, where the capture also stopped when the headset left the phone. The mouse and the keyboard of the headset operated the phone in that test, with a round trip of 9.7 ms in the median, and the user confirmed that tapping, dragging, scrolling and typing did what they should. Later the same evening the phone was turned eight times. Each time its panel in the headset changed between 0.405×0.9 m and 1.6×0.72 m, and the connection stayed open.

Settled on 2026-12-30:

- The input goes through an accessibility service. It has no hover and no right click, few keyboard shortcuts work, and the user turns the service on by hand. That is good enough for the first version.
- Someone approves the screen capture on the phone for each session, and it ends when the phone locks. A phone is not as remote as a PC.
- The sound of the phone comes later.
- Input at the level of adb, as scrcpy sends it, would lift most of those limits. It is an optional extra and not part of this stage.

## Open decisions

- The capture method, encoder, codec and transport of the image. Stage 4 decides.
- How a connection to the chosen PC is set up, beyond typing its address by hand.
- The action that switches the active PC. Stage 5 decides it for the phone.
- How a passive PC is kept ready for a switch. Stage 5 decides.
- The target quality parameters, the number of simultaneous computers and how screens are anchored.

We make each decision in the stage that provides the data needed to assess it. Settled so far: Kotlin for the remotes, Rust with egui for the Windows side, and TCP for input, whose round trip measured 4 to 7 ms while the mouse was moving. For the headset: a remote of our own, built with Meta Spatial SDK, with no part of ALVR, input from a mouse and a keyboard connected to the headset, and screens that keep their places when the input moves to another PC.

Stages 2 to 4 work and each has a few open items, listed above. Stage 5, several PCs on Android, is under way: two PCs are connected at once and switched by touch, and the rest of its list is open. Stages 6 to 8 run in Remote Horizon OS: the monitors of several PCs stand in space as panels, the sound of one PC plays, and a mouse and a keyboard connected to the headset operate the PC that has the input. Open there are releasing input and recovering a connection, turning and resizing a screen by hand, and measurements with several PCs. Stage 9, protected connections, works on the phone and on the Quest 3 and is closed for now, with a few items open. Stage 10, an Android phone as a node, works with one phone: it is seen and operated from the headset, and a few items are open.
