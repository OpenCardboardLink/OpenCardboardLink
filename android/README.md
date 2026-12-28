# Android client (early prototype)

A VR home with a 360 environment and ambient sound, an app library, a web browser, and 2D apps shown on a
screen (portrait at first) through a virtual display.
Build: open `android/` in Android Studio. Runs on Android 6.0+ and targets Android 6.0 (API 23).
Android 15 and later refuse to install apps targeting below API 24.

## Menus
The bar below you has Apps, Browser, PC VR (not built yet), Settings, Recenter and Sound.
**Gaze:** look at something until the ring fills, or tap the screen. Settings can turn gaze select off;
tapping still works. Tapping while looking at nothing recenters.

## Browser
Needs no helper or root. Toolbar: back, forward, reload, start page, address, scroll up/down, keyboard, close.
Look at the address bar to type an address or a search (DuckDuckGo). Links to other apps are blocked, and
there are no tabs, downloads or fullscreen video. Not yet tested on a device.

## Helper
Launching apps and controlling them needs a privileged helper.
- **Rooted:** grant the root prompt; it starts by itself. **Required to launch apps on Android 6/7.**
- **ADB (Android 8+):** keep this running:
  `adb shell 'p=$(pm path org.opencardboardlink); CLASSPATH=${p#package:} app_process /system/bin org.opencardboardlink.Helper'`
  Shizuku's `rish` can run the same command (untested). There is no Shizuku API integration.

Restart the helper after updating the app (or reboot).

## Controls
**DualSense (PS5):** hold Create + PS until the light bar blinks, then pair over Bluetooth. No setup needed.

| Input | Menu and apps |
| --- | --- |
| D-pad or left stick | Move; in the browser, up and down scroll |
| Cross | Select; in apps, taps at the pointer while it is visible |
| Circle | Back |
| Options or PS | Home (in apps: force-stops the app and returns to the app list) |
| Triangle | In apps: rotate the screen between portrait and landscape |
| Right stick | Move the pointer (in apps and the browser) |
| R2 | Select in menus; in apps and the browser, tap at the pointer, hold and move the stick to drag or scroll |

The pointer in apps needs the helper and does not work on Android 8.0. The first R2 pull only shows it.
Many apps ignore the D-pad, so use the pointer for those. The D-pad or left stick hides the pointer again.

Android may keep the PS button for itself when the helper is not running.
Running Settings > Controller setup overrides these defaults.
Opening and controlling apps needs the helper. It is not yet tested with a real DualSense.

**Joy-Cons:** pair over Bluetooth. Press any button, then follow the prompts to bind Up, Down, Left, Right,
Select, Back, Home and Rotate. Redo it under Settings > Controller setup.

Volume up recenters, as does the Recenter button.

## Limits
Joy-Cons have button navigation only (no pointer, so apps that ignore the D-pad cannot be used). One finger of touch: no pinch zoom. Opening an app force-stops it first.
The new menus, browser, environment and sound have only been compiled and unit tested, not run on a device.
Android 10+ is untested. Android 14+ needs a media projection service, which is not built.

## Assets
`app/src/main/assets/bg.jpg` (2000x1000 equirectangular environment) and `bg.mp3` (stereo loop) were supplied
by the project owner as CC0.
