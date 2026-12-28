# Architecture

This describes the code that exists. The planned PC side is described in [AGENTS.md](../AGENTS.md).

## Parts

There are two processes on the phone:

- **The app** renders VR, draws the menus, runs the browser and owns the virtual displays.
- **The helper** (`Helper.kt`, started with root or ADB) reads controllers, launches apps and injects input.

Sources are in `android/app/src/main/java/org/opencardboardlink/`.

| File | Role |
| --- | --- |
| `MainActivity.kt` | Pages, input handling, gaze, sensors, sound, app launching |
| `VrRenderer.kt` | Stereo OpenGL ES scene: environment, curved panels, pointer, reticle |
| `UiPainter.kt` | Draws the menu and bottom bar into bitmaps |
| `Ui.kt` | Panel geometry and hit testing, D-pad navigation, dwell timer, address parsing |
| `Files.kt` | File picker listing, safe file replacement, image sizing |
| `Backdrop.kt` | Loads and imports the background image and sound |
| `Setup.kt` | First-run setup steps, root check result and its message |
| `Lens.kt` | Lens correction math and the slider that adjusts it |
| `Browser.kt` | WebView, toolbar, keyboard and downloads list on a private virtual display |
| `Downloads.kt` | Saves browser files with Android's DownloadManager |
| `DownloadInfo.kt` | Download file names and status text |
| `Helper.kt` | Privileged process |
| `DualSense.kt` | DualSense button and axis mapping, shared by both processes |
| `Controls.kt` | The actions controllers can be bound to, and Joy-Con stick detection |
| `Pointer.kt` | Stick-driven pointer |
| `Pose.kt` | Sensor rotation to view matrix |

## Rendering

The world has +x right, +y up and -z forward. The environment is an equirectangular image on a sphere that
turns with the head and has no eye offset. A background the user picks is converted to that form and copied to
private storage on a separate file thread. Menus, the browser and apps are on cylinders around the viewer
(`Curved`), so a gaze ray or a pointer position converts directly to panel coordinates.

Menus are redrawn on the main thread only when something changes, and the GL thread uploads the new bitmap.
Apps and the browser each draw into a `SurfaceTexture` through a virtual display.

With lens correction on, each eye is drawn into an off-screen image with a wider view, then onto its half of the
screen through a 32 by 32 mesh (`Lens.mesh`) that squeezes the edges. The middle keeps its size, and the corners the
image does not reach are black. The strength scales the Cardboard v1 coefficients, which are the default (50%). At 0,
or if the GPU cannot draw into the image, the eyes are drawn straight to the screen.

## Input

Gaze, tap and controllers all end in the same `Tile` callbacks or in a touch at display coordinates.

Gaze moves the highlight only while gaze select is on, which first-run setup forces. A tap still selects what is
under the center dot. After a gaze selection the gaze must leave that spot before it can select again.

- The browser is the app's own window, so touches are dispatched to it directly.
- Other apps need the helper to inject keys and touches, using hidden Android APIs that differ by version
  (see the comments in `Helper.kt`).

## Helper protocol

A line-based text protocol on `127.0.0.1:38917`. The helper accepts only connections from the app's user ID.

| Direction | Line | Meaning |
| --- | --- | --- |
| App to helper | `L <display> <component>` | Launch an app |
| | `K <keycode>` | Send a key |
| | `T <action> <x> <y>` | Touch |
| | `H` | Close the app and return to VR |
| Helper to app | `B <token>` | Button pressed |
| | `R <0 or 1>` | R2 released or pressed |
| | `P <x> <y>` | Right stick position |
| | `U` | A button, D-pad or stick was released |
| | `D <x>` | Touchpad swipe, as a fraction of its width |
| | `S <text>` | Status message |

This is separate from the planned OCL Protocol for PC streaming.

## Lifecycle

While an app is open the activity may be paused or unfocused, so sensors, the helper connection and rendering
stop only when the activity is stopped with no app open. Ambient sound plays only while the activity is
resumed and no app is open.

## Tests

JUnit tests in `android/app/src/test/` cover pose math, the pointer, DualSense and Joy-Con detection, lens correction,
download names and status, the setup logic in `Setup.kt`, the file logic in `Files.kt` and the menu logic in
`Ui.kt`. Rendering, the browser and the helper have no automated tests.
