# Android client (early prototype)

VR home menu, app list, and 2D apps shown on a plane (portrait at first) through a virtual display.
Build: open `android/` in Android Studio. Android 6.0+.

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
| D-pad or left stick | Move |
| Cross | Select; in apps, taps at the pointer while it is visible; hold and move the right stick to drag or scroll |
| Circle | Back |
| Options or PS | Home (in apps: force-stops the app and returns to the app list) |
| Triangle | In apps: rotate the screen between portrait and landscape |
| Right stick | Move the pointer (in apps) |
| R2 | Tap at the pointer; hold and move the stick to drag or scroll |

The pointer needs the helper and does not work on Android 8.0. The first R2 pull only shows it.
Many apps ignore the D-pad, so use the pointer for those. The D-pad or left stick hides the pointer again.

Android may keep the PS button for itself when the helper is not running.
Running Settings > Controller setup overrides these defaults.
Opening and controlling apps needs the helper. It is not yet tested with a real DualSense.

**Joy-Cons:** pair over Bluetooth. Press any button, then follow the prompts to bind Up, Down, Left, Right,
Select, Back, Home and Rotate. Redo it under Settings > Controller setup.

Volume up or a screen tap recenters.

## Limits
Joy-Cons have button navigation only (no pointer, so apps that ignore the D-pad cannot be used). One finger of touch: no pinch zoom. Opening an app force-stops it first. No app icons.
Android 10+ is untested. Android 14+ needs a media projection service, which is not built.
