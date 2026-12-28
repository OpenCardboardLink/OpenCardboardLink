# Development history

Compiled on 2026-12-28 from the Git history, the pull requests and the AI-assisted work sessions behind them.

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
