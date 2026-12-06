# Pairing protocol

How a connection between an app and a receiver is protected, and how a device is paired with a receiver. This is stage 9 of [ROADMAP.md](../ROADMAP.md). It came with v0.2.0 of the receiver, the phone app and the Quest client.

Every connection of the other protocols runs inside what is described here: [input](input-protocol.md), [image](image-protocol.md), [sound](audio-protocol.md), [info](info-protocol.md) and the logs.

No cryptography was written for this. TLS is that of rustls in the receiver and that of Android in the apps. The hash, the HMAC and the random numbers come from the same libraries. What is our own is what the proof of pairing is computed over, and it is written down below so that it can be checked.

## Transport

A connection is TCP to the one port of the receiver, 47800 by default, and TLS 1.3 on top of it. Older versions of TLS are refused by both sides.

Both sides show a certificate, and no authority vouches for either. The receiver makes its key and a certificate signed with that key on its first start. An app makes its own on its first start and keeps the key in the key store of Android, which does not give it out. Both keys are ECDSA keys on the curve P-256.

A side is known by its certificate. Wherever this document speaks of the fingerprint of a side, it is the SHA-256 of that certificate as it was sent, in DER.

Neither side checks a chain of certificates, since there is none. What TLS does check is that each side holds the key of the certificate it shows. Which certificates are welcome is decided after the handshake: by the receiver from its list of paired devices, and by the app from the receivers it is paired with.

Every connection does a whole handshake. The receiver hands out nothing to resume a session with, so both certificates are shown every time.

The receiver prefers the key exchange X25519 with ML-KEM-768, which also holds against a quantum computer, and falls back to X25519 and the usual curves. Which one a connection got is in its opening line.

## The opening lines

After the handshake the app sends one line of text and the receiver answers with one. Both are UTF-8, end in `\n`, hold `key=value` pairs separated by spaces, and are at most 256 bytes long. A side skips keys it does not know.

The app sends:

```
app=0.2.0 client=quest
```

| Key | Meaning |
|---|---|
| `app` | The version of the app, without the `v` |
| `client` | `phone` or `quest` |

The receiver answers a device that is paired:

```
receiver=0.2.0 paired=1 ends=1797000000 kx=X25519MLKEM768
```

and one that is not:

```
receiver=0.2.0 paired=0 reason=unknown pairing=closed
```

| Key | Meaning |
|---|---|
| `receiver` | The version of the receiver, without the `v` |
| `paired` | `1` when the device may go on, `0` when it may not |
| `ends` | When the pairing ends, in seconds since the Unix epoch |
| `kx` | The key exchange of this connection |
| `reason` | `unknown` for a device the receiver does not know, `ended` for one whose week is over |
| `pairing` | `open` while the pairing window of the receiver is open, `closed` otherwise |

After its line a paired device sends the four bytes that say what the connection is, as before v0.2.0, and the connection goes on as its own protocol describes:

| First bytes | Connection |
|---|---|
| `CFXI` | Input |
| `CFXV` | Image |
| `CFXA` | Sound |
| `CFXQ` | The question for the version of the receiver |
| `CFXP` | Pairing |
| anything else | Logs, which start with a line of text |

A device that is not paired may open one kind only, `CFXP`. The receiver closes every other connection of such a device without an answer. The app does not have to wait for the answer of the receiver before it sends its four bytes.

An app does not go on, whatever the receiver answers, when the certificate of the receiver is not one it is paired with. A receiver that says yes to everybody is of no use to an attacker that way.

## Pairing

The receiver pairs only while its pairing window is open. Opening the window makes a code, and closing it throws the code away. The window closes by itself after five minutes.

A code has 12 characters out of these 32: `23456789ABCDEFGHJKLMNPQRSTUVWXYZ`. They are the digits and the capital letters without `0`, `O`, `1` and `I`. The receiver takes them from the random numbers of the system. It shows the code in three groups of four with dashes between them. The app turns small letters into capital ones and drops everything that is not one of the 32 characters before it uses the code.

After `CFXP` the app sends:

| Field | Type | Meaning |
|---|---|---|
| Length | `u8` | Length of the name in bytes |
| Name | UTF-8 | What the device calls itself, its model and the kind of app, such as `Quest 3, Quest client` |
| Proof | 32 bytes | The proof of the app, described below |

The receiver answers with one byte and what belongs to it, and closes the connection:

| First byte | Name | Followed by | Meaning |
|---|---|---|---|
| `0` | Paired | `proof: 32 bytes`, `ends: u64` | The device is paired. The proof is that of the receiver, and `ends` is when the pairing ends, in seconds since the Unix epoch, little-endian |
| `1` | Wrong code | `tries left: u8` | The proof was not made with the code of the window |
| `2` | Not open | nothing | The pairing window is closed |
| `3` | Stopped | nothing | The code had three wrong tries and pairs nothing any more |

### The proof

Each side proves that it knows the code without sending it. A proof is an HMAC-SHA-256. Its key is the 12 characters of the code as ASCII bytes. It is computed over these bytes, one after the other:

| Bytes | Content |
|---|---|
| 21 | The text `Conflux pairing proof` |
| 1 | `0` |
| 3 or 8 | The role of the side that proves: `app` or `receiver` |
| 1 | `0` |
| 32 | The fingerprint of the app |
| 32 | The fingerprint of the receiver |

The app sends its proof first. The receiver sends its own only after the proof of the app held, so that a device that does not know the code learns nothing to try codes against. Both sides compare a proof in a way that takes the same time whatever the proof is.

The fingerprints are those of the certificates of this very connection. A device that puts itself between the two shows each side a certificate of its own, so a proof it receives from one side was made for other fingerprints than the other side expects, and passing it on pairs nothing. The two roles keep the proof of one side from being sent back as the proof of the other.

For the code `ABCDEFGH2345`, an app fingerprint of the bytes 0 to 31 and a receiver fingerprint of the bytes 32 to 63, the proof of the app is `5539ca8396dc57a6fcf771778a35c81edac68ad6cb8bcb4800054ea667720732` and that of the receiver `a11d6788be278922c0d21a2fc04064151714bbcb77e0dc1a03391989064ccd5b`. The tests of both sides hold these numbers.

## Rules for the receiver

- Let in only a device whose certificate is on the list of paired devices and whose week is not over. Tell every other device so in the opening line and take nothing from it but a try to pair.
- Pair only while the pairing window is open, and make a new code with every opening.
- Count a wrong try when a proof arrives that does not hold. A connection that ends before it sent a proof is not a try. Count the tries for the code, and not for each device.
- After three wrong tries pair nothing with that code, also not with the right proof. Say so in the window, with the address of the last wrong try, and wait for the user to make a new code.
- End a pairing a week after it was made, counted from the moment of pairing and not from the last connection. Close the open connections of the device at that moment.
- Start a new week when a device that is paired pairs again.
- Close the open connections of a device at once when the user removes it from the list.
- Use nothing that still arrives over a connection after it was closed that way, and send nothing over it. On Windows a thread that waits for a connection can be handed what arrives after the connection was shut down under it, so every thread looks at a mark of its connection before it uses what it read.
- Say in the window and in the log when a connection is refused, and why. Write the same refusal from the same address to the log once a minute at most.
- Never write a code or a key to a log.

## Rules for the app

- Keep its key in the key store of Android and never give it out.
- Remember the fingerprint of every receiver it paired with, and when that pairing ends.
- Send nothing but a try to pair to a receiver whose fingerprint it does not hold, and treat a receiver that shows another certificate than before as one it is not paired with. The fingerprint it held is replaced when the new pairing succeeds.
- Check the proof of the receiver before it takes a pairing for made. When the receiver sends none or a wrong one, say that the receiver did not prove that it knows the code. With the code typed correctly that is the sign of a device in between.
- Say when a pairing ends within a day.
- Never write a code or a key to a log.

## What it holds against

- **Someone who listens** sees only TLS: no key that was pressed, no picture, no sound, no code and no proof.
- **Someone who connects** without being paired gets the opening line and nothing more. Guessing the code by pairing takes one connection for each try, three tries stop a code, and there are about 10^18 codes.
- **A device in between at the moment of pairing** gets one proof from the app and can try codes against it on its own computer, without the receiver noticing. One strong graphics card would need about two years for that, which is an estimate and not a measurement. A code is good for five minutes at most, so the device would need about two hundred thousand such cards. The protection here is the cost, and not an impossibility.

The code is not stretched, that is, not put through a slow function before the proof. A short code checked with a password-authenticated key exchange would close the last point altogether. Why it was not taken for now is in stage 9 of the roadmap.

It does not hold against someone who already controls the PC, the phone or the headset. The receiver keeps its key in a file of the user, and whoever reads the files of that user has the PC anyway.

## What was tried

- The receiver against a client written with the same TLS library, in its own tests: the handshake with both certificates, the opening lines, pairing, wrong tries, a removed device and the end of a week.
- The proofs of both sides against numbers computed with a third implementation.

Not tried yet on a device: the handshake between the TLS of Android and the receiver, the key of an app in the key store of Android as the key of a TLS client, and which key exchange Android 14 and 15 get.
