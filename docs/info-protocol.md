# Info protocol

How a remote asks a node what it is. It shows the answer next to every PC it is connected to, so that an old copy of the node on another PC can be told from a current one. The versions themselves are explained in [versioning.md](versioning.md).

## Transport

The question has its own short TCP connection, opened by the phone to the same port as everything else, 47800 by default. It starts with the bytes `CFXQ`.

It is a connection of its own, and not a message on the input connection, so that asking does not change the [input protocol](input-protocol.md). An app that asks and a node that does not know the question still work together.

Since v0.2.0 the connection runs inside TLS and opens with the two lines of the [pairing protocol](pairing-protocol.md), and only a paired device gets an answer. The line of the node there already names its version, so that an app can say that a node is too old or too new before it is paired with it.

## Messages

After `CFXQ` the phone sends one byte with the version of the question, currently `1`.

The node answers with one line of UTF-8 text that ends in `\n`, and closes the connection. The line holds `key=value` pairs separated by spaces:

```
receiver=0.1.2 input=2 image=2 audio=1
```

| Key | Meaning |
|---|---|
| `receiver` | The version of the node, without the `v`. The key is the [former name](versioning.md#former-names) of the node |
| `input` | The version of the input protocol it speaks |
| `image` | The version of the image protocol it speaks |
| `audio` | The version of the [audio protocol](audio-protocol.md) it speaks. A node from before v0.1.2 does not name it, and sends no sound. Nor does the node for Android |

## Rules for the node

- Answer every version of the question with this line. A later question may ask for more, but must still be content with it.
- Add new keys at will, and never change the meaning of a key.

## Rules for the phone

- Ask after the input connection to a PC is made, and again after every reconnect, because the node may have been replaced in between.
- Skip keys it does not know.
- Treat no answer within two seconds as a node that does not say its version, and go on. Nodes before v0.1.1 take the connection for a log connection and never answer.
