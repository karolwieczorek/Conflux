# Conflux Receiver

The receiver for Windows. In stage 1 of [ROADMAP.md](../ROADMAP.md) it accepts logs from the [test app](../android/README.md), prints them to the console and writes them to a file. In stage 2 it will become the receiver of mouse events.

## Running

The project needs Rust 1.85 or newer and has no external dependencies.

```powershell
cargo run --release
```

On start the receiver prints the address to enter in the app on the phone. On the first run Windows Firewall asks whether to allow incoming connections, which has to be allowed for private networks. The phone and the PC must be on the same network.

| Option | Meaning |
|---|---|
| `--port PORT` | Port to listen on, 47800 by default |
| `--dir DIR` | Directory for log files, `logs` by default |
| `--verbose` | Also prints every movement event to the console |

Options go after `--`, for example `cargo run --release -- --port 47801`.

## Log files

Each run creates a file `logs\conflux-YYYYMMDD-HHMMSSZ.log` with the UTC time in its name. A line of the file is the receive time on the PC in milliseconds since the Unix epoch, a tab, and the line as received from the phone. Lines with `#` after the receive time are the receiver's own notes: connection, disconnection and a gap in the numbering.

Every line goes to the file. In the console, movement events are replaced by a count printed once a second, because printing each of them would slow reception down.

The receiver reports a gap when the `seq` number of the next line is greater than the previous one plus one. A number lower than the previous one means the app was restarted and is not reported.
