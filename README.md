# Conflux

Conflux is a VR work environment that brings several computers together in one space. The name refers to several streams merging into one.

The project is at the concept stage. We start by checking which events from a physical mouse an app on an Android smartphone can receive. Based on that we will build an MVP in which that mouse controls the desktop of one Windows computer.

## Target work environment

The user works in a Quest 3 headset with a keyboard and mouse connected to the headset over USB. The computers can be in another room.

The monitors of several computers are visible in the VR space at the same time:

- **The active PC** receives mouse and keyboard input and delivers an image smooth enough to work with.
- **Passive PCs** stay visible as previews with a lower refresh rate and optionally a lower resolution. Their connections are still monitored, independently of how often the image is sent.
- **Quick role switching** shows the monitors of the chosen computer in the main work area and redirects the mouse and keyboard to it. The previously active PC becomes a preview.

As a starting point for testing we assume about 30–60 FPS for the desktop stream of the active PC and about 1 FPS for preview streams.

The main work area has a fixed position in space. When the active PC changes, the user can keep looking at the same place. A handle below the window, modelled on the Quest interface, lets the user reposition the screens. Previews of the other computers can be placed around the space, and the way screens are anchored can be a setting.

## First MVP: Android → Windows mouse

The MVP covers one Android smartphone, a physical mouse connected to the phone and one Windows computer. For testing it is enough to watch a monitor connected to the PC. The smartphone allows short iterations before the solution moves to the Quest.

The MVP covers the following behaviour.

- Forwarding relative mouse movement. The edges of the phone screen do not limit the movement of the PC cursor.
- Left and right buttons, holding, dragging and scrolling.
- Turning mouse capture on and off, with a way back to operating the phone.
- Releasing buttons on the PC when the connection is lost or capture ends.

Mouse support gives the first useful way to work with the desktop, with the on-screen keyboard available for typing. A physical keyboard is the next stage.

Image streaming, ALVR integration, the Quest client and support for several computers are later stages. The first MVP tests only the mouse input path.

## Project base and inspirations

We plan to base the Quest version on a fork of ALVR. [ALVR repository](https://github.com/alvr-org/ALVR)

Desktop+ is used for testing and as a source of inspiration. An earlier attempt with ALVR, SteamVR and Desktop+ displayed the monitors in VR, but the mouse and keyboard connected to the Quest did not control the desktop. [Desktop+ repository](https://github.com/elvissteinjr/DesktopPlus)

The project grew out of the need to replace Virtual Desktop, which suffered from disconnections, and to add our own features to an open solution.

## Status and next steps

Implementation starts with a test app for Android, whose project is in the [android](android/README.md) folder. Logs from the app are received by the receiver in the [receiver](receiver/README.md) folder. The first experiment is done, and its results are in [docs/stage-1-results.md](docs/stage-1-results.md). Stages 2 and 3 are in progress: the app sends mouse and keyboard input to the receiver in the format described in [docs/input-protocol.md](docs/input-protocol.md).

The order of work and the completion criteria for each stage are described in [ROADMAP.md](ROADMAP.md).
