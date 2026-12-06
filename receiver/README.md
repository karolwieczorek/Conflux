# Conflux Receiver

The Windows side of Conflux. It accepts mouse and keyboard input from the [Android app](../android/README.md) and applies it to this PC, and it sends the image of a monitor to the app. These are stages 2 to 4 of [ROADMAP.md](../ROADMAP.md). It also accepts the app's logs, shows them in its window and writes every line to a file.

## Running

The project needs Rust 1.85 or newer with the MSVC toolchain. The window is built with [egui](https://github.com/emilk/egui).

```powershell
cargo run --release
```

The built program is `target\release\conflux-receiver.exe` and can also be started directly. A release build opens no console.

The firewall of the PC has to allow incoming connections to the receiver on private networks. Windows Firewall asks on the first run, and other firewalls need a rule of their own. The phone and the PC must be on the same network.

The receiver listens on every network interface of the PC. It lets in only the devices that were paired with it, and everything it sends and receives is encrypted with TLS 1.3. The next section says how a device is paired. The port still does not belong on the internet: a private network such as Tailscale is the way to a PC elsewhere.

| Option | Meaning |
|---|---|
| `--port PORT` | Port to listen on, 47800 by default |
| `--dir DIR` | Directory for log files, `logs` by default |
| `--data DIR` | Directory for the key of the receiver and the list of paired devices, `%LOCALAPPDATA%\Conflux` by default |
| `--video-encoder NAME` | ffmpeg encoder for the image, `h264_nvenc` by default |

Options go after `--`, for example `cargo run --release -- --port 47801`. If the receiver cannot start, for example because the port is taken, the window shows the reason.

## Pairing

A device connects only after it was paired with this receiver, and it stays paired for a week. The exchange is described in [docs/pairing-protocol.md](../docs/pairing-protocol.md).

To pair a device:

1. Press **Pair a device** in the window of the receiver. A window opens with a code of twelve characters in three groups, such as `ABCD-EFGH-2345`.
2. Type the code into the app, at the PC it is to be paired with. Capital and small letters are the same, and the dashes can be left out.
3. The window closes once the device is paired, and the device is on the list behind **Paired devices**.

The receiver pairs only while that window is open. A window pairs one device and closes with it, and it closes by itself after five minutes. Every opening makes a new code, so a code pairs one device and lives for five minutes at most. Closing the window or making a new code disconnects nobody: a code matters only at the moment of pairing.

After three wrong tries the code stops working. The window says so and where the last wrong try came from, and **New code** makes another. Nothing is paired until then. A wrong try is a proof made with a wrong code. A connection that ends before it sent a proof is not counted.

**Paired devices** lists the devices with the day each was paired, how long its week still lasts, and when it last connected. **Remove** takes a device off the list and closes its connections at once. When the week of a device is over, the receiver closes its connections at that moment, and the device has to be paired again. Pairing a device again before that starts a new week.

The first device of a PC has to be paired where the screen of the PC can be seen some other way, at the PC itself or through the client of a cloud PC. A device that is paired shows the screen, so the next one can be paired through it.

The receiver makes a key of its own on its first start and keeps it, with the list of paired devices, in the directory named by `--data`. An app knows the receiver by that key. Deleting the files `receiver-key.der` and `receiver-certificate.der` there makes a new key on the next start, and every device then has to be paired again. Two receivers on one PC that use the same directory share the key and the list.

A connection that is refused shows in the window under **Refused**, with the address it came from and the reason: the device is not paired, its pairing has ended, or it does not speak TLS, which is what an app from before v0.2.0 looks like. The log notes a refusal once and not again for a minute, because such a device keeps trying.

## Mouse and keyboard input

The app opens a second connection to the same port for input. The format is described in [docs/input-protocol.md](../docs/input-protocol.md).

The receiver applies movement, buttons, the wheel and keys with `SendInput`, so Windows treats them like those of a mouse and keyboard connected to the PC. The pointer speed and acceleration set in Windows apply to the movement.

Keys arrive as physical keys and are injected as scan codes. The keyboard layout set in Windows decides what they type, including characters typed with the right Alt key.

Buttons and keys pressed through the receiver are released when the app reports the end of capture, when the connection ends for any reason, and when nothing arrives from the phone for two seconds.

**Control this PC** in the window turns applying input on and off. While it is off, input is still counted, and buttons and keys held at that moment are released.

The receiver does not show or store which keys were pressed. Key messages are only counted.

Limitations:

- Windows ignores injected input for windows of programs that run with higher privileges than the receiver, such as Task Manager, the On-Screen Keyboard or an administrator console. A receiver started as administrator reaches them. That has a price: every paired device then controls those windows too, and the receiver has to be started that way by hand after every restart of the PC, with the UAC prompt confirmed at the PC itself.
- The secure desktop of the UAC prompt and the lock screen take no injected input and are not in the image, also for a receiver started as administrator. While one of them is up, the PC can be operated only at the PC.
- The input does not reach the PC while the app is in the background, because the phone drops its connections then.

## Image

When the app asks for it, the receiver sends the image of one monitor, including the mouse cursor. The app chooses the monitor from the list the receiver gives it. The format and the measurements behind it are in [docs/image-protocol.md](../docs/image-protocol.md).

Capturing and encoding are done by ffmpeg, which the receiver starts for as long as a phone shows the image. ffmpeg has to be installed and in `PATH`, in a version that has the `gfxcapture` filter. Version 9.0 was used.

The default encoder is NVENC, for NVIDIA graphics cards. On other hardware start the receiver with another H.264 encoder of ffmpeg, for example `--video-encoder h264_qsv` for Intel, `h264_amf` for AMD or `h264_mf` for whatever Windows offers. Only NVENC and `h264_mf` have been tried.

NVENC needs an NVIDIA driver that is recent enough for the ffmpeg in use. With an older driver the image does not start, and ffmpeg reports that the driver does not support the required NVENC API version and names the oldest driver that does. This was met on a cloud PC with ffmpeg 9. There are two ways out: update the driver, or start the receiver with another encoder, for example `--video-encoder h264_mf`.

Limitations:

- The receiver does not try another encoder by itself when the chosen one cannot start. It reports the error of ffmpeg to the app and in its window.
- The secure desktop of the UAC prompt and the lock screen are not captured.
- Protected video shows up black.

## Sound

When a client asks for it, the receiver sends the sound of the PC: what the default playback device of Windows plays, all programs together. The format is in [docs/audio-protocol.md](../docs/audio-protocol.md).

The sound is taken with WASAPI loopback through the crate `cpal`, which is built into the receiver, so nothing has to be installed for it. It is captured only while a client plays it. The window notes the start and the end of a sound connection in its list of events.

Limitations:

- The sound goes on playing on the PC as well. To hear it in the headset only, turn the speakers of the PC down or choose a playback device nobody listens to.
- The samples are sent uncompressed, 1.5 Mbit/s for two channels at 48000 Hz.
- Of a playback device with more than two channels only front left and front right are sent.
- When the default playback device changes, the receiver goes on with the one it started with until the client connects again.

## Version

The title of the window names the version of the receiver, and the first line of every log file does too. The app asks the receiver for it and shows it next to the PC, in the way described in [docs/info-protocol.md](../docs/info-protocol.md). What the numbers mean is in [docs/versioning.md](../docs/versioning.md).

## Window

The top of the window shows the connection:

- **Address for the phone** is what to enter in the app. It is the address of the network interface this PC uses for outgoing traffic.
- **Devices** has the buttons **Pair a device** and **Paired devices**, and says how many devices are paired and how many of them are connected.
- **Refused** appears for a minute after a connection was turned away, with its address and the reason.
- **Input** shows where the input connection comes from and for how long, or when and why it was lost.
- **Image** shows who the image is sent to, what was asked for, and the current number of pictures per second and bit rate. A still screen shows zero, because nothing is sent then.
- **Logs** shows the same for the log connection.
- **Phone** is the model and Android version reported by the app.
- **Mouse capture** follows the capture state reported by the app.
- **Log file** is the file of the current run.

Below are the counters: input messages, log lines received, movement events in the logs, their current rate and the number of missing lines.

The event list shows everything the phone logged except movement, button and wheel input marked `INPUT`, and the receiver's own notes marked `#`. Movement arrives more than a hundred times a second, so it is only counted. The list keeps the last 2000 events.

## Log files

Each run creates a file `logs\conflux-YYYYMMDD-HHMMSS.log` named after the local time. A line of the file is the receive time on the PC in milliseconds since the Unix epoch, a tab, and the line as received from the phone. Lines with `#` after the receive time are the receiver's own notes: its version and port at the start, connections and disconnections of the channels, pairings, wrong tries, refused connections, and gaps in the numbering. Input itself is not written to the file, and neither is a pairing code or a key.

The receiver reports a gap when the `seq` number of the next line is greater than the previous one plus one. A number lower than the previous one means the app was restarted and is not reported.
