# Audio protocol

How the Windows receiver sends the sound of the PC to a client. The image going the same way is described in [image-protocol.md](image-protocol.md), and the input going the other way in [input-protocol.md](input-protocol.md).

The protocol came with receiver v0.1.2 and Quest client v0.1.2, and was first heard in the headset on 2026-11-25.

## Transport

The sound has its own TCP connection, opened by the client to the same port as everything else, 47800 by default. A sound connection starts with the bytes `CFXA`.

The connection exists only while the client plays the sound. The receiver starts capturing when it is opened and stops when it ends, so a client that plays no sound costs the PC nothing.

Since v0.2.0 the connection runs inside TLS and opens with the two lines of the [pairing protocol](pairing-protocol.md). `CFXA` and everything described here follow those lines.

A receiver from before v0.1.2 does not know these bytes. It takes the connection for one that sends logs and never answers it. A client therefore asks the receiver first what it speaks, as described in [info-protocol.md](info-protocol.md), and opens a sound connection only when the answer names the key `audio`.

## Messages

After `CFXA` the client sends one byte with the protocol version, currently `1`. It sends nothing else.

Everything after that goes from the receiver to the client. Numbers are little-endian. Every message starts with one byte that says what it is:

| Type | Message | Fields after the type | Meaning |
|---|---|---|---|
| `1` | Config | `sample rate: u32`, `channels: u8`, `format: u8` | What the samples are. Sent first, once |
| `2` | Samples | `length: u32`, data | Sound, in the format the config named. The length is in bytes |
| `3` | Error | `length: u16`, text | Why the sound cannot start or stopped, in UTF-8. The receiver closes the connection after it |
| `4` | Keep-alive | none | Sent when no samples were sent for half a second |

There is one format, `1`: signed 16-bit samples, the channels interleaved. The receiver always sends two channels. The sample rate is that of the playback device of the PC, 48000 on most.

The samples are not compressed. Two channels of 16 bits at 48000 samples per second are 1.5 Mbit/s, which a local network does not notice. Over a slower connection a codec such as Opus would be worth its delay; none is used so far.

## Rules for the receiver

- Send what the default playback device of Windows plays, all programs together.
- Send samples as Windows hands them over, about every ten milliseconds, each message in one piece.
- Send nothing while the PC is silent, apart from the keep-alive. Windows hands over no samples then.
- Drop samples that the network does not take in time, and never queue more than half a second of them. Sound that arrives late is worse than a gap.
- End the connection with an error when the capture ends, for example because the playback device was unplugged. The client connects again and gets the device that is the default then.
- Refuse a version it does not know with an error.

## Rules for the client

- Ask the receiver what it speaks before every connection, and do not connect when it names no `audio`.
- Play samples as they arrive and never wait: drop what the player cannot take at once, so that the delay stays bounded.
- Expect gaps. When sound starts after a silence, put a short silence in front of it, so that one late packet does not break it up.
- Close the connection when nothing arrives for three seconds, then connect again.

## How the receiver captures

The receiver takes the sound with WASAPI loopback, through the crate `cpal`: an input stream opened on the default playback device hands over what that device plays. Windows mixes in floating point as a rule; the receiver turns the samples into 16 bits. Of a device with more than two channels it sends the first two, front left and front right, and one channel it sends on both sides.

The sound goes on playing on the PC. Loopback takes a copy and does not silence the device.

## Measured

On the PC of the first tests, with the playback device "Headphones (Realtek USB2.0 Audio)" at 48000 Hz, the capture alone, without a network:

- While a program played silence, Windows handed over 100 packets a second of 1920 bytes each, which is ten milliseconds of sound per packet.
- While nothing played, it handed over nothing.

Between that PC and a Quest 3 over Wi-Fi, on 2026-11-25, with receiver v0.1.2 and Quest client v0.1.2:

- While the PC played, the client received 1536 kbit/s, five seconds of sound in every five seconds, and dropped none of it.
- The player held 46 ms of sound, a little more than the 40 ms of silence put in front when the sound started, and it started once.
- The player did not run empty while sound played. While the PC is silent it is empty all the time, and Android counts that as underruns, about fifty a second, so that count says something only between two reports with sound.
- The user heard the sound and said that it works.

Not measured: how far the sound lags behind the picture, and the same over a connection through Tailscale.
