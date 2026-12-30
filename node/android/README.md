# Conflux Node Android

Conflux Node for an Android phone or tablet. It shows the screen of the phone to the [remotes](../../remote/README.md) that are paired with it, and lets them operate it with their mouse and keyboard. A remote joins it like a PC. It is stage 10 of [ROADMAP.md](../../ROADMAP.md). On the phone it is called **Conflux Node**, and it can be installed next to Remote Android.

**Version 0.2.5:**

- Mouse and keyboard input, through an accessibility service.
- The app redraws its screen only when something on it changed.

**Version 0.2.4:**

- The first version: pairing, and the image of the screen.

## Running

1. Open **Conflux Node** and press **Start the node**. Android asks for the notification of the node on the first start, and for the screen capture on every start.
2. Join the phone in a remote by one of the addresses the app shows. A phone and a remote in different networks reach each other through a private network such as Tailscale.
3. Press **Pair a device** and type the code into the remote. A pairing lasts a week. The rules are those of the [node for Windows](../README.md#pairing).

The node keeps running behind other apps until **Stop the node** in the app or **Stop** in its notification. It does not start by itself with the phone.

## Screen

Android wants the capture approved by hand for every session, and there is no way around that. One approval serves any number of connections until the session ends: when the node is stopped, when the capture is stopped in the status bar, and on newer versions of Android when the phone locks. **Allow the screen capture** starts another. Until then a remote is told why it gets no image.

- The node captures and encodes only while a remote watches.
- While one does, the phone does not lock by itself. Its screen may go dim.
- With the screen of the phone off there is no image.
- Apps that forbid screenshots, such as those of banks, are black in the image.

How the image is made is in [docs/image-protocol.md](../../docs/image-protocol.md#the-image-on-android).

## Mouse and keyboard

Operating the phone needs the accessibility service **Conflux input**, which only the user can turn on:

1. Press **Accessibility settings** in the app and turn on **Conflux input**.
2. When Android calls that a restricted setting, as it does for an app that was installed from a file, press **App info**, choose **Allow restricted settings** in the menu at the top, and go back to the first step. The menu has that entry only after the first step was tried.

An update of the app may turn the service off again.

With it on, every paired device can operate the whole phone while the node runs. The service does not read the screen, and neither the app nor its log keeps what was typed.

| On the remote | On the phone |
|---|---|
| Mouse | An arrow that the node draws |
| Left button | A finger: tap, press long, drag |
| Wheel | Scrolls what is under the arrow |
| Right button | Back |
| Keys | Type into the text field that has the cursor, from Android 13 on, in the layout Polish (Programmers) |
| Escape, Windows key, Alt+Tab | Back, Home, recent apps |

There is no hover, no right click and no other system shortcut. The details are in [docs/input-protocol.md](../../docs/input-protocol.md#the-input-on-android).

## Log

The app writes what it did to a file on the phone, along with the logs of a remote that sends them here. **Save the log to a file** puts a copy wherever a file can be saved, for example into Google Drive. It holds no code, no key and nothing that was typed. The app keeps the latest 4 to 8 MB.

## Building

The app is the module `node-android` of the Gradle project in [remote](../../remote/README.md#building), because it uses the shared module there. In that folder:

```powershell
$env:JAVA_HOME = "$env:ProgramFiles\Android\Android Studio\jbr"; .\gradlew.bat :node-android:assembleDebug
```

The APK is created at `node\android\build\outputs\apk\debug\node-android-debug.apk`. With `node-android.apk.copy.dir=<folder>` in `remote\local.properties` every build copies it there under a name with its version. The version is the one in [node/Cargo.toml](../Cargo.toml), which all nodes share.

`minSdk` is 29, the first Android with TLS 1.3. `targetSdk` is 36: from 37 on, Android 17 lets an app take connections from the local network only with a permission the app does not ask for yet.

The unit tests run on the PC. They try the server against the client of the remotes, and leave out what only Android has: the capture, the encoder, the accessibility service and the key store.

## What is not there yet

- Sound.
- A start with the phone, and a capture without the approval by hand. Android does not allow the second.
