# Conflux

[![CI](https://github.com/karolwieczorek/Conflux/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/karolwieczorek/Conflux/actions/workflows/ci.yml?query=branch%3Amain)
[![Node release](https://img.shields.io/github/v/release/karolwieczorek/Conflux?filter=node-v*&label=release)](https://github.com/karolwieczorek/Conflux/releases?q=node&expanded=true)
[![Remote release](https://img.shields.io/github/v/release/karolwieczorek/Conflux?filter=remote-v*&label=release)](https://github.com/karolwieczorek/Conflux/releases?q=remote&expanded=true)
![Platforms](https://img.shields.io/badge/platforms-Windows%20%7C%20Android%20%7C%20Horizon%20OS-lightgrey)
[![License](https://img.shields.io/badge/license-PolyForm%20Strict%201.0.0-blue)](LICENSE.md)

Conflux is a VR work environment that brings several computers together in one space. The name refers to several streams merging into one.

Conflux has two parts. **Conflux Node** runs on every computer, today on Windows, and on an Android phone that is to be operated like one. **Conflux Remote** is the side you sit at: it shows the screens of the nodes and sends them your mouse and keyboard. There is a remote for Horizon OS, the system of the Quest 3, and one for Android phones. Remote Android is where input and image were first built and measured, and it is useful by itself as a remote for a PC.

## Target work environment

Conflux is meant for working in a Quest 3 headset with a physical keyboard and mouse. The computers can be anywhere.

The monitors of several computers are visible in the VR space at the same time:

- **The active PC** receives mouse and keyboard input and delivers an image smooth enough to work with.
- **Passive PCs** stay visible as previews with a lower refresh rate and optionally a lower resolution. Their connections are still monitored, independently of how often the image is sent.
- **Quick role switching** shows the monitors of the chosen computer in the main work area and redirects the mouse and keyboard to it. The previously active PC becomes a preview.

The main work area has a fixed position in space. When the active PC changes, you can keep looking at the same place. A handle below the window, modelled on the Quest interface, lets you reposition the screens. Previews of the other computers can be placed around the space, and the way screens are anchored can be a setting.

## The phone as a remote

Remote Android connects a phone to one Windows PC. It has two parts that work independently of each other:

- **Remote input.** A physical mouse and keyboard connected to the phone control the PC. This works today.
- **Remote image.** The app shows the screen of the PC. This works today too.

Used together they make the phone a remote desktop. Input alone makes it a bridge for a mouse and keyboard, for example while the image is watched in the headset through another program. Image alone makes it a second view of the PC.

## Project base and inspirations

Remote Horizon OS is built with Meta Spatial SDK. Each monitor of a PC is a panel in space, fed by a video stream of that monitor.

ALVR was considered as the base of Remote Horizon OS. ALVR is made for VR: it streams frames rendered for the headset and carries the input of VR controllers. Conflux is made for desktops: it streams the image of each monitor and carries the input of a mouse and a keyboard. [ALVR repository](https://github.com/alvr-org/ALVR)

## Status and next steps

The node for Windows is in the [node](node/README.md) folder, the one for Android in [node/android](node/android/README.md), and the remotes are in the [remote](remote/README.md) folder.

- Mouse and keyboard input from the phone controls the PC, including system shortcuts. The format is described in [docs/input-protocol.md](docs/input-protocol.md), and the results of the first experiment are in [docs/stage-1-results.md](docs/stage-1-results.md).
- Remote Android shows the image of one monitor of the PC, chosen in the app. The format and the measurements behind it are in [docs/image-protocol.md](docs/image-protocol.md).
- It connects to several PCs at once, one of them in the cloud, and switches between them without closing a connection. The rest of that stage is under way.
- A first version of Remote Horizon OS, built with Meta Spatial SDK, is in [remote/horizon-os](remote/horizon-os/README.md). In the headset it shows two monitors of a PC as panels that can be moved, and sends the PC the input of a mouse and a keyboard connected to the headset.
- The node sends the sound of the PC, in the format of [docs/audio-protocol.md](docs/audio-protocol.md), and Remote Horizon OS plays it.
- A node lets in only paired devices, over TLS 1.3. This is described in [docs/pairing-protocol.md](docs/pairing-protocol.md).
- The UAC prompt and the lock screen of Windows show in the image and are answered from the headset, through a helper of the node.
- An Android phone can be a node as well. Its screen stands in the headset next to the monitors of the PCs and takes the same mouse and keyboard. It was tried with one phone so far.

The order of work and the completion criteria for each stage are described in [ROADMAP.md](ROADMAP.md).

## Security

A node lets in only the devices that were paired with it, and everything between a device and a node travels inside TLS 1.3. A device is paired by a code that the node shows on its screen, and stays paired for a week. How this works, and what it holds against and what not, is in [docs/pairing-protocol.md](docs/pairing-protocol.md).

The port of a node still does not belong on the internet. Reach a PC outside the local network through a private network such as Tailscale.

## Optional, at your own risk

- **The Windows key and system shortcuts.** Android and the headset keep the Windows key, Alt+Tab and the like for themselves. They reach the PC only while the accessibility service **Conflux key capture** is turned on in the settings of the phone or of the headset. Such a service is handed every key before the system sees it. How to turn it on is in the README of [Remote Android](remote/android/README.md#system-shortcuts) and of [Remote Horizon OS](remote/horizon-os/README.md#the-windows-key).
- **Task Manager and other programs that run as administrator.** Windows lets input reach them only from a node that was itself started as administrator. Every paired device then controls those windows too. More is in the README of the [node](node/README.md#mouse-and-keyboard-input).
- **The UAC prompt and the lock screen.** Windows shows them where only the system account reaches. A node started as administrator shows them and takes input for them once its helper is installed, which runs as the system account. Every paired device can then answer a UAC prompt, and so has the rights of an administrator on that PC. More is in the README of the [node](node/README.md#the-uac-prompt-and-the-lock-screen).
- **Operating an Android phone.** Android lets an app tap and type for the user only through an accessibility service, which is turned on by hand in the settings. With **Conflux input** on, every paired device can operate the whole phone while its node runs. More is in the README of the [node for Android](node/android/README.md#mouse-and-keyboard).

Conflux works without these four. Each makes it more complete, and each is for the user to decide.

## License

Conflux is licensed under the [PolyForm Strict License 1.0.0](LICENSE.md). The source may be read and the software used for noncommercial purposes. Distributing it and making changes to it are not allowed.
