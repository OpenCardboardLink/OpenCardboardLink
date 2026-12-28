# Android client (early prototype)

VR home menu, app list, and 2D apps shown on a plane through a virtual display.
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
| Cross | Select |
| Circle | Back |
| Options or PS | Home (leaves an app) |
| Right stick | Move the pointer (in apps) |
| R2 | Tap at the pointer; hold and move the stick to drag or scroll |

The pointer needs the helper and Android 8.1+. The first R2 pull only shows it.

Android may keep the PS button for itself when the helper is not running.
Running Settings > Controller setup overrides these defaults.
Opening and controlling apps needs the helper. It is not yet tested with a real DualSense.

**Joy-Cons:** pair over Bluetooth. Press any button, then follow the prompts to bind Up, Down, Left, Right,
Select, Back and Home. Redo it under Settings > Controller setup.

Volume up or a screen tap recenters.

## Limits
Joy-Cons have button navigation only (no pointer or touch). One finger of touch: no pinch zoom. Opening an app force-stops it first. No app icons.
Android 10+ is untested. Android 14+ needs a media projection service, which is not built.
