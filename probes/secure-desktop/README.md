# Secure desktop probe

A small program that answers one question for the open item of stage 2 in [ROADMAP.md](../../ROADMAP.md): can the UAC prompt of Windows be captured and given input by a program of ours?

Windows shows the prompt on the secure desktop, which only the system account reaches. The probe does what a receiver would have to do, in the smallest form, and writes down what works. It is not part of the receiver and changes nothing in it.

## What it does

- `launch` runs as the system account outside every session, where a service or a scheduled task of that account runs. It starts the second half inside the session of the user, still as the system account.
- `watch` follows which desktop takes the input. It first lets ffmpeg capture a second of the ordinary desktop, to compare with. When the input goes to the secure desktop, it attaches a thread to it and tries three things there:
  - it moves the pointer 40 units to the right and back, and reads its position in between,
  - it lets ffmpeg capture 30 pictures with Desktop Duplication (`ddagrab`),
  - it lets ffmpeg try the same with Windows Graphics Capture (`gfxcapture`), which the receiver uses.

It listens on no network, presses no button, types nothing and keeps no picture: ffmpeg throws the pictures away, and only whether it got them is written down.

## What it showed

Run once, on 2026-12-06, on Windows 11 with a GeForce RTX 3090 and ffmpeg 9.0.2:

- The system account, started by a scheduled task outside every session, put a process into the session of the user.
- With a UAC prompt up, the input desktop was `Winlogon`, and a thread attached itself to it.
- The pointer moved: from x 871 to 902 on the way out and to 852 on the way back. The distances differ from the 40 units sent because Windows applies the speed and acceleration of the pointer.
- `ddagrab` got 30 pictures of the secure desktop in 1378 ms, against 1387 ms on the ordinary desktop.
- `gfxcapture` failed at once: `Failed to setup graphics capture for monitor (0x80070424)`, the error for a service that does not exist. It was not tried as the system account on the ordinary desktop, so it is not known which of the two it fails on.

## Running it

Build it with `cargo build --release` in this directory.

The test needs someone at the PC, because it shows two UAC prompts and neither can be answered from a phone or a headset:

1. From a PowerShell started as administrator, register a scheduled task that runs `secure-desktop-probe.exe launch LOG FFMPEG 120` as `SYSTEM`, and start it. `LOG` is the path of the log file and `FFMPEG` the full path of ffmpeg, both absolute.
2. Within the two minutes that follow, make Windows show a UAC prompt, for example by starting any program as administrator. Leave the prompt on the screen for about fifteen seconds, then answer it either way.
3. Remove the scheduled task.

## Reading the log

Every line starts with the time in milliseconds since the Unix epoch.

| Line | Meaning |
|---|---|
| `launch started watch pid=… in session=…` | The system account could start a process in the session of the user |
| `input desktop: Default` / `Winlogon` | Which desktop takes the input. `Winlogon` is the secure one |
| `secure: thread attached to the secure desktop` | The process reached the secure desktop |
| `secure input: … verdict=moved` | Input sent from there arrived |
| `capture secure ddagrab: got 30 pictures` | Desktop Duplication captures the secure desktop |
| `capture secure gfxcapture: …` | What the capture of the receiver does there |
| `… FAILED … error=N` | A step that did not work, with the error code of Windows |

What ffmpeg wrote about a capture is in a file next to the log, named after the desktop and the method.
