# Secure desktop probe

A small program that answers one question for the open item of stage 2 in [ROADMAP.md](../../ROADMAP.md): can the UAC prompt of Windows be captured and given input by a program of ours?

Windows shows the prompt on the secure desktop, which only the system account reaches. The probe does what a receiver would have to do, in the smallest form, and writes down what works. It is not part of the receiver and changes nothing in it.

## What it does

- `launch` runs as the system account outside every session, where a service or a scheduled task of that account runs. It starts the second half inside the session of the user, still as the system account.
- `watch` follows which desktop takes the input. It first lets ffmpeg capture the ordinary desktop, with Desktop Duplication (`ddagrab`) and with Windows Graphics Capture (`gfxcapture`), which the receiver uses. Every time the input goes to another desktop, up to three times, it attaches a thread to that desktop and tries there:
  - it moves the pointer 40 units to the right and back, and reads its position in between,
  - it lets ffmpeg capture with `ddagrab`, passing on only changed pictures, and encode with NVENC as the receiver does, into FLV that is thrown away,
  - it lets ffmpeg capture one picture of the second monitor,
  - it lets ffmpeg try `gfxcapture`,
  - it leaves a capture running, to see what it does when the desktop goes away.

  Back on the ordinary desktop it moves the pointer once more, to see whether input of the system account arrives there too.

It listens on no network, presses no button, types nothing and keeps no picture: ffmpeg throws the pictures away, and only whether it got them is written down.

## What it showed

Run twice on 2026-12-06, on Windows 11 with a GeForce RTX 3090 and ffmpeg 9.0.2. The first run had a UAC prompt, the second a UAC prompt and the lock screen.

- The system account, started by a scheduled task outside every session, put a process into the session of the user.
- With a UAC prompt up, and on the lock screen, the input desktop was `Winlogon`, and a thread attached itself to it.
- The pointer moved on both, and on the ordinary desktop as well. It went 31 to 51 pixels for the 40 units sent, because Windows applies the speed and acceleration of the pointer.
- `ddagrab` captured the secure desktop as fast as the ordinary one: 30 pictures in 1378 ms, against 1387 ms.
- `ddagrab` with `dup_frames=0` and NVENC gave an FLV stream on both: 5 pictures and 17 kB in eight seconds of a UAC prompt, 11 pictures and 30 kB in three seconds of the lock screen.
- The second monitor was captured on both, in its own size.
- When the prompt was answered, ffmpeg ended by itself 151 ms after the input had left the desktop, with exit code 0. One capture reported `AcquireNextFrame failed: 887a0026`, which is the error for lost access.
- `gfxcapture` failed for the system account everywhere, on the ordinary desktop too: `Failed to setup graphics capture for monitor (0x80070424)`, the error for a service that does not exist. So it is the account that it fails on.
- Once the input desktop was `Winlogon` for two seconds only. The captures started in that time ended with `Desktop duplication access denied`. A desktop that is coming or going can refuse a capture, and the capture has to be tried again.
- The connections of a headset to the receiver stayed open through the prompt and through a minute of the lock screen. Its image stood still for that time.

## Running it

Build it with `cargo build --release` in this directory.

The test shows two UAC prompts, and neither can be answered from a phone or a headset, so it needs someone who sees them:

1. From a PowerShell started as administrator, run `run-probe.ps1 -Ffmpeg FFMPEG -Seconds 180`, where `FFMPEG` is the full path of ffmpeg. That is the first prompt. The script registers a scheduled task that runs `secure-desktop-probe.exe launch LOG FFMPEG 180` as `SYSTEM`, starts it, and removes it when the time is over.
2. Within the three minutes that follow, make Windows show a UAC prompt, for example by starting any program as administrator. Leave the prompt on the screen for about twenty seconds, then answer it either way.
3. To try the lock screen as well, lock the PC, wait twenty seconds and unlock it.

## Reading the log

Every line starts with the time in milliseconds since the Unix epoch.

| Line | Meaning |
|---|---|
| `launch started watch pid=… in session=…` | The system account could start a process in the session of the user |
| `input desktop: Default` / `Winlogon` | Which desktop takes the input. `Winlogon` is the secure one |
| `round N input on Winlogon: … verdict=moved` | The process reached that desktop, and input sent from there arrived |
| `roundN.ddagrab-nvenc: …` and `… progress: pictures=… bytes=…` | What Desktop Duplication and NVENC gave there. On a still screen ffmpeg does not end by itself and is stopped |
| `roundN.ddagrab-second: … ffmpeg said: Stream … 1680x1050` | The second monitor was captured, in that size |
| `roundN.gfxcapture: …` | What the capture of the receiver does there |
| `roundN.ddagrab-long: ended by itself …` | What a capture did when the desktop went away |
| `default.…` | The same captures on the ordinary desktop, before anything else |
| `… FAILED …` | A step that did not start, with the error code of Windows |

What ffmpeg wrote about a capture is in a file next to the log, named after the round and the capture. The first run wrote its lines in an older form.
