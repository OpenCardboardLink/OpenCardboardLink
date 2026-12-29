# Roadmap

What is left to do on the Android client, who may change which files, and where each step stands. Last updated 2026-12-29.
What already works is in the [README](README.md); the rules are in [AGENTS.md](AGENTS.md).

## When the client is complete

- Every step below is **done**: built, connected to the VR menus, unit tested and documented.
- It works without a PC, network or touch, and targets Android 6 (API 23).
- Someone has gone through the [phone checklist](#phone-checklist) on a real phone. Unit tests cannot replace this.

PC VR streaming is not part of this. The phone's side of it needs a PC server to talk to, so it is planned
[with the server](#after-this).

## Steps

Status is **done**, **working**, **paused** (waits for another change to the same files), or **next**.

| # | Step | Status | Waits for |
| --- | --- | --- | --- |
| 0 | [Popups and notifications in VR](#0-popups-and-notifications-in-vr) | done, in review | |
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
| 11 | [Ad blocker](#11-ad-blocker) | working | |
| 12 | [Theatre mode](#12-theatre-mode) | working | |
| 13 | [Joy-Con motion control](#13-joy-con-motion-control) | working, menu part paused | 12 |
| 14 | [Second review](#14-second-review) | next | 11, 12, 13 |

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
| `MainActivity.kt`, `VrRenderer.kt`, `Ui.kt`, `UiPainter.kt`, new `Theatre.kt` | 12 | 13 |
| `Helper.kt`, `Controls.kt`, new `Motion.kt` | 13 | |
| `Browser.kt`, `Downloads.kt`, `DownloadInfo.kt`, `Bookmarks.kt`, new `AdBlock.kt` | 11 | |
| `README.md`, `AGENTS.md`, `docs/`, `android/README.md` | Coordinator | |
| `ROADMAP.md`, `.github/` | Coordinator | |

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
- [ ] 30 minutes of use without overheating

## After this

In the order of [AGENTS.md](AGENTS.md#13-milestone-priorities), once the client above is complete:

1. Linux server with a USB connection and the OCL Protocol, together with the phone's side of both.
2. SteamVR virtual headset, then video streaming and decoding on the phone.
3. Motion of the controllers for PC VR.
4. Windows server.
5. Research: 6DoF, wireless streaming, OpenXR, Quest apps.

Browser tabs, multi-finger touch in app windows and color fringe correction are ideas without a place yet.
