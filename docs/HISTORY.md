# Development history

Compiled from the Git history, the pull requests and the AI-assisted work sessions behind them.

## Foundation

The repository started with the README, `AGENTS.md` and a first Android client: a stereo home scene, then 2D
apps on a VR plane with Joy-Con button navigation. The minimum Android version was lowered to 6.0.

## [PR 1](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/1): DualSense support

Asked for: DualSense control of the menu and of apps opened from it, then a stick pointer.
Added default button mapping, a right-stick pointer and R2 touch. Not tried on hardware at the time.

## [PR 2](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/2): Rotation and app handling

Portrait and landscape switching on Triangle, apps starting in portrait, Home force-stopping the app, and
input delivery on Android 6 and 7.

## [PR 3](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/3): Android 6 fixes

Fixed blank app screens and pointer taps that did nothing, checked on a rooted Galaxy Note 4. Dragging with a
held Cross button was tried and reverted, because R2 already drags.

The session behind PR 2 and PR 3 could not be read when this page was written, so these two entries rest on the
commits and pull requests.

## [PR 4](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/4): VR home redesign

Asked for: an interface closer to a finished product, inspired by Oculus, with a 360 environment, background
sound, a web browser, icon menus and an app grid. Later: CC0 `bg.jpg` and `bg.mp3` replaced the first assets,
the target was set to Android 6, and these docs were rewritten. Not run on a device when written.

## First VR home features, 2026-12-28 and 29

Pull requests [5](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/5), [6](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/6), [7](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/7), [8](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/8), [9](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/9), [10](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/10), [11](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/11), [12](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/12), [13](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/13): first-run setup, lens correction, own background and sound, browser downloads, up to six app
windows side by side, a keyboard for them, and the bottom bar that follows the view.

## VR apps and popups, 2026-12-29

- PR [14](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/14): apps made for VR open full screen, and PS or Home returns.
- PR [16](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/16): Android's notifications and dialogs appear in VR instead of over it.

## The roadmap, 2026-12-29 and 30

- PR [15](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/15): bookmarks, full-screen video, viewer profiles, head prediction, app search, reopening windows, start with phone, battery and
  heat warnings, ad blocker, theatre and Joy-Con motion.
- PR [17](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/17): photos and videos, browser tabs, quick settings, window layouts, built-in surroundings, and the phone's side of PC VR.

Version 0.2.0 was released as a prerelease on 2026-12-30.

## Joy-Cons, 2026-12-30

- PR [19](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/19): a ray and a 3D model for each hand.
- PRs [20](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/20), [21](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/21), [22](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/22): on a Galaxy Note 4 with Android 6 the Joy-Cons blinked forever and lost most presses. Tried there step by step until
  buttons and motion worked well.

## Custom homes, 2026-12-30

PR [23](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/23): 3D homes, Quest `scene.zip`, and teleport. Not run on a phone when written.

## PC VR, 2026-12-30

- PR [18](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/18): the Linux client and OCL Protocol.
- PRs [24](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/24), [25](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/25), [26](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/26), [29](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/29): fixes after the first tries with a Galaxy Note 4 and SteamVR.
- PRs [27](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/27), [28](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/28): Wi-Fi. PRs [30](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/30), [31](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/31): larger pictures in H.265.
- PRs [32](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/32), [33](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/33): OpenSSL 4, and a window for the PC client.

## Version 1.0.0, 2026-12-30

PR [34](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/34): small fixes on the standalone side, updated docs, and the first version that is not a prerelease.

## Windows client, 2026-12-30

PR [35](https://github.com/OpenCardboardLink/OpenCardboardLink/pull/35): an experimental PC client and SteamVR driver for Windows, tested only with a simulated phone and SteamVR.

## Joy-Con drift, 2026-12-31

A short Bluetooth stall made the ray come back up to several degrees off, as time was guessed from when reports arrive. It now follows the
controller's own counter, and learns the gyroscope's error in a calm hand too.
