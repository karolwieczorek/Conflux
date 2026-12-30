# Image protocol

How a node sends the image of one monitor to a remote, which is stage 4 of [ROADMAP.md](../ROADMAP.md) for Windows and stage 10 for Android. The input going the other way is described in [input-protocol.md](input-protocol.md).

## Transport

The image has its own TCP connection, opened by the phone to the same port as input and logs, 47800 by default. An image connection starts with the bytes `CFXV`.

The connection exists only while the app shows the image. The node starts capturing and encoding when it is opened and stops when it ends, so using the app for input alone costs the PC nothing.

Since v0.2.0 the connection runs inside TLS and opens with the two lines of the [pairing protocol](pairing-protocol.md). `CFXV` and everything described here follow those lines.

## Messages

After `CFXV` the phone sends the protocol version, currently `2`, and what it asks for. Numbers are little-endian. Version 2 added the list of monitors.

| Field | Type | Meaning |
|---|---|---|
| Version | `u8` | `2` |
| Monitor | `u8` | Index of the monitor in the list the node sends |
| Frame rate | `u8` | Highest number of pictures per second, `0` for the default of 60 |
| Bit rate | `u32` | Highest bit rate in kbit/s, `0` for the default of 12000 |

Everything after that comes from the node. Each message is one type byte followed by its payload.

| Type | Name | Payload | Meaning |
|---|---|---|---|
| `1` | Config | `codec: u8`, `length: u32`, data | The parameter sets of the stream. Sent before the first picture |
| `2` | Picture | `flags: u8`, `timestamp: u32`, `length: u32`, data | One encoded picture. Bit 0 of the flags marks a keyframe. The timestamp is in milliseconds since the stream started |
| `3` | Error | `length: u16`, text | Why the stream cannot start or stopped, in UTF-8. The node closes the connection after it |
| `4` | Keep-alive | none | Sent when no picture was sent for half a second |
| `5` | Monitors | `count: u8`, `shown: u8`, then per monitor `width: u16`, `height: u16`, `flags: u8` | The monitors of the PC and the index of the one being sent. Bit 0 of the flags marks the primary monitor. Sent first, before the config, and again before a later config when a size in it changed |

The only codec so far is `1`, H.264. Parameter sets and pictures are Annex B byte streams, in which every NAL unit starts with `00 00 00 01`.

To show another monitor the phone closes the connection and opens a new one with the other index. When the index asked for does not exist, for example because a monitor was unplugged, the node sends the first monitor and says so in `shown`.

A connection can carry more than one stream, one after the other. Each starts with a config and a keyframe, and its timestamps start at zero again. The node starts a new stream when the input of Windows goes to the secure desktop, where the UAC prompt and the password screen are, and when it comes back, because it captures the two in different ways. The monitor and the size of the picture stay the same then. The node for Android starts a new stream when the phone is turned, and the picture then has another size, which the remote learns from the stream itself.

## Rules for the node

- Send a picture only when the screen changes. A still screen produces keep-alives instead.
- Send no B-frames, which would delay the picture.
- When pictures pile up because the network is slow, drop them up to the next keyframe. A late picture is worth less than a current one.
- Stop capturing and encoding as soon as the connection ends.

## Rules for the phone

- Feed the parameter sets to the decoder before the first picture.
- Start a new decoder when a config arrives in the middle of a connection. The pictures after it do not refer to those before it.
- Show each picture as soon as it is decoded.
- After a picture had to be skipped, skip the following ones up to the next keyframe, because they refer to the skipped one.
- Close the connection when nothing arrives for three seconds, then connect again.

## How the image is produced

The node runs ffmpeg, which captures the monitor together with the mouse cursor, encodes it on the graphics card and writes the result to a pipe. The node turns that into the messages above. ffmpeg has to be installed on the PC and be in `PATH`.

ffmpeg writes the stream as FLV, because FLV states the size of every picture. A raw H.264 stream shows where a picture ends only when the next one starts, which would cost a picture of delay, and on a still screen much more.

These choices were measured on a PC with a GeForce RTX 3090, capturing 1920×1080 at up to 60 pictures per second:

| Choice | Measured | Decision |
|---|---|---|
| Capture with `ddagrab` (Desktop Duplication) | Repeats pictures of a still screen in bursts: gaps of up to 110 ms between pictures, 42 gaps over 25 ms in five seconds | Not used |
| Capture with `ddagrab` and `dup_frames=0` | Sends pictures only on change: 5 pictures in four seconds of a still screen, against 238 without the option. It hands a picture on only when the screen changes again: after a change on a quiet screen the next picture left ffmpeg 140 to 828 ms later, 734 ms in the median of four | Used for the secure desktop only |
| Capture with `gfxcapture` (Windows Graphics Capture) | Sends pictures only on change. With an animation on screen the median gap was 16.6 ms and four gaps exceeded 25 ms in five seconds | Used |
| NVENC with a constant bit rate | 10.9 Mbit/s whatever is on screen | Not used |
| NVENC with a quality target, capped by the bit rate asked for | 3.6 Mbit/s for the same animation, and close to nothing for a still screen | Used |

A quality target also suits a still screen better. With a constant bit rate the first picture after a large change is coarse and later pictures sharpen it, but a still screen gets no later pictures.

Other encoders than NVENC can be chosen when starting the node. They get the captured pictures copied to main memory, which was checked with the Media Foundation encoder.

## The image on Android

The node for Android captures the screen with MediaProjection, after the user allowed it on the phone, and encodes it with the H.264 encoder of the phone. A phone has one screen, so its list of monitors has one entry, whichever monitor a remote asks for.

- **One approval, one virtual display.** Android gives one virtual display for each approval. The node keeps it until the session ends and gives it a surface only while a remote watches, so that connections come and go without another approval. Nothing is captured and encoded in between.
- **One encoder for all remotes.** When a second remote starts to watch, every remote gets a new stream. The stream has the highest frame rate and the highest bit rate that any of them asked for.
- **A screen at rest** is encoded up to about ten times more within a second and then no longer. The repeats sharpen the last picture, and they bring it also when the limit of the frame rate had left it out.
- **The phone stays awake** while a remote watches, with its screen dim, because on newer versions of Android the capture ends when it locks. On the phone of the tests below it did not: with the screen turned off and on again the image came back on the same approval.
- **An error message** says that the capture was not allowed, that it ended, or that the screen is off. The remote asks again after a second and gets the image as soon as there is one.
- **Apps that forbid screenshots**, such as those of banks, are black in the image.

Measured on 2026-12-30 with node v0.2.4 on a Xiaomi 23049PCD8G with Android 15, shown at 1080×2400 by a Quest 3 over Wi-Fi, over the first three and a half minutes and in steps of five seconds:

- The first picture left the encoder, `c2.qti.avc.encoder`, 0.2 seconds after it was started.
- Up to 54 pictures per second and 8.2 Mbit/s while the screen moved, and 0.1 Mbit/s and less while it was nearly still.
- The encoder handed a picture on 14 to 27 ms after the screen had drawn it, in the median of each step, and 119 ms after at most.
- Neither the node nor the decoder of the headset dropped a picture.
- When the phone was turned, later that day with v0.2.5, the first picture of the new stream left the encoder 0.3 to 0.4 seconds after the turn, and 0.8 seconds after the first of eight.

## The secure desktop

The UAC prompt and the password screen of a locked PC are on a desktop that only the system account reaches. Windows Graphics Capture does not work for that account, on any desktop: ffmpeg fails with the error for a service that does not exist. Desktop Duplication does. So while the input is on that desktop, the pictures come from a second ffmpeg with `ddagrab` and `dup_frames=0`, which a helper of the node starts there as the system account, with the same encoder and settings. The helper is described in the [README of the node](../node/README.md#the-uac-prompt-and-the-lock-screen).

On a PC with a GeForce RTX 3090, measured in the log of the node and of a Quest 3 on 2026-12-06:

- The node changed the capture 0.02 to 0.2 seconds after the helper named the new desktop.
- The headset had its new decoder 0.5 to 0.8 seconds after the input went to the secure desktop, and 0.5 to 0.6 seconds after it came back.
- No connection was closed around a change, on two monitors, in seven changes each way over two tests.

## First test on the phone

On a Xiaomi 23049PCD8G with Android 15, over Wi-Fi, showing the 1920×1080 primary monitor:

- The hardware decoder of the phone, `c2.qti.avc.decoder`, decoded the stream and skipped no picture.
- The stream ran without interruption, alongside the input and log connections.
- The app received between 3 and 52 pictures per second depending on how much changed on screen, 30 in the median.
- The bit rate was 1.4 Mbit/s in the median and 2.5 Mbit/s at most, far below the cap of 12 Mbit/s, so the cap never limited the quality.
- The round trip of the input pings stayed at about 6 ms, as without the image.
- The user judged the image legible and smooth.

## Not measured yet

- The delay from a change on the PC to its appearance on the phone, as a number.
- Behaviour on a weak Wi-Fi connection, where TCP may delay pictures after a lost packet.
