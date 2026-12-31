# Architecture

This describes the Android client. The PC side is described in [linux/README.md](../linux/README.md) and [windows/README.md](../windows/README.md).

## Parts

There are two processes on the phone:

- **The app** renders VR, draws the menus, runs the browser and owns the virtual displays.
- **The helper** (`Helper.kt`, started with root or ADB) reads controllers, launches apps and injects input.

Sources are in `android/app/src/main/java/org/opencardboardlink/`.

| File | Role |
| --- | --- |
| `MainActivity.kt` | Pages, input handling, gaze, sensors, sound, app launching |
| `VrRenderer.kt` | Stereo OpenGL ES scene: environment, curved panels, pointer, reticle |
| `UiPainter.kt` | Draws the menu, bottom bar and window titles into bitmaps |
| `Ui.kt` | Panel geometry and hit testing, D-pad navigation, dwell timer, address parsing |
| `Covers.kt` | Invisible and opaque activities that keep keys away from a window |
| `Keyboard.kt` | Keys and layout of the keyboard for app windows |
| `Library.kt` | What the app grid shows: filter, search ranking, favorites, recent apps and pages |
| `Workspace.kt` | Placement, layout and dragging of app windows, the pointer among them, and how the bottom bar follows the view |
| `Quick.kt` | Quick settings: brightness and volume steps, the timer, and the panel's tiles |
| `Music.kt` | Follows and controls other apps' players through the notification listener, and the timer's sound |
| `Layouts.kt` | Window sizes, saved layouts and their format, and what opening one closes, moves and opens |
| `Session.kt` | Which windows to offer again after VR ended uncleanly, reopening them one at a time, and how to start with the phone |
| `BootReceiver.kt` | Opens VR, or shows a notification, when the phone starts |
| `Tasks.kt` | Decides which Android tasks need a window |
| `VrApps.kt` | Which manifests are for VR, which buttons leave a VR app, and when one has ended |
| `Alerts.kt` | What popups and notifications show, when they come up, and their layout |
| `Popups.kt` | Accessibility service: reads popups, and gives VR its window above everything |
| `Notices.kt` | Notification listener |
| `Files.kt` | File picker listing, safe file replacement, image sizing |
| `Backdrop.kt` | Loads and imports the background image and sound |
| `Scenes.kt` | The built-in surroundings, drawn row by row as a 360 picture, and the stored choice |
| `Setup.kt` | First-run setup steps, root check result and its message |
| `Lens.kt` | Lens correction math and the slider that adjusts it |
| `Viewer.kt` | Viewer measurements, reading Google's formats, and the view and lens mesh for each eye |
| `Tabs.kt` | Browser tabs: limits, new windows, which stay loaded, file format and the text of the list |
| `Market.kt` | Marketplace: reading the catalog, which addresses are allowed, filters, search and texts |
| `MarketStore.kt` | Marketplace: catalog, icons, downloads and installing |
| `Media.kt` | Photos and videos: lists, format guess, remembered formats and places, winding, buttons |
| `MediaLibrary.kt` | Android's media list, thumbnails, reading photos |
| `Projection.kt` | Panels, sphere parts and each eye's part of a frame |
| `Player.kt` | MediaPlayer, seeking, audio focus |
| `MediaScene.kt` | Draws the photo or video |
| `PcVr.kt` | PC VR: finds the PC, holds picture and session |
| `PcSession.kt` | One connection after another, bitrate, head and hands |
| `Ocl.kt`, `PcLink.kt`, `PcStream.kt`, `PcTypes.kt` | OCL Protocol: messages, session, USB and TCP streams, shared types |
| `PcUsb.kt`, `PcAttached.kt` | USB accessory, permission, and the PC being plugged in |
| `PcWifi.kt`, `PcPairing.kt` | Wi-Fi: finding the paired PC and connecting with TLS. The phone never listens. The key is in a private file that is not backed up |
| `PcVideo.kt`, `PcFrames.kt`, `PcScene.kt` | Decoding, which frame to show, and turning it to the head |
| `PcInput.kt` | Head rotation and controllers for the PC |
| `PcPage.kt` | The PC VR page: states, texts and buttons |
| `Browser.kt` | WebViews, one for each loaded tab, toolbar, keyboard and downloads list on a private virtual display |
| `Bookmarks.kt` | Bookmarks and history lists, their limits and file format, and which web addresses are this phone itself |
| `AdBlock.kt` | Ad and tracker list, and what a page may load |
| `Theatre.kt` | Cinema for full-screen web video: scene change, bottom bar and dots, room geometry |
| `Motion.kt` | Joy-Con motion: reading reports, calibration, fusion, and the pointing of all Joy-Cons (`Beam`). `MainActivity.followBeam` places the pointer once per frame while `Beam.on` |
| `JoyConRadio.kt` | Commands to Joy-Cons through Android's hidden `sendData`, up to Android 11, and their player lights |
| `JoyConPairing.kt` | Edits what Android 6 saved about paired Joy-Cons, so that it does not slow them down (sniff subrating). The app turns Bluetooth off, the helper changes `bt_config.conf` as root, the app turns Bluetooth on |
| `Hands.kt` | Where the hands are drawn: an assumed arm (`Arms`, like `linux/joycon/src/arms.cpp`), the turn of the models and the rays |
| `JoyConModel.kt`, `HandScene.kt` | The shape of the Joy-Con models, and drawing them |
| `HomeFiles.kt`, `Gltf.kt`, `Ktx.kt`, `Json.kt` | [Custom homes](HOMES.md): unpacking and reading them. Files from outside, so all sizes are checked |
| `HomeScene.kt`, `HomeSound.kt` | Drawing a home, loaded a little per frame, and stereo from a Quest home's surround sound |
| `Teleport.kt` | Where the user is in a home, the teleport beam and what it hits. The scene always stays around the user's eyes, and the home is moved |
| `Downloads.kt` | Saves browser files with Android's DownloadManager, and shows finished ones with Android's own views. Redirects of downloads with cookies are followed in the app first, as DownloadManager would send the cookies to every site on the way |
| `DownloadInfo.kt` | Download file names and status text |
| `Helper.kt` | Privileged process |
| `DualSense.kt` | DualSense button and axis mapping, shared by both processes |
| `Controls.kt` | The actions controllers can be bound to, reading of Joy-Cons and gamepads, the directions as a pointer (`Steering`), and making a button layout (`LayoutMaker`) |
| `Pointer.kt` | Stick-driven pointer in the browser |
| `Pose.kt` | Sensor rotation to view matrix |
| `Tracking.kt` | Sensor choice, fusion for phones without a rotation sensor, prediction, tracking quality, and restarting silent sensors |
| `Status.kt` | Battery, heat and connection warnings, the status below the clock, and the eye image size when hot or slow |

## Rendering

The world has +x right, +y up and -z forward. The environment is an equirectangular image on a sphere that
turns with the head and has no eye offset. A background the user picks is converted to that form and copied to
private storage on a separate file thread. Menus, the browser and apps are on parts of vertical cylinders
(`Curved`). The menu, browser and landscape windows curve more than a circle around the viewer (`WIDE_BEND`). The viewer is inside every cylinder, so a gaze ray or a pointer position converts directly to panel coordinates.

The bottom bar and the menu each have a yaw of their own. The bar (`Follower`) rests until the view passes its side,
then glides until it is centered. The menu and browser stay where they are, but one that would open out of view opens above the bar.

Favorites and recent apps are kept in the `library` preferences, one component per line. A saved app is dropped only when
Android no longer knows its package.

Menus are redrawn on the main thread only when something changes, and the GL thread uploads the new bitmap.
Each app window and the browser draw into their own `SurfaceTexture` through their own virtual display.

The theatre is one static vertex buffer with two baked colors per vertex, for the room's lamps and for the light of the
screen. It has no depth buffer: the viewer turns but never moves, so its triangles are stored from far to near and faces
that look away are left out. Anything added to the room must keep that order; `TheatreTest` checks it. Pointer, gaze and
taps use `THEATRE_SCREEN` instead of `WINDOW_SHAPE` while the room is shown.

Up to Android 13 the app windows' displays come from a `MediaProjection`. From Android 14 on, a projection is good for one
display and Android asks again for the next. So there they are created with `DisplayManager` as public displays with only
their own content, which need no permission. No foreground service is needed: Android requires one only from apps that
target Android 10 or later.

With lens correction on, each eye is drawn into an off-screen image with a wider view, then onto its half of the
screen through a 32 by 32 mesh (`Lens.mesh`) that squeezes the edges. The middle keeps its size, and the corners the
image does not reach are black. The strength scales the Cardboard v1 coefficients, which are the default (50%). At 0,
or if the GPU cannot draw into the image, the eyes are drawn straight to the screen.

With a viewer chosen, `ViewerOptics` gives each eye its own off-center projection and mesh from the viewer's measurements
and the screen's size in meters, following the Cardboard SDK. The eyes are then as far apart as the lenses. Without one,
or if it does not fit the screen, `Lens` is used for both eyes. The browser does not open links that describe a viewer
(`Viewer.fromLink`): it asks whether to use it.

`MediaScene` draws 180 and 360 pictures without eye offset, in place of the environment. The player must have a new surface before the
old `SurfaceTexture` is released, or its decoder fails. A photo's bitmap is freed after upload and read again if the context is lost.

## Input

Gaze, tap and controllers all end in the same `Tile` callbacks or in a touch at display coordinates.

Gaze moves the highlight only while gaze select is on, which first-run setup forces. A tap still selects what is
under the center dot. After a gaze selection the gaze must leave that spot before it can select again.

- The browser is the app's own window, so touches are dispatched to it directly. WebView opens drop-down lists and the text
  selection toolbar in windows of their own, so each touch goes to the topmost window on the browser's display.
- Other apps need the helper to inject keys and touches, using hidden Android APIs that differ by version
  (see the comments in `Helper.kt`).

The helper gives gamepads the tokens that Android input gives (`k:96`, `x:1`), so one layout works with and without it.
`Steering` turns held directions into a stick position. A direction whose release never arrives ends after 12 seconds.

Android 6 shows its own keyboard only on the phone's screen, so app windows have one drawn by the VR scene. The helper
turns each character into key events for the window's display.

Before Android 10 there is one focused window for all displays. Android looks for it on the phone's screen first, then on
the other displays from the oldest. So the VR window refuses focus while apps are shown. Touches carry a display and do not depend on this.

To send keys to a window that was not opened first, the helper covers the ones before it (Android 6 and 7). Android
skips a display if the focused app lies above all its windows, so the first window gets an invisible cover that is
made the focused app. There is only one focused app, so further windows get an opaque cover, which hides and pauses
the app under it. The helper checks the covers before each key and removes those that are not needed.

Sensor events arrive on their own thread, so drawing the menus does not hold up head tracking. The renderer asks
`Tracker` for the head's rotation just before it draws. The gyroscope predicts it to when the frame should be seen: two
display frames ahead, and at most 50 ms from the last sample. That delay is an estimate, not measured. A nearly still head
is not predicted. Phones without a rotation sensor use the gyroscope and accelerometer, where left and right drift slowly,
or the accelerometer and magnetometer, which is slow and shaky. `TrackingHealth` decides when to say that tracking is lost or poor.

## App windows

Each open app is a window with its own virtual display, up to six. All stand on one cylinder around the viewer,
so a window's position is a yaw and a height. They form a centered row until the user drags one; after that,
nothing moves by itself and new windows take the nearest free spot. **Bring here** makes a row again,
above the bar, and everything glides there (`Glide`).

On Android 6 and 7 the helper puts one task on each display. Stock Android 6 opens every new task on the phone's
own screen, over VR, whichever display started it. So while VR is open the helper checks the task list
about three times a second. It asks the app for a window for each new task, or for an older one that now covers
VR. It then moves the task there and restarts it with the intent it was started with, because an activity keeps
drawing on the display it was created on. A window whose task is gone is closed.

On Android 8 and later the helper does not watch tasks, so new ones open wherever Android puts them.

A window's size changes its panel and its display's pixels alike, at the same density (`WindowSize`). Sizes are kept by package in the
`windowSizes` preferences, so they also survive a crash. Layouts are in the `layouts` preferences and hold windows in the format of
`Session`, with yaws counted from the middle of the row. `SessionKeeper.load` opens them one at a time, like windows after a crash.

## Marketplace

The catalog is `catalog.json` on the branch `published` of the marketplace repository. A workflow there writes it after each merge, from
what it read in the APKs. It is public and needs no account, server or GitHub API. The app accepts APKs only from that repository
and from GitHub releases, and only with the SHA-256 in the catalog.

GitHub's file server uses certificates from Let's Encrypt, whose root Android trusts only from 7.1.1 on. `res/raw/market_roots.pem` adds that
root and two that github.com uses, for the marketplace's own connections only.

To install, the app sends the helper `P <sha256> <file>`. The helper copies the file to `/data/local/tmp`, checks the copy, runs
`pm install -r` and answers `I ok` or `I <what Android said>`. Without a helper the app gives the file to a `PackageInstaller` session, and Android
asks the user.

## Browser tabs

Each loaded tab has its own WebView and `AdBlock`. `Tabs` decides what is open and showing, and `Browser.showTab` makes the screen
follow. WebViews are destroyed in a later message, never inside their own callbacks. A window opened by a page gets a new, unloaded
WebView, as Android requires. The start page always loads first, to measure the density; then the saved page follows.

## PC VR

The PC gets the measured head rotation and predicts by itself. It draws each frame for where the head will be, and the frame carries
that rotation. `PcScene` puts the frame on a flat surface in that direction and draws it for where the head is now, without eye
offset, black where the frame does not reach. The presentation time tells which rotation belongs to a picture. Everything is decoded
and the newest is shown.

`pc-read` reads and makes all calls to the picture, `pc-write` writes. Only the newest pose is kept, so tracking never waits. The
accessory file stays open until the cable is pulled, because closing it does not end a waiting read, and Android then refuses to open
it again. Leaving PC VR keeps the session in mode OWN. Out of sight it is PAUSED and the decoder is freed. A new connection starts
only after the one before has ended, because the picture can follow only one.

## Popups and notifications

Android draws dialogs, toasts, notifications and calls on the phone's screen. Two Android services in the app's
process bring them into VR. The helper adds them to Android's settings while it is connected and takes them out after
(`enableAlerts`), unless the user had turned them on.

- **The overlay:** while both services run, `MainActivity` moves its GL view out of the activity into a window of the type
  `TYPE_ACCESSIBILITY_OVERLAY`. From Android 6 on, that type lies above the status bar, dialogs, toasts and other apps, and
  Android still tells accessibility services which windows are under it. The window never takes the focus, so keys go
  where they went before. The move costs the graphics context, which the renderer restores as after a lost one.
- **Leaving:** Home, recent apps, screen off, opening a VR app and Exit VR put the view back into the activity. The activity can be
  stopped while the overlay is up, because something else is in front under it. VR then goes on.
- **Popups:** `PopupService` reads the windows on the phone's screen as text and buttons on a thread of its own. The status
  and navigation bars, launchers and apps that have a VR window are left out. Pressing a button in VR clicks the real one.
- **Toasts** arrive as accessibility events and appear above the bottom bar.
- **Notifications** come from `NoticeService`. Whether one comes up is decided in `Alerts.comesUp`.
- **Whole screens**, such as a call, an alarm or what a notification opens, are new tasks. On Android 6 and 7 the helper gives them a
  window, also while no other is open. Elsewhere they are shown as text and buttons like a dialog.

A popup or notification is one panel in front of the windows (`PopupLayout`). A popup has the highlight until it is gone; a
notification only reacts to the pointer and the gaze.

After the phone's Home the helper asks for no windows. Tasks opened meanwhile count as old ones, so they get a window only
if they cover VR.

### Reopening windows

`SessionKeeper` saves the windows in the `session` preferences one second after the last change. Exit VR empties them, so
a session found at the start means that VR ended some other way. While an offer is unanswered nothing is saved, so a
window that opens by itself does not replace it.

Reopening waits for the helper, then for `canOpenWindows`, then opens one app at a time. The app being opened is saved
first: if VR or the helper ends then, that counts against it, and after two such failures it is dropped. There is one
saved window per package, because opening an app stops its other windows.

## VR apps

An app that draws its own VR gets the phone's screen. `MainActivity` finds such apps by the categories of their
activities, their required features and their meta-data; the user's own choices are kept in the `vrApps` preferences.

Android stops the VR activity while such an app runs, and it disconnects from the helper. The helper goes on alone:

- It gives up its exclusive hold on the controllers, so Android passes them to the app, and only listens for PS or Home.
  It returns when the button is released, so that Android sees the release too. The DualSense touchpad stays held.
- Twice a second it asks Android which app is in front. A launcher or VR itself, twice in a row, means that the
  phone's Home was pressed or the app closed (`VrApps.Watch`).
- It then starts the VR activity, which connects again and gets the controllers back.

## Helper protocol

This is separate from [OCL Protocol](PROTOCOL.md), which the app speaks with the PC.

A line-based text protocol on `127.0.0.1:38917`. The helper accepts only connections from the app's user ID.
Its first line names the build it was started from. The helper outlives app updates, so the app replaces one from
another build.

| Direction | Line | Meaning |
| --- | --- | --- |
| App to helper | `H` | First line. The helper closes a connection that starts with anything else, such as a request from a web page in the VR browser, which has the app's user ID too |
| App to helper | `Z <0 or 1>` | Joy-Con motion off or on. Off for each new connection |
| App to helper | `R ?` | Is a saved Joy-Con pairing not fixed yet? Asked on a Galaxy Note 4 with Android 6. Without root there is no answer |
| Helper to app | `K 1` | Yes. The app then goes on as after Fix Joy-Cons |
| App to helper | `R` | Bluetooth is off: change the saved Joy-Con pairings. Answered with `S` and `K` |
| Helper to app | `K` | Done with the saved pairings, or failed: Bluetooth may be turned on |
| Helper to app | `H <LEFT, RIGHT or PRO> <hex>` | A command for a Joy-Con that the app sends. Up to Android 11 a write to the raw device leaves as SET_REPORT on the control channel, which Joy-Cons may ignore. Without an answer the helper writes it itself. It keeps the raw devices open as long as they exist, as closing one can make Android drop the controller's input |
| Helper to app | `Z <controller> <yaw> <pitch> <roll>` | Where a Joy-Con points, in radians. Right, up and tilted to the right are positive. Without the angles: its motion ended |
| | `V <0 or 1>` | VR went out of sight, or came back. Meanwhile new tasks stay on the phone's screen |
| | `M` | Bring VR to the front |
| | `L <display> <component>` | Launch an app |
| | `W <display> <task>` | Move a task to a display; display 0 closes the task instead |
| | `F <display>` | Give a window the keys |
| | `K <display> <keycode>` | Send a key |
| | `I <display> <character>` | Type a character, given as its ASCII code |
| | `A <display>` | Point the keys at a window, and warn if that fails |
| | `T <display> <action> <x> <y>` | Touch |
| | `O <component> <launchers> <buttons...>` | Close all windows and open a VR app. Launcher packages are separated by commas; buttons are tokens that return |
| | `C <display>` | Close a window |
| | `Q` | Close all windows, on leaving VR |
| Helper to app | `V <build>` | First line: APK path and time |
| | `B <token>` | Button pressed |
| | `R <0 or 1>` | R2 released or pressed |
| | `G <0 or 1>` | L2 released or pressed |
| | `P <x> <y> [controller]` | Right stick position. The controller is named if its stick can be bound to something else |
| | `J <number>` | How many controllers the helper reads, sent when it changes |
| | `N <task> <package>` | A task needs a window |
| | `X <display>` | A window's app has closed |
| | `Y <display>` | A window's app has opened |
| | `E` | The VR app did not open |
| | `U [token]` | Released: a button's token without its value. Without a token everything is, as when a controller drops out |
| | `D <x>` | Touchpad swipe, as a fraction of its width |
| | `S <text>` | Status message or problem to show |

The helper answers only after it has cleaned up the last session, so the app waits 10 seconds and replaces it only after
three silent tries.

## Lifecycle

While an app is open the activity may be paused or unfocused, so sensors, the helper connection and rendering
stop only when the activity is stopped with no app open and no [overlay](#popups-and-notifications). Apps keep running behind the menus. Ambient sound
plays only while the activity is resumed and no app window is shown. If the last app window closes after the phone's Home,
work stops too. The activity handles configuration changes itself, as being recreated would close all app windows.

Brightness is set on the activity's window and on the overlay. An alarm sends a broadcast to the running app when the timer is up,
as no frames are drawn out of sight.

## Tests

JUnit tests in `android/app/src/test/` cover pose math, head prediction, sensor fusion, tracking quality, the pointer, controller detection and steering, lens correction, viewer profiles, bookmarks, the ad blocker, the theatre, Joy-Con motion, app search and favorites, saving and reopening windows, status and warnings,
window layout, the bar that follows the view, the keyboard, the choice of tasks that need a window or a cover, download names and status, the VR app logic in `VrApps.kt`, the popup and notification logic in `Alerts.kt`, the setup logic in `Setup.kt`, the
file logic in `Files.kt` and the menu logic in `Ui.kt`. Rendering, the browser, the helper and the two Android services have no automated tests.
