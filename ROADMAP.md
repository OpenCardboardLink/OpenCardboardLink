# Roadmap

What is left to do on OpenCardboardLink, who may change which files, and where each step stands. Last updated 2026-12-30.
What already works is in the [README](README.md); the rules are in [AGENTS.md](AGENTS.md).

Version 1.0.0 of the Android client has all Android steps below. Its phone checklist is still open.

## When the Android client is complete

- Every step below is **done**: built, connected to the VR menus, unit tested and documented.
- It works without a PC, network or touch, and targets Android 6 (API 23).
- Someone has gone through the [phone checklist](#phone-checklist) on a real phone. Unit tests cannot replace this.

PC VR has [its own steps](#pc-vr-steps). The Linux client comes first, then the phone is connected to it.

## Android steps

Status is **done**, **working**, **paused** (waits for another change to the same files), or **next**.

| # | Step | Status | Waits for |
| --- | --- | --- | --- |
| 0 | [Popups and notifications in VR](#0-popups-and-notifications-in-vr) | done | |
| 1 | [Automatic tests](#1-automatic-tests) | done | |
| 2 | [Browser](#2-browser) | done | |
| 3 | [Viewer profiles](#3-viewer-profiles) | done | 0 |
| 4 | [Head tracking](#4-head-tracking) | done | 0 |
| 5 | [App library](#5-app-library) | done | 0 |
| 6 | [Session restore and startup](#6-session-restore-and-startup) | done | 0, 5 |
| 7 | [Status and comfort](#7-status-and-comfort) | done | 4, 6 |
| 8 | [Controllers other than DualSense](#8-controllers-other-than-dualsense) | done | 7 |
| 9 | [Apps on Android 14 and later](#9-apps-on-android-14-and-later) | done | 8 |
| 10 | [Final review](#10-final-review) | done for steps 0 to 9 | |
| 11 | [Ad blocker](#11-ad-blocker) | done | |
| 12 | [Theatre mode](#12-theatre-mode) | done | |
| 13 | [Joy-Con motion control](#13-joy-con-motion-control) | done | 12 |
| 14 | [Second review](#14-second-review) | done | 11, 12, 13 |
| 15 | [Photos](#15-photos) | done | 18, 19 |
| 16 | [Video player](#16-video-player) | done | 18, 19 |
| 17 | [Browser tabs](#17-browser-tabs) | done | 14 |
| 18 | [Quick settings](#18-quick-settings) | done | 14 |
| 19 | [Window layouts](#19-window-layouts) | done | 14 |
| 20 | [Built-in scenes](#20-built-in-scenes) | done | 14 |
| 21 | [Third review](#21-third-review) | done | 15 to 20 |
| 22 | [Two Joy-Con hands](#22-two-joy-con-hands) | done | 13 |
| 23 | [Custom homes](#23-custom-homes) | done | 20, 22 |
| 24 | [Marketplace](#24-marketplace) | done | |

### 0. Popups and notifications in VR

Notifications, popups and dialogs of the phone appear inside VR instead of over it. Done in a separate piece of work.

### 1. Automatic tests

A GitHub workflow runs the unit tests on every pull request. It does not build an APK.

### 2. Browser

- Bookmarks and history on the start page, kept on the phone.
- Full-screen web video.
- Open finished downloads that a browser can show, such as images, from the downloads list.

### 3. Viewer profiles

- Profiles for known viewers: lens distance, screen distance and distortion, instead of one strength for all.
- Read the profile that Google's Cardboard app saved on the phone, or one from a viewer's own link.
- Each lens is centered where the viewer has it, not at the middle of half the screen.
- The existing slider stays, for fine adjustment.

### 4. Head tracking

- Predict the head's rotation a few milliseconds ahead from the gyroscope, to hide display delay.
- Work with whatever sensors the phone has, and say so when tracking is missing or poor.

This stays rotation only (3DoF).

### 5. App library

- Search with a VR keyboard, favorites, and recently opened apps.
- All of it with a controller.

### 6. Session restore and startup

- After a crash, restart or Android closing it, offer to open the same app windows in the same places.
- Optional start when the phone boots, off by default. Android and phone makers can block this.

### 7. Status and comfort

- Show controller, helper and network state next to the clock.
- Warn about a low battery, and about heat before the phone slows down. Draw at lower resolution when it is hot.
- Recover from a stopped sensor or a lost helper with a clear message.

### 8. Controllers other than DualSense

- Move app windows and use the pointer with a Joy-Con or gamepad, which today needs a DualSense.

### 9. Apps on Android 14 and later

- Android 14 and later need no capture service for an app like this one, but asking for screen capture there opens a
  prompt for every window. The displays do not need it, so open them without it from Android 14 on.
- The helper needs another way to send keys and touches there. Nothing changes on Android 13 and earlier.

### 10. Final review

- Read through all of the client for errors in lifecycle, cleanup and threads, and fix what is found.
- Bring the README, client guide, architecture page and AGENTS.md up to date.

### 11. Ad blocker

- The browser does not load ads and trackers, from a list kept in the app so that it works without a server of ours.
- A button to allow ads on a site that breaks, and the number of blocked requests. On by default.

### 12. Theatre mode

- When a web video goes full screen, the user sits in a dark virtual theatre with the video on its big screen.
- The lights go down on entering and come up on leaving. Back leaves it.
- It can be turned off, so that full screen stays a normal panel.

### 13. Joy-Con motion control

- A Joy-Con works as a laser pointer: turn it to point at menus, app windows and the browser.
- Rotation only (3DoF). It has no position, so the ray starts from a fixed place beside the viewer.
- Recenter, calibration and drift correction, and a clear fallback to the stick on phones where motion cannot be read.

### 14. Second review

- The same review as step 10 for the steps added since.

### 15. Photos

- A gallery of the phone's pictures in VR: flat, 360 and side-by-side 3D.

### 16. Video player

- Play videos from the phone in the theatre, or around the viewer: flat, side-by-side or top-bottom 3D, 180 and 360.
- Pause, seek, volume and format with a controller. Continue where you stopped.

### 17. Browser tabs

- Several pages open at once, and reopened after a restart.

### 18. Quick settings

- Brightness, volume, music controls and a clock with a timer, in one panel on the bar.

### 19. Window layouts

- Save a set of app windows with their places under a name, and open it again. Change the size of a window.

### 20. Built-in scenes

- A choice of surroundings that are drawn by the app, so that they need no large pictures.

### 21. Third review

- The same review as step 10 for steps 15 to 20.

### 22. Two Joy-Con hands

- A ray from each Joy-Con. The one whose button you press gets the pointer.
- 3D models of the Joy-Cons, placed by an arm model from their rotation. This is a guess, not measured 6DoF.

### 23. Custom homes

- A [home format](docs/HOMES.md): a 3D model, or only a 360 picture for slow phones. Also opens the `scene.zip` of Quest homes.
- Teleport and turn in it with the right Joy-Con's stick.

### 24. Marketplace

- Games and apps from a [repository of their own](https://github.com/OpenCardboardLink/marketplace), to which anyone can add one with a pull request.
- Browse, search, install, update and open in VR.

## PC VR steps

SteamVR support. The Linux client lives in `linux/`, the Windows client in `windows/`. Each part has its own
folder, so that parts can be built side by side.

| # | Step | Status | Waits for |
| --- | --- | --- | --- |
| P1 | OCL Protocol and its document, with test data that both sides use | done | |
| P2 | USB link to the phone (Android Open Accessory) | done | P1 |
| P3 | Joy-Con input: 3DoF rotation, and other controls on the Joy-Con that move the hand to simulate 6DoF | done | P1 |
| P4 | SteamVR driver: headset and two controllers | done | P1 |
| P5 | Taking the picture from SteamVR and encoding it | done | P1 |
| P6 | The Linux client that joins P1 to P5, with setup and a phone simulator for tests | done | P2 to P5 |
| P7 | Android: protocol and USB connection | done | P6 |
| P8 | Android: decode and show the video, send head rotation and controllers | done | P7 |
| P9 | Android: PC VR page, reconnecting and messages | done | P8 |
| P10 | Review of the phone's PC VR parts (done), and a try with a real phone, PC and SteamVR | next | P9 |
| P12 | PC VR over Wi-Fi: pairing over the cable, TLS, smaller video | built, not tried on hardware | P9 |
| P11 | [Windows client](windows/README.md) | built, tested only with a simulated phone and SteamVR | |
| P13 | Window for the PC client, for status, setup and settings | built, not tried on a real desktop | P6 |

On 2026-12-30 SteamVR's own picture reached a Galaxy Note 4 over USB, and so did a game (The Lab), which then froze. The fix for that, larger pictures
in H.265 and Wi-Fi are not confirmed on hardware.

Simulated 6DoF moves the hands with buttons and sticks. It does not measure where they are, and the head stays 3DoF.

## Working on this at the same time

Several agents work on this. These rules keep their changes from colliding.

1. **One owner per file.** The table says who may edit a file. Nobody else touches it, not even for a small fix.
2. **Overlap means pause.** A step that needs a file someone else owns stops there, is marked paused, and continues
   after the owner's change is on the roadmap branch.
3. **Logic first, connection second.** New logic goes into new plain Kotlin files with tests, which can be done side by
   side. Connecting it to the shared files below is done one step at a time, in the order of the table above.
4. **One coordinator** hands out files, merges the steps, and is the only one to edit the docs and this page.
5. **Before merging,** each step is brought up to date with the branch, and all unit tests pass on the result.

| Files | Owner now | After that |
| --- | --- | --- |
| `MainActivity.kt`, `VrRenderer.kt`, `Ui.kt`, `UiPainter.kt`, `Theatre.kt`, `Pointer.kt` | nobody | |
| `Helper.kt`, `Controls.kt`, `Motion.kt` | nobody | |
| `Browser.kt`, `Downloads.kt`, `DownloadInfo.kt`, `Bookmarks.kt`, `AdBlock.kt`, `Tabs.kt` | nobody | |
| `linux/`, `windows/`, `docs/PROTOCOL.md`, `.github/workflows/linux.yml` | nobody | |
| `README.md`, `AGENTS.md`, `docs/`, `android/README.md` | Coordinator | |
| `ROADMAP.md`, `.github/workflows/tests.yml` | Coordinator | |

## Phone checklist

None of the steps count as confirmed until they were tried on a phone. Android 6 with root comes first.

- [ ] Setup, menus, background and sound
- [ ] Two or more app windows: open, move, type, close
- [ ] A VR app opens, and PS or Home returns
- [ ] Popups and notifications appear in VR
- [ ] Browser: bookmarks, full-screen video, opening a download
- [ ] The right viewer profile makes straight lines straight
- [ ] Turning the head feels immediate and does not overshoot or shake
- [ ] Search, favorites and recent apps
- [ ] App windows return after a restart
- [ ] Ads are gone on a few sites, and allowing them on one site works
- [ ] Full-screen video opens the theatre, and Back leaves it
- [ ] A Joy-Con points where it is aimed, and recentering it works
- [x] Joy-Cons stop blinking in VR, say "is ready", and every press counts
- [ ] On a Galaxy Note 4: pair a Joy-Con anew and open VR. Bluetooth restarts once by itself, then the Joy-Con works and other pairings still do
- [ ] Two Joy-Cons: both rays and models show, tilt the right way, and a button moves the pointer to its hand
- [ ] A Quest home's scene.zip opens, looks right and moves smoothly, its sound plays, and the right stick teleports and turns
- [ ] Several browser tabs, and they return after a restart
- [ ] Quick: brightness, music buttons and the timer
- [ ] Changing a window's size, and saving and opening a layout
- [ ] Marketplace: the list loads on Android 6, an app installs with the helper and without it, and opens
- [ ] Photos and videos: flat, 3D, 180 and 360
- [ ] PC VR: the PC is found over USB, the picture is steady, controllers work, and PS or Home opens its menu
- [ ] PC VR over Wi-Fi: set up once over the cable, pull it, and the picture returns by itself and stays steady
- [ ] PC VR from Windows: Zadig, the driver in SteamVR, picture and Joy-Cons, as [its guide](windows/README.md#tell-us-how-it-went) asks
- [ ] 30 minutes of use without overheating

## After this

Research: measured 6DoF, OpenXR and Quest apps. Sound from the PC, multi-finger touch in app windows and color
fringe correction are ideas without a place yet.
