# Conflux

Conflux is a VR work environment that brings several computers together in one space. The name refers to several streams merging into one.

The way there leads through an Android phone. The phone and one Windows PC are enough to build and measure input and image, and what works on the phone then moves to the headset. Along the way the phone app is useful by itself, as a remote for the PC.

## Target work environment

The user works in a Quest 3 headset with a keyboard and mouse. The computers can be in another room.

The monitors of several computers are visible in the VR space at the same time:

- **The active PC** receives mouse and keyboard input and delivers an image smooth enough to work with.
- **Passive PCs** stay visible as previews with a lower refresh rate and optionally a lower resolution. Their connections are still monitored, independently of how often the image is sent.
- **Quick role switching** shows the monitors of the chosen computer in the main work area and redirects the mouse and keyboard to it. The previously active PC becomes a preview.

As a starting point for testing we assume about 30–60 FPS for the desktop stream of the active PC and about 1 FPS for preview streams.

The main work area has a fixed position in space. When the active PC changes, the user can keep looking at the same place. A handle below the window, modelled on the Quest interface, lets the user reposition the screens. Previews of the other computers can be placed around the space, and the way screens are anchored can be a setting.

## The phone as a remote

The Android app connects a phone to one Windows PC. It has two parts that work independently of each other:

- **Remote input.** A physical mouse and keyboard connected to the phone control the PC. This works today.
- **Remote image.** The app shows the screen of the PC. This works today too.

Used together they make the phone a remote desktop. Input alone makes it a bridge for a mouse and keyboard, for example while the image is watched in the headset through another program. Image alone makes it a second view of the PC.

The same two parts are what the headset needs, so each is built and measured on the phone first. Connecting to several PCs and switching between them is built on the phone first as well.

## Project base and inspirations

ALVR is the candidate base for the Quest client. Whether it becomes the base or a source of parts is decided when the image is compared in the headset. [ALVR repository](https://github.com/alvr-org/ALVR)

Desktop+ is used for testing and as a source of inspiration. An earlier attempt with ALVR, SteamVR and Desktop+ displayed the monitors in VR, but the mouse and keyboard connected to the Quest did not control the desktop. [Desktop+ repository](https://github.com/elvissteinjr/DesktopPlus)

The project grew out of the need to replace Virtual Desktop, which suffered from disconnections, and to add our own features to an open solution.

## Status and next steps

The Android app is in the [android](android/README.md) folder and the Windows side in the [receiver](receiver/README.md) folder.

- Mouse and keyboard input from the phone controls the PC, including system shortcuts. The format is described in [docs/input-protocol.md](docs/input-protocol.md), and the results of the first experiment are in [docs/stage-1-results.md](docs/stage-1-results.md).
- The app shows the image of one monitor of the PC, chosen in the app. The format and the measurements behind it are in [docs/image-protocol.md](docs/image-protocol.md).
- The app connects to several PCs at once, one of them in the cloud, and switches between them without closing a connection. The rest of that stage is under way.
- A first client for the Quest 3, built with Meta Spatial SDK, is in [android/quest](android/quest/README.md). In the headset it shows two monitors of a PC as panels that can be moved, and sends the PC the input of a mouse and a keyboard connected to the headset.
- The receiver sends the sound of the PC, in the format of [docs/audio-protocol.md](docs/audio-protocol.md), and the Quest client plays it. The user heard it in the headset on 2026-11-25.

The order of work and the completion criteria for each stage are described in [ROADMAP.md](ROADMAP.md).
