# Conflux Receiver

The receiver for Windows. In stage 1 of [ROADMAP.md](../ROADMAP.md) it accepts logs from the [test app](../android/README.md), shows the connection in a window and writes every line to a file. In stage 2 it will become the receiver of mouse events.

## Running

The project needs Rust 1.85 or newer with the MSVC toolchain. The window is built with [egui](https://github.com/emilk/egui).

```powershell
cargo run --release
```

The built program is `target\release\conflux-receiver.exe` and can also be started directly. A release build opens no console.

On the first run Windows Firewall asks whether to allow incoming connections, which has to be allowed for private networks. The phone and the PC must be on the same network.

| Option | Meaning |
|---|---|
| `--port PORT` | Port to listen on, 47800 by default |
| `--dir DIR` | Directory for log files, `logs` by default |

Options go after `--`, for example `cargo run --release -- --port 47801`. If the receiver cannot start, for example because the port is taken, the window shows the reason.

## Window

The top of the window shows the connection:

- **Address for the phone** is what to enter in the app. It is the address of the network interface this PC uses for outgoing traffic.
- **Connection** shows where the phone connected from and for how long, or when and why the connection was lost.
- **Phone** is the model and Android version reported by the app.
- **Mouse capture** follows the capture state reported by the app.
- **Log file** is the file of the current run.

Below are the counters: lines received, movement events, their current rate and the number of missing lines.

The event list shows everything the phone sent except movement, plus the receiver's own notes, marked `#`. Movement arrives hundreds of times a second, so it is only counted. The list keeps the last 2000 events, and the log file keeps everything.

## Log files

Each run creates a file `logs\conflux-YYYYMMDD-HHMMSS.log` named after the local time. A line of the file is the receive time on the PC in milliseconds since the Unix epoch, a tab, and the line as received from the phone. Lines with `#` after the receive time are the receiver's own notes: connection, disconnection and a gap in the numbering.

The receiver reports a gap when the `seq` number of the next line is greater than the previous one plus one. A number lower than the previous one means the app was restarted and is not reported.
