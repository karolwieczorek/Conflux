# Versioning

A version is written `vX.Y.Z`.

| Part | Name | Grows |
|---|---|---|
| `Z` | Minor | With practically every change |
| `Y` | Major | When a whole large stage or task is done, and with every change after which an older app and an older receiver no longer work together |
| `X` | Big release | With a big release. The step from 0 to 1 means that everything the project set out to do is done |

When `Y` grows, `Z` starts again at 0. When `X` grows, `Y` and `Z` do.

The `v` is part of the name of a version wherever it is written for people, and of its tag once versions are tagged in git, as is the custom there. Build files hold the number without it.

## The app and the receiver

`X` and `Y` belong to the whole project. The app and the receiver always carry the same ones and move to a new `Y` together, also when only one of them changed.

`Z` is counted by each of them separately, because they change at different times. It tells whether a copy is the latest one: a receiver that was copied to another PC is out of date when the `Z` of the receiver has grown since, and not when only the app changed.

Two rules follow:

- An app and a receiver with the same `X.Y` work together.
- With different `X.Y` they may not. The older one is to be updated.

The protocols keep version numbers of their own, which the two sides compare when they connect. They are described in [input-protocol.md](input-protocol.md) and [image-protocol.md](image-protocol.md). A new protocol version is a change after which the older side no longer works, so it always comes with a new `Y`.

## Where the version is kept

- **The Android app:** `versionName` in `android/app/build.gradle.kts`. `versionCode` next to it is a number Android needs to tell a newer build from an older one. It grows by one with every version and means nothing else.
- **The Quest client:** `versionName` and `versionCode` in `android/quest/build.gradle.kts`. It counts a `Z` of its own, like the app and the receiver, and started at v0.1.0.
- **The receiver:** `version` in `receiver/Cargo.toml`.

## Where the version is shown

- **The Android app** shows its version in the status of the controls and at the end of the connections panel, and sends it in the `SESSION` line of its logs.
- **The Quest client** shows its version at the top of its control panel and sends it in the `SESSION` line of its logs, which also carries `client=quest`.
- **The receiver** shows its version in the title of its window and writes it as the first line of every log file.
- **The app shows the version of every receiver it is connected to**, next to the PC. It asks the receiver for it, as described in [info-protocol.md](info-protocol.md), and says so when the receiver's `X.Y` differs from its own.

## Versions before this scheme

The scheme starts with v0.1.0 for both the app and the receiver.

Before it the app had two-part versions, from 0.1 to 0.9, and the receiver stayed at 0.1.0 throughout. The app that was 0.9 is v0.1.0. Documents written before the change, such as the [stage 1 results](stage-1-results.md), name the versions as they were then.
