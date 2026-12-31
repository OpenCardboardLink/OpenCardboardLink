# Android client

The standalone VR client. Kotlin and OpenGL ES 2.0, with no libraries beyond the Kotlin standard library.

Runs on Android 6.0 (API 23) and later, and targets API 23. Version 1.0.0.

## Install

Download `OpenCardboardLink.apk` from the [latest release](https://github.com/OpenCardboardLink/OpenCardboardLink/releases/latest), open it on
the phone and allow installing from that source. It updates 0.2.0 and keeps your settings. A version you built yourself has another
signature: uninstall that first.

Android 15 and later block apps that target this old an API from ordinary installation. Use
`adb install --bypass-low-target-sdk-block OpenCardboardLink.apk` there (untested).

## Build

You need JDK 17 or later and Android SDK platform 35. Open `android/` in Android Studio, or set `ANDROID_HOME`
and run from this folder:

```bash
./gradlew assembleDebug
```

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

`./gradlew assembleRelease` makes an unsigned release APK. Sign it with your own key, which never belongs in this repository.

## First run

1. Answer the storage and screen capture prompts **before** putting the phone in the viewer. Storage is for saving
   browser downloads to the Download folder and choosing your own background, and can be denied. Screen capture is
   needed to show apps, and is asked for only up to Android 13.
2. Setup then starts in VR, with gaze select on: look at a button until the ring fills.
   - **App access** checks whether root is granted. If it is not, setup warns that opening any app in VR is broken
     until the phone is rooted. After granting root, choose **Check again**. The browser and menus work without it.
     On Android 8 and later the [ADB helper](#helper) also works, and setup says so while it is running.
   - **Controller** asks whether you want one, then walks you through making a button layout.
3. After a layout is made, gaze select goes back to your setting (off by default). If you choose gaze or skip the
   layout, gaze select stays on.

Setup runs until you finish it once. To run it again, use **Settings > Reset settings**.

## Menus

The bar below you has **Apps, Browser, PC VR, Alerts, Settings, Bring here,
Recenter** and **Quick**.

- **The bar follows you:** turn past its side and it glides back in front of you. It rests while you look at or above
  it, so you can aim at its buttons, and it stays below eye level. The keyboard for app windows does the same.
- **Bring here** glides the menu or browser and all app windows to above the bar. App windows line up in one row again,
  also those you dragged.

- **Select:** use a controller, or look at something and tap the screen.
- With gaze select off, looking at something does not highlight it. Only the controller moves the highlight.
- **Gaze select** (off by default): turn it on in Settings > Controllers to select by looking until the ring fills.
  After a selection, look away before selecting in the same place again.
- The bar stays below open apps. Apps keep running while a menu is open.
- A dot marks the center of your view.
- **Recenter:** the Recenter button, pressing the right stick (R3) on a DualSense, a Joy-Con's stick click, or a tap while looking at nothing.
- **Volume:** L1 and R1 on a DualSense, or the slider in [Quick](#quick-settings).
- Nothing needs the phone's own buttons. In menus, they change the volume, and holding volume up recenters. While app
  windows are shown they go to the app.
- **Phone Back button:** leaves a menu page.
- **Settings:** controllers (setup, gaze select, Joy-Con motion, on Android 6 Fix Joy-Cons), background, Exit VR, lens correction, [viewer](#viewer), [start with phone](#start-with-phone), theatre, reset and [VR apps](#vr-apps).
- **Reset settings** asks first. It returns all settings to their defaults, clears brightness, window sizes, the controller layout, your viewer, favorites, recent apps, your
  [VR apps](#vr-apps) choices and your background, then starts [setup](#first-run) again. Open apps, downloads and browser data are kept. Saved window layouts are kept.

### Battery, heat and connections

Below the clock you see the battery and, if something is wrong, the most important problem: No tracking, Too hot, No
helper, No controller (not with gaze select on), Hot, Poor tracking, or Offline (only while the browser is open).

- **Battery:** VR warns at 15% and 5% while not plugged in.
- **Heat:** VR warns when the battery reaches 42 °C and 45 °C. With lens correction on, the picture gets less sharp from
  38 °C, or when frames are late, to keep the phone cooler. Phones differ, so one may slow down before a warning.
- **Sensors:** if they stop, VR starts them again. The front may have moved after that: use Recenter.
- **Helper:** if one started with root stops after at least a minute, VR starts it again. App windows close when it stops.

### Quick settings

**Quick** has brightness, volume, music, a timer, the ambient sound switch and window layouts. Brightness changes only VR;
**Phone's brightness** goes back to the phone's own. Music shows what another app plays, with play, pause and next. It needs
notification access, which the helper turns on. The timer goes up to 3 hours and rings for 30 seconds at the music volume, so it is
silent when that is off. It also rings while a VR app is open, unless Android has ended OpenCardboardLink meanwhile. Exit VR ends it.

### Finding apps

The top of the app grid has **All, Favorites, Recent** and **Search**.

- **Search** looks in all apps and ignores capitals and accents. Enter closes the keyboard and highlights the first
  result. Back or **Cancel** ends the search. The keyboard types only US letters, so names in other scripts, such as
  Cyrillic or Chinese, cannot be searched.
- **Favorites:** select **Edit favorites**, select apps to add or remove, then press Back. Or press Triangle (your Rotate
  button on other controllers) on an app.
- **Recent** shows the last 15 apps you opened.
- Favorites on a removed SD card come back with the card. Uninstalling an app forgets it.

### Lens correction

Lenses bend straight lines near the edges of the view. Move the **Lens correction** slider in Settings until the
edges of the menu look straight. 50% matches the original Google Cardboard, and 0 turns it off. It is saved.

| Controller | Moving the slider |
| --- | --- |
| DualSense touchpad | Swipe left or right in Settings, or on a highlighted slider in Quick |
| Joy-Con stick, DualSense left stick, any D-pad | Move down to the slider, then push left or right; hold to keep going |
| Screen tap | Look at a point on the slider and tap |

**The touchpad needs a phone whose kernel has the `hid-playstation` driver** (Linux 5.12 or later, or a backport).
Older phones, which should include most on Android 6, use a generic driver that never receives touches. Use the left
stick or D-pad there.

### Viewer

**Settings > Viewer** fits the picture to your viewer: where its lenses are, how far they are from the screen, and how
they distort.

- **Standard** assumes that each lens is over the middle of its half of the screen.
- **Cardboard v1** and **Cardboard v2** are Google's viewers.
- **Cardboard app** uses the viewer that a Cardboard app saved on the phone. On Android 10 and later those apps keep it
  private, so usually only an older file is found.
- **A viewer's own link:** viewers with a QR code hold one. Opening a `google.com/cardboard/cfg?p=...` link in the VR
  browser asks whether to use that viewer. Short links work if they lead to one. VR shows the viewer at once and
  asks whether to keep it. Without an answer, the one from before returns after 10 seconds. There is no QR scanner.

The lens correction slider still applies: 50% is the viewer's own distortion. If a viewer does not fit the screen,
Standard is used and VR says so. Viewers whose measurements would hide the picture are not accepted.

## Your own background

**Settings > Background** chooses a JPG image and an MP3 sound from phone storage or an SD card. Open folders with
Select, go up with Back or the Up button, and turn pages with the arrows or by moving past the side of the grid.
**Default image** and **Default audio** remove your own and bring back the bundled ones.

- Four surroundings that the app draws itself are there too: Night sky, Dusk, Grid room and Plain dark. They are dark and do not
  move. **Picture** returns to your own image, or the bundled one. The sound stays the same with every choice.

- An image twice as wide as high is treated as a 360 image and surrounds you, with its center ahead. Other photos
  appear ahead of you on a dark background.
- 360 images wider than 4096 pixels are halved until they fit, to save memory.
- The app keeps its own copy, so you can move or delete the original.

### Your own 3D home

**Settings > Background > Choose home** opens a 3D home, a plain glTF model or the `scene.zip` of a Meta Quest home, and the 3D home
card returns to it later. A home can also be just a 360 picture with sound, which is easier on the phone. [How to make one](../docs/HOMES.md).

With a right Joy-Con's ray showing, push its stick up to aim a teleport beam and let go to move there; push it sideways to turn. The menus come
along. Not run on a phone yet.

## Browser

Needs no helper or root. The toolbar has back, forward, reload, start page, tabs, address, scroll up/down, downloads,
keyboard and close. Select the address bar to type an address or a DuckDuckGo search.

It opens only `http` and `https`. Full-screen video fills the browser, and Back leaves it. Questions
that a page asks in a pop-up are answered with Cancel.

**Forms:** drop-down lists open over the page. Choose with the pointer or gaze, scroll with up and down, and Back cancels.
Date and time fields are typed in the format shown, such as 2026-12-31. The browser does not open the helper's own address
on this phone.

**Ads:** the browser blocks ads and trackers with a list inside the app, so it needs no server. The shield shows how many
requests were blocked on this page; press it to allow ads on a site that does not work. It blocks by address only, so ads
that come from the same servers as the site itself stay, **including YouTube's video ads**. The list is updated only with
the app.

**Theatre:** when a web video goes full screen, you sit in a dark cinema with the browser on its big screen. The lights go
down, and come up again when you leave with Back. Look below the screen for the bottom bar: **Leave** returns to the page,
and **Tap video** taps the middle of the picture, which shows the buttons or pauses in most players. The dots disappear
when nothing moves for a few seconds. With gaze select, looking at the video does not press it. Turn the cinema off with
**Settings > Theatre**; full screen then stays in the normal browser window.

**Tabs:** the tabs button shows how many are open and lists them, up to 12. Links that ask for a new window open a tab, one for
each press; Back returns from it once its own history is used up. The last three tabs used stay loaded. Others load again when you
show them, so what you typed there is lost. Open tabs are kept when you close the browser or restart the phone, but without their
page history. They are stored on the phone and left out of Android's backups. If VR ended while the last page was being restored,
the browser shows the list instead of loading it again. Hidden tabs cannot ask questions, download or go full screen.

**Bookmarks and history:** the star bookmarks the current page. The start page lists up to 60 bookmarks and the last 40
pages you visited. Remove and Clear history ask for a second press. Both lists stay on the phone and are left out of
Android's backups.

**Downloads:** the browser asks before it saves a file. The downloads button lists files with their progress, and
cancels or deletes them. Files go to the phone's Download folder, or to
`Android/data/org.opencardboardlink/files/Download` if you refused the storage permission; uninstalling the app
deletes that folder. Android runs the downloads, so they continue when you leave the browser. Files that a page
builds itself (`blob:` and `data:` links) cannot be saved. **Open** shows finished images, plain text, video and sound.
Downloaded web pages and SVG files cannot be opened. Which video and sound formats play depends on the phone.

Pages are laid out about 730 CSS pixels wide on every phone. The size is `DPI` in `Browser.kt`: higher is larger.

## Marketplace

**Apps > Marketplace** has games and apps from the [marketplace repository](https://github.com/OpenCardboardLink/marketplace), where
[anyone can add one](https://github.com/OpenCardboardLink/marketplace#add-your-app) with a pull request. Filter by **Games**,
**Apps** or **Installed**, or use **Search**. An arrow in the corner means that there is an update, a check mark that it is installed.

Select an app, then **Install**. Its page says how large it is and what it can use, such as the camera.

- **With the [helper](#helper)** it is installed at once, in VR.
- **Without it** Android's own installer asks you on the phone's screen. Android first wants you to allow apps from unknown sources for
  OpenCardboardLink. If popups are not shown in VR, take the phone out of the viewer for this.

One app is installed at a time, and closing VR ends a download. The list from last time is shown when there is no network. A file is
installed only if it has the checksum that was reviewed. Nobody searches the apps for malware, so install only what you trust. To remove an app,
use Android's settings.

## Photos and videos

**Apps > VR Photos** and **VR Videos** show what Android has listed on the phone and SD card. They need the storage permission, but
no helper. Flat videos play in the theatre unless **Settings > Theatre** is off; 180 and 360 surround you.

Select plays or pauses, or zooms a flat photo. Left and Right wind, faster when held, or show the photo before or after. Up or Down
goes to the bar. Back leaves. A video continues where you stopped.

The format is guessed from the name (such as `Dive_360_TB.mp4`), the size and a photo's 360 data. If it looks wrong, choose
**Format**; the choice is remembered. **Swap eyes** helps if depth looks inside out.

## PC VR

Shows SteamVR from a Linux PC, or from Windows with an [experimental client](../windows/README.md). It needs no helper or root, but a hardware video decoder that is fast enough. A first picture from SteamVR
was seen on a Galaxy Note 4 (2026-12-30); a game (The Lab) was seen too, but froze. The fix for that is not confirmed.

1. Start the PC client ([Linux](../linux/README.md#use), [Windows](../windows/README.md#use)) and connect the phone with a USB cable.
2. Open **PC VR** on the bar and allow the connection. The page says what is missing, and the picture appears by itself.

- Controllers connected to the phone are your hands in VR: a gamepad is both, a Joy-Con is one. Only rotation is tracked. Joy-Cons
  connected to the PC instead can also [move the hands](../linux/README.md) with buttons.
- **Menu:** press PS, Home or your own Home button, or hold a Menu or Select (Create, Minus) button for 1.5 seconds. It has Continue, Recenter, Bitrate, Video, Wi-Fi and Leave.
- **Looking down** shows the bar, for a screen tap or gaze select. Controllers stay with the game.
- **Bitrate** is the highest one. Auto leaves it to the PC, about 40 Mbit/s for the largest picture, and returns with the next connection.
- **Video** is the width of the picture for both eyes together: 1280, 1920 or 2560. Auto goes by what Android says about the decoder, which is
  often too little on old phones; on Android 6 the app expects twice as much. Take a smaller one if the picture stutters. The page shows the
  largest size. If the phone decodes larger pictures in H.265 than in H.264, it shows both, and the PC takes the larger one if its GPU encodes that. What the decoder says is in the log: `adb logcat -s PcVideo`.
- **Wi-Fi:** connect the cable once and choose **Set up Wi-Fi** in the menu. Then pull the cable: the phone finds the PC in the same network by itself, also
  later. It asks for 1280 pixels in width and half the frames (30 a second on a 60 Hz screen), and Video changes the width. The head still
  moves the picture at the screen's rate. **Wi-Fi: on** turns it off, which goes back to the cable. A cable plugged in meanwhile only charges.
  Use 5 GHz if the PC and phone can. The connection is encrypted, and each side only accepts the other. Not run on a phone yet.
- If you connect a PC while you do something else in VR, you only get a message, and the button reads "PC ready".
- There is no sound from the PC and no rumble.
- Debug builds also listen on 127.0.0.1:5000 once PC VR was opened, for development: `adb forward tcp:5000 tcp:5000`, then
  `opencardboardlink --port 5000`. Any app on the phone can connect there. Release builds do not listen.

## Popups and notifications

While VR is open it covers everything Android draws on the phone's screen, and shows it in VR instead:

- **Notifications** come up above the middle of your view for 10 seconds, with their buttons. Calls and alarms stay until they end.
  Those that Android would show silently, and ongoing ones such as music, are only listed. Do Not Disturb is respected.
- **Alerts** on the bar lists all notifications, to open, answer or dismiss them.
- **Dialogs and system prompts** appear as a panel with their text and buttons, such as "App has stopped", a low battery or a permission
  request. Use the pointer, the D-pad and Select, or gaze. Back or X closes one.
- **Short messages** (toasts) appear above the bottom bar.
- **Calls, alarms and apps that open by themselves** get an app window on Android 6 and 7. On later versions they are shown as text and buttons.

Home, recent apps and the power button bring back the phone's normal screen. Apps and calls that open there stay there. If
app windows are open and the helper runs, the controller's Home button returns to VR; its other buttons do nothing until then.

The [helper](#helper) turns this on when VR opens and off when it closes. Without the helper, turn on both in Android's settings:

- Accessibility > **OpenCardboardLink popups**
- Notification access > **OpenCardboardLink notifications**

Turned on by hand they stay on, but do nothing while VR is closed. They read the text of notifications and of what is on the
phone's screen. It is only shown in VR: nothing is stored or sent. If one of them is off, popups stay on the phone's screen.

## VR apps

Apps made for VR open on the whole screen instead of in a window. They carry a **VR** badge in the app grid.

- **Found by themselves:** apps whose manifest names Cardboard, Daydream, Gear VR or OpenXR, also those without a
  launcher icon. Being found does not mean that an app works: many Gear VR and OpenXR apps need their own headset.
- **Settings > VR apps** changes this for any app. Select an app to turn its badge on or off. Turn it off for an app that
  can use VR but that you want in a window.
- **Return** with PS on a DualSense, Home on a Joy-Con, the Mode or Guide button of another gamepad, or the button you
  bound to Home. Options stays with the
  app. The phone's own Home button also returns, and so does closing the app; both take about a second.
- The app stays open in the background, so opening it again continues where you were, unless Android has closed it.
- Opening one closes your app windows. You are asked first.

Returning needs the [helper](#helper), started with root or ADB. Without it VR apps open after a warning, and
no controller button brings you back. In a VR app, buttons do what Android and the app make of them. It also sees the
press that leaves it.

## App windows

Open an app, press Home, and open another: they stand side by side, up to six.

- **Move a window:** select the arrows in its title, then push the stick or D-pad, or turn your head. Select or Back drops
  it. On a DualSense you can also hold L2 and move the right stick or turn your head; that takes the window under the
  pointer or, with no pointer, the one you look at.
- **Pointer without a right stick:** look at the pointer button in a window's title or the browser's toolbar and press
  Select. The stick or D-pad then moves the pointer, faster the longer you hold it. Select presses; hold it to drag or
  scroll. Select the button again to turn it off. In menus and popups the stick still moves the highlight.
- **Buttons** act on that same window. The one with the blue title is in front.
- **Type:** press Square, or select the keyboard button in the title. See [Keyboard](#keyboard).
- **Bring back:** select **Bring here** on the bar to line up all windows in front of you.
- **Close:** point or look at the X in the title and select it. Exit VR closes all apps.
- **Home** switches between the windows and the app menu. Choosing an app that is already open brings it forward.
- **New windows** (Android 6 and 7): when an app opens something separately, such as a link in another app, it gets
  its own window instead of covering VR. It is restarted once on the way there.

### Window size and layouts

The **Size** button in a window's title switches between small, normal and large. Text keeps its size; the app shows more or less.
The app opens in that size next time.

**Quick > Window layouts > Save windows** keeps the open apps with their places and sizes, up to 12 layouts, named after their
apps. Select one to open or delete it. Opening it closes windows that are not part of it; the page lists them first. Apps start
fresh: only the windows are saved, not what was open in them.

### Keyboard

Select a text field in the app first, then open the keyboard. It takes the place of the bottom bar and types into the
window in front (blue title). To type in another window, select it: the keyboard follows.

- **Press keys** with the pointer and R2 or Cross, by moving the highlight with the D-pad or stick and pressing
  Select, or by looking at a key and tapping the screen.
- **#+=** shows more symbols. Shift stays on until you press it again.
- **Close it** with Hide, Square or Back. While it is open, the D-pad moves between keys and does not reach the app.

It sends key presses, so it types only the letters, digits and symbols of a US keyboard: no accents or emoji. An app that
ignores hardware keyboards will ignore it. It needs the helper.

### After a crash or restart

If VR ends without **Exit VR** (a crash, a restart, or Android closing it), it offers to open the same app windows again,
in the same places. It offers this too if the helper stops while VR is open.

- Apps start fresh: the window returns, not what was open in it. A window that another app had opened returns at its app's
  start screen, or not at all if the app has none.
- The offer returns when you press Home, until you answer it, open an app or exit VR.
- Apps open one after another. One that does not open within 30 seconds is skipped, and one that ends VR twice while
  reopening is no longer offered.
- It also offers this if Android ends screen capture, such as when another app starts to record or cast.
- It needs the helper, and up to Android 13 may ask for screen capture first.

## Start with phone

**Settings > Start with phone** opens VR when the phone starts. It is off by default.

- A PIN, pattern or password must still be entered on the phone.
- After a force stop, open the app once by hand.
- On Android 10 and later, allow **Display over other apps** for OpenCardboardLink in Android's settings. Otherwise you
  only get a notification to tap. Android 13 and later may hide that until you allow notifications.
- Some phone makers block apps from starting this way.

## Helper

Opening and controlling other apps needs a privileged helper process.

- **Rooted:** grant the root prompt and it starts by itself. **Required on Android 6 and 7.**
- **ADB (Android 8+):** keep this running:

```bash
adb shell 'p=$(pm path org.opencardboardlink); CLASSPATH=${p#package:} app_process /system/bin org.opencardboardlink.Helper'
```

Shizuku's `rish` should be able to run the same command (untested). After an app update, a rooted phone
replaces the old helper by itself; with ADB, run the command again.

## Controls

### DualSense (PS5)

Hold Create + PS until the light bar blinks, then pair over Bluetooth. No setup needed.

| Input | Action |
| --- | --- |
| D-pad or left stick | Move; in the browser, up and down scroll |
| Cross | Select; in apps, taps at the pointer while it is visible |
| Circle | Back |
| Options or PS | Home: switch between app windows and the menu. In a [VR app](#vr-apps), only PS returns |
| Triangle | In the app grid: add or remove a favorite. In apps: switch between portrait and landscape |
| Square | In the app grid: open or close search. In apps: open or close the keyboard |
| Right stick press (R3) | Recenter |
| L1, R1 | Volume down, up |
| Touchpad | In Settings: move the lens correction slider. In Quick: move the highlighted slider (not on older phones, see above) |
| Right stick | Move the pointer (menus, apps and browser) |
| L2 | In apps: hold to move a window |
| R2 | Select in menus, at the pointer if it is shown; in apps and browser, tap at the pointer, or hold and move the stick to drag |

In apps, the first R2 pull only shows the pointer. Many apps ignore the D-pad, so use the pointer for those.
The app pointer needs the helper and does not work on Android 8.0.
Without the helper, Android may keep the PS button for itself.

### Joy-Con and other gamepads

Pair over Bluetooth, press a button, then follow the prompts to bind Up, Down, Left, Right, Select, Back,
Home and Rotate. A push that is not quite straight counts once. A button that is used already is not taken again; for
Back, Home and Rotate, pressing it twice skips that action. Canceling keeps the layout you had. Redo it under Settings > Controllers > Controller setup, which also overrides the DualSense defaults.
To point and to move windows, see [App windows](#app-windows). A right stick that you did not bind moves the pointer at any
time. A single Joy-Con has one stick, so use the pointer button there. Gamepads need the [helper](#helper) to control app
windows. If some buttons do nothing while it runs, make the layout again.

**Joy-Con motion** (on by default, works on a Galaxy Note 4): hold a Joy-Con like a remote, buttons up, and swing it to show a
ray. Select presses what it points at, and holding Select drags. With two Joy-Cons both have a ray: the pointer follows the bright
one, and pressing any button of the other hands it over, and so does swinging the other while the first is still. Blue and red models float where your hands may be. That place is a
guess from how the Joy-Cons are turned: moving a hand without turning it changes nothing. They disappear when unused for 30 seconds. Any direction returns to the highlight; on a web page, up and
down scroll instead. Click the stick to recenter, unless you bound that button. On phones whose kernel has the Nintendo driver,
use Minus or Plus. Put the controller down to hide the ray. It senses rotation only, so left and right drift slowly: recenter then. Laying it down for a few seconds
makes the drift smaller, and so does a good connection: turns made while reports are lost are only estimated. It needs the
helper, and on most phones probably root. It is off while a VR app runs. Switch it off under **Settings > Controllers**.

In a [3D home](#your-own-3d-home), the right Joy-Con's stick moves you while its ray shows. Use the left stick for menus.

**Joy-Cons on Android 11 and older:** a Joy-Con blinks until it is told which player it is, which Android leaves out. The app
does that itself, also without the helper: the first light stays on for a left one, the second for a right one. The helper keeps a Joy-Con
reporting all the time, also with motion switched off. On a Galaxy Note 4 with Android 6 the blinking stops, but at first only about 3 of 66 reports a
second arrived, so presses were lost and motion hardly moved. The likely cause is that Android 10 and older save Bluetooth power
on a connection they have not written to for 30 seconds. With both of these, buttons and motion work well there (2026-12-30):
- The app writes to each Joy-Con every other second while VR is open. A connection that is slow already stays so, so turn the
  Joy-Con off and on after opening VR.
- On Android 6, **Settings > Controllers > Fix Joy-Cons** turns that power saving off for all paired Joy-Cons and Pro Controllers. It
  needs the helper with root, and restarts Bluetooth. It lasts until the Joy-Con is paired again. A Galaxy Note 4 with Android 6 does this by
  itself when a paired Joy-Con needs it (not tried yet): Bluetooth restarts once, then press a button on the Joy-Con.

If something stays wrong, a message says what the helper received from the Joy-Con, and it tries again every 30 seconds.

## Troubleshooting

| Problem | Try |
| --- | --- |
| "No helper" above the app grid | Start the helper; on Android 6 or 7 check that root was granted |
| Joy-Con keeps blinking in VR | Turn Bluetooth off and on and press a button on the Joy-Con. If it still blinks, Android refuses the app's commands |
| Joy-Con has no ray | Wait for "is ready" above the bar, then swing it. If a message says that pointing is not possible, switch Joy-Con motion off and on to try again |
| The ray no longer points where the Joy-Con does | Click the stick to recenter. If it goes on, lay the Joy-Con down for a few seconds, and look for "Weak connection" |
| "Weak connection", lost presses or slow motion | Turn the Joy-Con off (small round button on its side) and on again while VR is open. On Android 6 with root, use Settings > Controllers > Fix Joy-Cons |
| App screen stays blank | Close it with the X and open it again; read any message above the bottom bar |
| "Old helper running" | Start the helper again, or restart the phone |
| Taps or typing do nothing | Look for "Touch failed" or "Typing failed" above the bottom bar or keyboard |
| The keyboard types nowhere, or in another app | Select the text field first. Read the message above the keyboard. If it names another app, close that one |
| "Screen permission denied" | Open an app again and accept the prompt |
| "No safe connection to GitHub" in the marketplace | Check the date and time of the phone |
| An app from the marketplace "was not installed" | The message says why. If the one on the phone is from someone else, uninstall that first |
| "Allow storage in Android's settings" | Android settings > Apps > OpenCardboardLink > Permissions |
| Popups or notifications still cover VR | Check that the helper runs, or turn on both services under [Popups and notifications](#popups-and-notifications) |
| Menus face the wrong way | Look ahead and recenter, or select **Bring here** |

## Known limits

- Photos and videos: files Android has not listed are missing, and 360 data inside video files is not read. The second eye hidden in
  VR180 and Cardboard Camera photos is not used. Before Android 8, winding lands on an earlier key frame. Large videos may be too
  much for the phone.
- The marketplace has only been compiled and unit tested, not run on a device. The certificates for GitHub that Android 6 lacks come
  with the app.
- Opening VR apps and returning from them has only been compiled and unit tested, not run on a device.
- Popups and notifications in VR have only been compiled and unit tested, not run on a device. The way it works was checked against
  the source of stock Android 6 and 14; Samsung's version may differ.
- Popups are shown as text and buttons, without pictures. Text cannot be typed into them, and notifications cannot be replied to with text.
- While a [VR app](#vr-apps) runs, popups and notifications appear over it as usual. So do Android's prompts until the helper has started.
- On Android 8 and later, **Open** on a notification opens the app itself, not the message.
- Without the helper, a popup on the phone's screen takes the controller's buttons. Use gaze or tap for it.
- If the helper is stopped by force, the two services stay on in Android's settings. They do nothing while VR is closed.
- After the phone's Home, an app that has a VR window may open in that window and not on the phone's screen. Close its
  window first. Without open app windows, no controller button returns to VR.
- The theatre's light does not follow the video. It has not been tried on a phone, and neither has the ad blocker.
- Date and time fields inside embedded frames of a page cannot be filled in.
- Up to Android 13, if Android closes OpenCardboardLink while a VR app runs, opening an app window asks for screen capture again.
- The menus, app search and favorites, reopening windows, start with phone, battery and heat warnings, file picker, browser, environment, sound, lens correction, viewer profiles and head tracking prediction have only been compiled and unit tested, not run on a device.
- Head tracking is rotation only. Without a rotation sensor it combines the gyroscope and accelerometer and slowly drifts
  sideways: recenter when needed. Without a gyroscope it is slow and shaky, and VR says so.
- Viewer profiles rely on the screen size that the phone reports, which can be wrong. Color fringes are not corrected.
- On Android 14 and later, app windows open without the screen capture prompt. This was only checked against Android's
  source, not run on a device.
- On Android 15 and later, Android may hide sensitive notification text, such as one-time codes.
- App windows and their keyboard have not been confirmed to work on a device. Android may pause apps that are not in front, so a video can stop.
- A window that opens separately restarts, so it can lose what it had loaded. Files shared to it may not open.
- After a crash, apps that you choose not to reopen may still run on the phone's own screen.
- On Android 8 and later, an app that closes itself leaves an empty window, and separate windows are not caught.
- With the pointer on, the D-pad does not scroll the browser: hold Select and drag, or use the toolbar's arrows.
- On Android 6 and 7, with three or more windows, typing or pressing buttons in a later one hides and pauses some of the
  earlier ones until you select them. They may stay paused until you use them.
- On Android 8 and 9, keys may reach only the window opened first. Close the earlier ones to type in a later one.
- Opening an app force-stops it first. Touch is one finger, so there is no pinch zoom.
- The sound is an MP3, which may leave a short gap each time it loops.
