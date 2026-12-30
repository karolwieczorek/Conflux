# Names and versions

## Names

A program is named after what it does, and then after the platform it runs on:

| Name | What it does | Platform |
|---|---|---|
| **Conflux Node Windows** | Sends the screen and the sound of its computer and takes the input for it | Windows |
| **Conflux Node Android** | Sends the screen of its phone and takes the input for it | Android phones |
| **Conflux Remote Android** | Shows the screens of nodes and sends them input | Android phones |
| **Conflux Remote Horizon OS** | The same | Horizon OS, on the Quest 3 |

A program for a new platform gets the name of what it does and that of the platform, for example Conflux Node Ubuntu, and never a name of its own. On the device itself the platform is plain to see, so a window or an icon says only Conflux Node or Conflux Remote.

Folders and files follow the same order: `remote/horizon-os`, `node/android`, or `conflux-node-windows-v0.2.3.exe` for a copy that is passed on.

## Versions

A version is written `vX.Y.Z`.

| Part | Name | Grows |
|---|---|---|
| `Z` | Minor | With practically every change |
| `Y` | Major | When a whole large stage or task is done, and with every change after which an older remote and an older node no longer work together |
| `X` | Big release | With a big release. The step from 0 to 1 means that everything the project set out to do is done |

When `Y` grows, `Z` starts again at 0. When `X` grows, `Y` and `Z` do.

The `v` is part of the name of a version wherever it is written for people, and of its tag in git, as is the custom there. Build files hold the number without it.

## The remotes and the nodes

All remotes have one version, whatever their platform, and all nodes have one. A new version of the remotes is a new version of each of them, also of one in which nothing changed.

`X` and `Y` belong to the whole project. The remotes and the nodes always carry the same ones and move to a new `Y` together, also when only one side changed.

`Z` is counted by the two sides separately, because they change at different times. It tells whether a copy is the latest one: a node that was copied to another PC is out of date when the `Z` of the nodes has grown since, and not when only the remotes changed.

Two rules follow:

- A remote and a node with the same `X.Y` work together.
- With different `X.Y` they may not. The older one is to be updated.

The protocols keep version numbers of their own, which the two sides compare when they connect. They are described in [input-protocol.md](input-protocol.md) and [image-protocol.md](image-protocol.md). A new protocol version is a change after which the older side no longer works, so it always comes with a new `Y`.

## Where the version is kept

- **The remotes:** `conflux.remote.version` in `remote/gradle.properties`. `conflux.remote.versionCode` next to it is a number Android needs to tell a newer build from an older one. It grows by one with every version and means nothing else.
- **The nodes:** `version` in `node/Cargo.toml`, also for the node for Android, whose build reads it there. The number Android tells a newer build by is made from the version: 0.2.4 is 2004.

## Tags and releases

A version is released by pushing its tag. There is one tag for the nodes and one for the remotes, and none for a single platform:

| Tag | Files of the release |
|---|---|
| `node-v0.2.5` | `conflux-node-windows-v0.2.5.exe` and `conflux-node-android-v0.2.5.apk` |
| `remote-v0.2.8` | `conflux-remote-android-v0.2.8.apk` and `conflux-remote-horizon-os-v0.2.8.apk` |

GitHub then runs the tests, builds the files and publishes the release. Nobody is asked before it is public. The tag has to name the version the build file holds, or nothing is built. The workflows are `release-node.yml` and `release-remote.yml` in `.github/workflows`.

Android takes an APK as an update only when it is signed with the same key as the installed app. Both workflows take that key from the secret `ANDROID_DEBUG_KEYSTORE` of the repository, which holds the file `debug.keystore` in Base64, and publishes nothing when an APK is signed with another one.

## Where the version is shown

- **Remote Android** shows its version in the status of the controls and at the end of the connections panel, and sends it in the `SESSION` line of its logs.
- **Remote Horizon OS** shows its version at the top of its control panel and sends it in the `SESSION` line of its logs, which also carries `client=quest`.
- **The node for Windows** shows its version in the title of its window and writes it as the first line of every log file.
- **The node for Android** shows its version at the top of its screen and writes it in the `SESSION` line of its log.
- **A remote shows the version of every node it is connected to**, next to the PC. It asks the node for it, as described in [info-protocol.md](info-protocol.md), and says so when the node's `X.Y` differs from its own.

## Versions before this scheme

The scheme starts with v0.1.0 for both Remote Android, the only app then, and the node.

Before it the app had two-part versions, from 0.1 to 0.9, and the node stayed at 0.1.0 throughout. The app that was 0.9 is v0.1.0. Documents written before the change, such as the [stage 1 results](stage-1-results.md), name the versions as they were then.

Up to v0.2.4 of Remote Android and v0.2.7 of Remote Horizon OS each remote counted a `Z` of its own. v0.2.8 is the first version they share.

## Former names

| Now | Before |
|---|---|
| Conflux Node Windows, in `node` | Conflux Receiver up to v0.2.2, in `receiver` |
| Conflux Remote Android, in `remote/android` | Conflux Mouse Probe up to v0.2.3, in `android/app` |
| Conflux Remote Horizon OS, in `remote/horizon-os` | Conflux Quest up to v0.2.6, in `android/quest` |

The new names change no protocol, so versions from before and after work together as the rules above say. The old names stay where a new one would break something:

- **On the wire:** the key `receiver` in the answers of the node, the role `receiver` in the [proof of pairing](pairing-protocol.md), and `client=quest`. The logs of Remote Horizon OS keep the tag `QUEST` with it.
- **In stored data:** the files `receiver-key.der` and `receiver-certificate.der` of the node, and the preferences `paired_receivers`, `probe` and `quest` of the remotes. They hold the pairings and the settings.
- **In the ids and packages of the remotes,** `hypnagogia.conflux.mouseprobe` and `hypnagogia.conflux.quest`. With another id Android would take a remote for another app.

Results of tests and probes from before the change keep the names they were written with.
