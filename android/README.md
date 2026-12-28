# Android client

The standalone VR client. Kotlin and OpenGL ES 2.0, with no libraries beyond the Kotlin standard library.

Runs on Android 6.0 (API 23) and later, and targets API 23. Version 0.1.0.

## Build and install

You need JDK 17 or later and Android SDK platform 35. Open `android/` in Android Studio, or set `ANDROID_HOME`
and run from this folder:

```bash
./gradlew assembleDebug
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Android 14 and later block apps that target this old an API from ordinary installation. Use
`adb install --bypass-low-target-sdk-block` there (untested).

## First run

1. Accept the screen capture prompt **before** putting the phone in the viewer. It is needed to show apps.
2. To open apps, start the helper (below). The browser and menus work without it.

## Menus

The bar below you has **Apps, Browser, PC VR** (not built yet), **Settings, Recenter** and **Sound**.

- **Select:** use a controller, or look at something and tap the screen.
- **Gaze select** (off by default): turn it on in Settings to select by looking until the ring fills.
- The bar stays below open apps. Apps keep running while a menu is open.
- A dot marks the center of your view.
- **Recenter:** the Recenter button, volume up, or a tap while looking at nothing.
- **Phone Back button:** leaves a menu page.
- **Settings:** controller setup, gaze select and Exit VR.

## Browser

Needs no helper or root. The toolbar has back, forward, reload, start page, address, scroll up/down, keyboard
and close. Select the address bar to type an address or a DuckDuckGo search.

It opens only `http` and `https`, and has no tabs, downloads or fullscreen video.

## App windows

Open an app, press Home, and open another: they stand side by side, up to six.

- **Move a window:** hold L2 and move the right stick or turn your head. It takes the window under the pointer
  or, with no pointer, the one you look at.
- **Buttons** act on that same window. The one with the blue title is in front.
- **Close:** point or look at the X in the title and select it. Exit VR closes all apps.
- **Home** switches between the windows and the app menu. Choosing an app that is already open brings it forward.
- **New windows** (Android 6 and 7): when an app opens something separately, such as a link in another app, it gets
  its own window instead of covering VR. It is restarted once on the way there.

## Helper

Opening and controlling other apps needs a privileged helper process.

- **Rooted:** grant the root prompt and it starts by itself. **Required on Android 6 and 7.**
- **ADB (Android 8+):** keep this running:

```bash
adb shell 'p=$(pm path org.opencardboardlink); CLASSPATH=${p#package:} app_process /system/bin org.opencardboardlink.Helper'
```

Shizuku's `rish` should be able to run the same command (untested). Restart the helper after updating the app.

## Controls

### DualSense (PS5)

Hold Create + PS until the light bar blinks, then pair over Bluetooth. No setup needed.

| Input | Action |
| --- | --- |
| D-pad or left stick | Move; in the browser, up and down scroll |
| Cross | Select; in apps, taps at the pointer while it is visible |
| Circle | Back |
| Options or PS | Home: switch between app windows and the menu |
| Triangle | In apps: switch between portrait and landscape |
| Right stick | Move the pointer (apps, the bar below them, and browser) |
| L2 | In apps: hold to move a window |
| R2 | Select in menus; in apps and browser, tap at the pointer, or hold and move the stick to drag |

In apps, the first R2 pull only shows the pointer. Many apps ignore the D-pad, so use the pointer for those.
The app pointer needs the helper and does not work on Android 8.0.
Without the helper, Android may keep the PS button for itself.

### Joy-Con and other gamepads

Pair over Bluetooth, press a button, then follow the prompts to bind Up, Down, Left, Right, Select, Back,
Home and Rotate. Redo it under Settings > Controller setup, which also overrides the DualSense defaults.
There is no pointer and no motion input.

## Troubleshooting

| Problem | Try |
| --- | --- |
| "Helper not connected" | Start the helper; on Android 6 or 7 check that root was granted |
| App screen stays blank | Close it with the X and open it again; check the helper output |
| Taps do nothing | Look for "Touch failed" in the helper output |
| "Screen permission denied" | Open an app again and accept the prompt |
| Menus face the wrong way | Look ahead and recenter |

## Known limits

- The menus, browser, environment and sound have only been compiled and unit tested, not run on a device.
- No lens distortion correction or viewer profiles.
- Opening apps does not work on Android 14 or later: the required screen capture service is not built.
- App windows have not been run on a device. Android may pause apps that are not in front, so a video can stop.
- A window that opens separately restarts, so it can lose what it had loaded. Files shared to it may not open.
- On Android 8 and later, an app that closes itself leaves an empty window, and separate windows are not caught.
- Moving windows needs L2 on a DualSense; other controllers cannot do it yet.
- Opening an app force-stops it first. Touch is one finger, so there is no pinch zoom.
- The sound is an MP3, which may leave a short gap each time it loops.
