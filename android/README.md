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
Pair the Joy-Cons over Bluetooth. Press any button, then follow the prompts to bind Up, Down, Left, Right,
Select, Back and Home. Redo it under Settings > Controller setup. Volume up or a screen tap recenters.
Home leaves an app and returns to the menu.

## Limits
Button navigation only (no pointer or touch). Opening an app force-stops it first. No app icons.
Android 10+ is untested. Android 14+ needs a media projection service, which is not built.
