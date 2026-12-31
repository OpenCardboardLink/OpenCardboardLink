# OpenCardboardLink

An open-source VR platform that turns an Android phone in a Cardboard-style viewer into a headset.

It has two goals of equal weight:

- **Standalone VR:** the phone runs everything itself and stays in the viewer.
- **PC VR:** the phone becomes a display and head tracker for SteamVR, over USB or Wi-Fi. It has run on Linux; the Windows client is experimental.

**[Download the Android app](https://github.com/OpenCardboardLink/OpenCardboardLink/releases/latest)** and read [how to install it](android/README.md#install).

**Status:** version 1.0.0 of the Android client. It is developed on one phone, a rooted Galaxy Note 4 with Android 6, and many parts have not
been [tried on a phone](#how-much-of-it-has-been-tested) yet. PC VR is experimental: the [Linux client](linux/README.md) has run with a real phone and SteamVR, the
[Windows client](windows/README.md) only with simulated ones.

## What works today

The Android client has:

- A stereo VR home with a 360 environment and ambient sound, or your own JPG and MP3
- [Your own 3D home](docs/HOMES.md), also from a Meta Quest home's `scene.zip`, with teleport on the right Joy-Con
- A bottom bar of icon buttons that follows your view, and a paged grid of your installed apps, with search, favorites and recent apps
- A first-run setup that checks for root and sets up a controller
- DualSense, Joy-Con, gamepad and screen tap input, plus optional gaze selection (off by default)
- A web browser with its own on-screen keyboard, bookmarks, downloads, tabs, an ad blocker and a virtual theatre for full-screen video
- 2D Android apps in windows side by side, in portrait or landscape (needs a [helper](android/README.md#helper))
- A keyboard for typing in those windows
- Android's notifications, dialogs and messages shown in VR instead of over it (turned on by the helper, or by hand)
- Opening apps made for VR, and returning with PS or Home (needs the helper)
- A [marketplace](https://github.com/OpenCardboardLink/marketplace) of games and apps, to which anyone can add theirs with a pull request
- Photos and videos from the phone: flat, 3D, 180 and 360, with flat videos in the theatre
- Quick settings: brightness, volume, music buttons and a timer
- Saved window layouts, and four built-in surroundings
- One or two Joy-Cons as laser pointers with 3D models (rotation only; the place of the hands is a guess)
- PC VR from the [Linux client](linux/README.md) or the experimental [Windows client](windows/README.md), both with a window for status and setup, over USB or Wi-Fi: picture, head rotation and controllers
- 3DoF head tracking (rotation only, not position) and recentering
- Lens correction with an adjustable strength, and viewer profiles

### How much of it has been tested

| Area | Status |
| --- | --- |
| Showing an app and tapping it with a DualSense pointer | Tried on a rooted Samsung Galaxy Note 4 (Android 6.0.1), before the current menus |
| Joy-Con buttons, motion and player lights | Work well on that phone (2026-12-30) |
| PC VR over USB from Linux | SteamVR's own picture and a game (The Lab) were seen on that phone; the game then froze, and the fix is not confirmed |
| Windows client | Tests pass on GitHub's Windows machines with a simulated phone and SteamVR. **Never tried with a real phone, SteamVR, GPU encoder or Joy-Cons** |
| Window of the PC client | Not tried on a real desktop |
| Everything else: PC VR over Wi-Fi, custom homes, current menus, marketplace, photos and videos, app windows and keyboard, VR apps, setup, file picker, gaze, browser, environment, sound, lens correction, viewer profiles and head tracking prediction | Built, **not run on any device** |
| R2 drag, ADB helper, other devices and Android versions | Not verified |

## Getting started

See the [Android client guide](android/README.md) for building, installing and controls.

## Planned

In rough order. [ROADMAP.md](ROADMAP.md) has the steps:

1. Making PC VR steady on real hardware
2. Trying the Windows client on a real PC
3. Research: 6DoF, OpenXR, Quest app compatibility

## Limits of an ordinary Android app

It cannot replace Android, control every system screen, or be sure to start at boot. Showing other apps in VR
needs your consent and, for control, root or an ADB-started helper. Some apps will not work this way.

## Contributing

Read [CONTRIBUTING.md](CONTRIBUTING.md) first. More detail:

- [Architecture](docs/ARCHITECTURE.md): how the client fits together
- [Development history](docs/HISTORY.md): what changed, when and why
- [Marketplace](https://github.com/OpenCardboardLink/marketplace#add-your-app): how to add your game or app
- [AGENTS.md](AGENTS.md): project rules for people and AI coding agents

## License

[MIT](LICENSE). The bundled environment image and sound (`bg.jpg`, `bg.mp3`) are CC0. The ad list (`adblock.txt`) is MIT, by Anudeep ND.
