# Conflux Receiver

The receiver for Windows. It accepts mouse and keyboard input from the [Android app](../android/README.md) and applies it to this PC, which is stages 2 and 3 of [ROADMAP.md](../ROADMAP.md). It also accepts the app's logs, shows them in its window and writes every line to a file.

## Running

The project needs Rust 1.85 or newer with the MSVC toolchain. The window is built with [egui](https://github.com/emilk/egui).

```powershell
cargo run --release
```

The built program is `target\release\conflux-receiver.exe` and can also be started directly. A release build opens no console.

The firewall of the PC has to allow incoming connections to the receiver on private networks. Windows Firewall asks on the first run, and other firewalls need a rule of their own. The phone and the PC must be on the same network.

| Option | Meaning |
|---|---|
| `--port PORT` | Port to listen on, 47800 by default |
| `--dir DIR` | Directory for log files, `logs` by default |

Options go after `--`, for example `cargo run --release -- --port 47801`. If the receiver cannot start, for example because the port is taken, the window shows the reason.

## Mouse and keyboard input

The app opens a second connection to the same port for input. The format is described in [docs/input-protocol.md](../docs/input-protocol.md).

The receiver applies movement, buttons, the wheel and keys with `SendInput`, so Windows treats them like those of a mouse and keyboard connected to the PC. The pointer speed and acceleration set in Windows apply to the movement.

Keys arrive as physical keys and are injected as scan codes. The keyboard layout set in Windows decides what they type, including characters typed with the right Alt key.

Buttons and keys pressed through the receiver are released when the app reports the end of capture, when the connection ends for any reason, and when nothing arrives from the phone for two seconds.

**Control this PC** in the window turns applying input on and off. While it is off, input is still counted, and buttons and keys held at that moment are released.

The receiver does not show or store which keys were pressed. Key messages are only counted.

Limitations:

- Windows ignores injected input for windows of programs that run with higher privileges than the receiver, such as an administrator console, and on the secure desktop of the UAC prompt and the lock screen.
- The input does not reach the PC while the app is in the background, because the phone drops its connections then.

## Window

The top of the window shows the connection:

- **Address for the phone** is what to enter in the app. It is the address of the network interface this PC uses for outgoing traffic.
- **Input** shows where the input connection comes from and for how long, or when and why it was lost.
- **Logs** shows the same for the log connection.
- **Phone** is the model and Android version reported by the app.
- **Mouse capture** follows the capture state reported by the app.
- **Log file** is the file of the current run.

Below are the counters: input messages, log lines received, movement events in the logs, their current rate and the number of missing lines.

The event list shows everything the phone logged except movement, button and wheel input marked `INPUT`, and the receiver's own notes marked `#`. Movement arrives more than a hundred times a second, so it is only counted. The list keeps the last 2000 events.

## Log files

Each run creates a file `logs\conflux-YYYYMMDD-HHMMSS.log` named after the local time. A line of the file is the receive time on the PC in milliseconds since the Unix epoch, a tab, and the line as received from the phone. Lines with `#` after the receive time are the receiver's own notes: connections and disconnections of both channels and gaps in the numbering. Input itself is not written to the file.

The receiver reports a gap when the `seq` number of the next line is greater than the previous one plus one. A number lower than the previous one means the app was restarted and is not reported.
