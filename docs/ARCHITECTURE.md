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
| `UiPainter.kt` | Draws the menu, bottom bar and window titles into bitmaps |
| `Ui.kt` | Panel geometry and hit testing, D-pad navigation, dwell timer, address parsing |
| `Workspace.kt` | Placement, layout and dragging of app windows, and the pointer among them |
| `Tasks.kt` | Decides which Android tasks need a window |
| `Browser.kt` | WebView, toolbar and keyboard on a private virtual display |
| `Helper.kt` | Privileged process |
| `DualSense.kt` | DualSense button and axis mapping, shared by both processes |
| `Controls.kt` | The actions controllers can be bound to |
| `Pointer.kt` | Stick-driven pointer in the browser |
| `Pose.kt` | Sensor rotation to view matrix |

## Rendering

The world has +x right, +y up and -z forward. The environment is an equirectangular image on a sphere that
turns with the head and has no eye offset. Menus, the browser and apps are on cylinders around the viewer
(`Curved`), so a gaze ray or a pointer position converts directly to panel coordinates.

Menus are redrawn on the main thread only when something changes, and the GL thread uploads the new bitmap.
Each app window and the browser draw into their own `SurfaceTexture` through their own virtual display.

## Input

Gaze, tap and controllers all end in the same `Tile` callbacks or in a touch at display coordinates.

- The browser is the app's own window, so touches are dispatched to it directly.
- Other apps need the helper to inject keys and touches, using hidden Android APIs that differ by version
  (see the comments in `Helper.kt`).

## App windows

Each open app is a window with its own virtual display, up to six. All stand on one cylinder around the viewer,
so a window's position is a yaw and a height. They form a centered row until the user drags one; after that,
nothing moves by itself and new windows take the nearest free spot.

On Android 6 and 7 the helper puts one task on each display. Stock Android 6 opens every new task on the phone's
own screen, over VR, whichever display started it. So while windows are open the helper checks the task list
about three times a second. It asks the app for a window for each new task, or for an older one that now covers
VR. It then moves the task there and restarts it with the intent it was started with, because an activity keeps
drawing on the display it was created on. A window whose task is gone is closed.

On Android 8 and later the helper does not watch tasks, so new ones open wherever Android puts them.

## Helper protocol

A line-based text protocol on `127.0.0.1:38917`. The helper accepts only connections from the app's user ID.

| Direction | Line | Meaning |
| --- | --- | --- |
| App to helper | `L <display> <component>` | Launch an app |
| | `W <display> <task>` | Move a task to a display; display 0 closes the task instead |
| | `F <display>` | Give a window the keys |
| | `K <display> <keycode>` | Send a key |
| | `T <display> <action> <x> <y>` | Touch |
| | `C <display>` | Close a window |
| | `Q` | Close all windows, on leaving VR |
| Helper to app | `B <token>` | Button pressed |
| | `R <0 or 1>` | R2 released or pressed |
| | `G <0 or 1>` | L2 released or pressed |
| | `P <x> <y>` | Right stick position |
| | `N <task> <package>` | A task needs a window |
| | `X <display>` | A window's app has closed |
| | `S <text>` | Status message |

This is separate from the planned OCL Protocol for PC streaming.

## Lifecycle

While an app is open the activity may be paused or unfocused, so sensors, the helper connection and rendering
stop only when the activity is stopped with no app open. Apps keep running behind the menus. Ambient sound
plays only while the activity is resumed and no app window is shown.

## Tests

JUnit tests in `android/app/src/test/` cover pose math, the pointer, DualSense mapping, window layout, the
choice of tasks that need a window, and the menu logic in `Ui.kt`. Rendering, the browser and the helper have no
automated tests.
