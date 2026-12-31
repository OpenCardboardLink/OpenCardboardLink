# AGENTS.md — OpenCardboardLink

This file defines the working rules for AI coding agents and human contributors working in the OpenCardboardLink repository. Follow it alongside the repository's README, design documents, module-specific instructions, and existing code.

## 1. Project mission

OpenCardboardLink is an open-source Android VR platform with two equally important operating modes:

1. **Standalone Android VR:** A supported Android phone runs OpenCardboardLink locally as a self-contained VR experience. The phone should normally remain inside a compatible phone-based headset. Users should be able to navigate a VR home environment, launch supported applications, use supported virtual-screen experiences, and access available controls without repeatedly removing the phone.
2. **PC VR streaming:** The same phone connects to a Linux or Windows PC and acts as a VR display and head-tracking endpoint for PC VR, initially targeting SteamVR.

Standalone VR is a core product, not a fallback or a temporary demo. PC VR is also a core product. Keep their execution paths separate where necessary while sharing suitable foundations such as rendering, tracking, input, viewer profiles, configuration, and device management.

Long-term research areas include additional tracking hardware, OpenXR integration, wireless PC streaming, and experimental compatibility with selected Meta Quest applications. These are not reasons to delay the core standalone or PC experiences.

## Current state (2026-12-30)

The sections below describe direction and rules. This one describes what exists. Update it when that changes.

**Built:** the Android client in `android/` (one Gradle module, `app`, version 1.0.0), and the Linux PC client with its SteamVR driver
in `linux/` ([guide](linux/README.md)). They talk through OCL Protocol ([docs/PROTOCOL.md](docs/PROTOCOL.md)).
- Kotlin and OpenGL ES 2.0, with no libraries beyond the Kotlin standard library. minSdk 23, targetSdk 23, compileSdk 35.
- Stereo VR home with a 360 environment and ambient sound, curved menus, icon bar that follows the view, app grid with search, favorites and recent apps, optional gaze selection (off by default).
- Four built-in surroundings drawn by the app (`Scenes.kt`), chosen in Settings > Background.
- Custom homes ([format](docs/HOMES.md)): glTF models or 360 pictures, and `scene.zip` of Quest homes, with teleport on the right Joy-Con (`HomeFiles.kt`, `Gltf.kt`, `HomeScene.kt`, `Teleport.kt`). Not run on a device.
- User-chosen background: JPG image and MP3 sound, picked from storage inside VR.
- Quick settings (`Quick.kt`, `Music.kt`): brightness, volume, music, timer. Window sizes and saved window layouts (`Layouts.kt`).
- Photos and videos of the phone (`Media.kt`, `Player.kt`, `MediaScene.kt`): flat, 3D, 180, 360.
- Marketplace (`Market.kt`, `MarketStore.kt`): catalog from the repository OpenCardboardLink/marketplace, installs through the helper or
  Android's installer. Not run on a device.
- WebView browser with tabs (restored after a restart), bookmarks, history, full-screen video and downloads on a private virtual display.
- 2D apps in up to six draggable windows, each on its own virtual display, controlled through a privileged helper (root, or ADB on Android 8+).
- VR apps (detected from the manifest, or chosen in Settings) open full screen; the helper returns on PS or Home.
- VR keyboard for app windows, which sends ASCII key events through the helper.
- Popups and notifications: an accessibility service and a notification listener show them in VR, and VR lies in an
  accessibility overlay above everything else Android draws. The helper turns both on while VR is open.
- First-run setup in VR: root check, controller question, controller layout. It runs with gaze on, and again after
  Settings > Reset settings.
- Joy-Con motion as rotation-only laser pointers, through the helper (`Motion.kt`). Two hands with a ray each and 3D models
  (`Hands.kt`, `JoyConModel.kt`, `HandScene.kt`), placed by an arm model and not measured. Up to Android 11 the app sends the commands and sets the player lights (`JoyConRadio.kt`).
- DualSense, Joy-Con and gamepad input, all of which can drive a pointer and move windows; 3DoF tracking with gyroscope prediction, recentering.
- Lens correction with one strength setting (`Lens.kt`), on by default. Viewer profiles (`Viewer.kt`): Cardboard v1 and v2,
  a Cardboard app's saved file, or a viewer link.
- App windows are offered again after a crash, restart or lost helper (`Session.kt`). Optional start with the phone
  (`BootReceiver.kt`), off by default.
- Battery, heat and connection status below the clock, with warnings (`Status.kt`). Lower eye image resolution when hot
  or slow, only with lens correction.
- PC VR (`Pc*.kt`, `Ocl.kt`): USB accessory or, once set up over the cable, Wi-Fi with TLS (`PcWifi.kt`, not run on a device), OCL Protocol, video, head and controllers, page.
- Windows client (`windows/`, [guide](windows/README.md)), experimental: the same client with a Direct3D 11 SteamVR driver. A Qt window (`linux/gui`) for status, setup and settings on both systems.
- Ad blocker in the browser (`AdBlock.kt`), and a virtual cinema for full-screen web video (`Theatre.kt`).
- A GitHub workflow runs the unit tests on pull requests.
- Releases: see [CONTRIBUTING.md](CONTRIBUTING.md#making-a-release-maintainers).

**Not built:** sound from the PC, rumble.

**Verified on hardware:** only showing an app and pointer taps with a DualSense on a rooted Galaxy Note 4
(Android 6.0.1), before the current menus. The current menus, app windows, VR apps, popups and notifications, setup, file picker, gaze, browser,
environment, sound, lens correction, viewer profiles, head tracking prediction, reopening
windows, battery and heat warnings, ad blocker, theatre, built-in surroundings, browser tabs, quick settings, window sizes and layouts, photos and videos, custom homes, marketplace, PC VR over Wi-Fi, and start with phone have not been run on any device. The Joy-Con player lights work on that phone (2026-12-30), and so do its buttons and motion since the fix for slow connections (`JoyConPairing.kt`, `JoyConRadio.kt`). Applying that fix by itself on a Note 4 has not been tried. The phone's PC connection code
was run against the real Linux client over TCP on one computer, and so was Wi-Fi with pairing and TLS. SteamVR's own picture
reached the Note 4 on 2026-12-30, at 1280x720. A game (The Lab) was seen too, then froze; the fix (PR 29), larger pictures and H.265 are not confirmed. Version 1.0.0 as a whole was not run on a phone. The Windows client was only tested on GitHub's Windows machines with a simulated phone and SteamVR, and the Qt window was not tried on a real desktop.

**Build and test**, from `android/`:

```bash
./gradlew testDebugUnitTest assembleDebug
```

**More:** [architecture](docs/ARCHITECTURE.md), [client guide](android/README.md), [contributing](CONTRIBUTING.md),
[history](docs/HISTORY.md).

**Decisions to keep unless a maintainer changes them:**
- targetSdk stays 23 (requested by the maintainer). Android 15+ refuses ordinary installation of such apps.
- Gaze navigation is unimportant (maintainer's call). The existing gaze selection is not a requirement for new features.
- Menus are drawn with Canvas into textures; Android views are used only inside the browser.
- Logic without Android dependencies lives in plain Kotlin files (`Ui.kt`, `Setup.kt`, `Files.kt`, `Lens.kt`, `Viewer.kt`, `Bookmarks.kt`, `Library.kt`, `Session.kt`, `Status.kt`, `AdBlock.kt`, `Theatre.kt`, `Motion.kt`, `Hands.kt`, `JoyConModel.kt`, `JoyConPairing.kt`, `Json.kt`, `HomeFiles.kt`, `Gltf.kt`, `Ktx.kt`, `Teleport.kt`, `Scenes.kt`, `Tabs.kt`, `Quick.kt`, `Layouts.kt`, `Market.kt`, `Media.kt`, `Projection.kt`, `Ocl.kt`, `PcTypes.kt`, `PcStream.kt`, `PcLink.kt`, `PcSession.kt`, `PcInput.kt`, `PcPage.kt`, `PcPairing.kt`, `PcFrames.kt`,
  `Workspace.kt`, `Keyboard.kt`, `Tasks.kt`, `Pointer.kt`, `Tracking.kt`, `DualSense.kt`, `Controls.kt`, `DownloadInfo.kt`, `VrApps.kt`, `Alerts.kt`) with tests.
- Bundled assets `bg.jpg` and `bg.mp3` are CC0. `adblock.txt` is MIT (Anudeep ND). Only add assets that may be redistributed.

## 2. Product principles

- **Phone stays in the headset:** Design normal navigation, app launching, settings, mode switching, and recovery for supported external input. Controllers come first; gaze is a low-priority extra.
- **Standalone works without a PC:** The standalone home environment and its core functions must not depend on a server, USB connection, or network.
- **No root required for the standard experience:** Prefer public Android APIs. Treat device-owner, kiosk, custom-ROM, manufacturer-specific, and system-level options as optional advanced paths.
- **Be honest about Android limitations:** An ordinary app cannot fully replace Android, control every system screen, force startup on every device, or capture and control every other app.
- **Be honest about tracking:** Phone IMU orientation provides 3DoF. Do not claim reliable 6DoF without an additional positional-tracking solution.
- **Compatibility is demonstrated, not assumed:** Test real devices, Android versions, USB chipsets, viewers, apps, and controllers. Document known limitations.
- **Modular architecture:** Keep platform-specific code behind interfaces and avoid coupling standalone mode to PC streaming or SteamVR.
- **Incremental, testable delivery:** Prefer small working milestones over broad, unfinished scaffolding.
- **Safety and comfort:** VR rendering must handle interruptions, tracking loss, thermal conditions, and safe return to ordinary phone use.

## 3. Before making changes

1. Inspect the existing repository structure, build files, README, and relevant source files before proposing or changing architecture.
2. Check for existing conventions and reuse them. Do not introduce a second framework, duplicate subsystem, or new dependency without a clear reason.
3. Read any module-level `AGENTS.md` files that apply to the files being changed.
4. Identify the smallest useful implementation that fits the current milestone.
5. If a requirement depends on an Android API, SteamVR/OpenVR interface, AOA behavior, or third-party library version, verify it against current official documentation and the project's configured dependency versions. Do not rely on remembered API signatures.
6. If the repository does not yet contain a subsystem, create only the minimum structure needed for the current task. Do not generate an entire speculative architecture unless explicitly requested.

Do not overwrite user changes, discard uncommitted work, or perform destructive Git operations. Do not silently change public interfaces or protocol formats.

## 4. Architecture boundaries

### Android application

The Android application is the phone-side product and owns Android lifecycle and system integration.

Expected responsibilities include:
- App startup, onboarding, permissions, and device capability detection.
- Standalone VR home and application launcher.
- VR settings, calibration, and recovery.
- Android app discovery and launching using supported package visibility APIs.
- Virtual-screen experiments and compatibility handling.
- Sensor access and head-pose production.
- Supported external input, with gaze as a low-priority extra.
- PC connection UI, USB transport, and incoming video playback.
- Persistent configuration and session restoration.

Use Kotlin for Android application and platform integration. Use C++/Android NDK only where native performance, shared code, or a required native API justifies it.

### Rendering

The renderer is a custom OpenGL ES renderer (`VrRenderer.kt`). Keep the renderer modular so it can display:
- Locally rendered standalone VR scenes.
- OpenCardboardLink-owned UI.
- Supported virtual application surfaces.
- Decoded PC stereo video.

Support left/right eye views, viewer-specific projection, lens distortion, display orientation, frame pacing, and low-performance configurations. Keep external video texture handling compatible with the renderer design.

Google Cardboard SDK components or viewer-profile data may be used where useful for calibration, projection, tracking, or distortion. Do not make the entire renderer depend on Cardboard SDK-specific assumptions. Do not replace the project's custom-renderer direction without an explicit architectural decision.

### Tracking

Provide a shared pose abstraction usable by standalone rendering and PC streaming.

Initial tracking:
- Android gyroscope, accelerometer, and rotation-vector sensor where available.
- 3DoF orientation: pitch, yaw, and roll.
- Timestamped pose updates.
- Recenter and calibration.
- Explicit coordinate-system conversion.
- Sensor availability and tracking-quality reporting.

Keep tracking independent from video queues. Video work must never block or delay pose delivery. Apply filtering or prediction only when its behavior can be tested and its latency trade-offs are understood.

Do not represent IMU-only orientation as positional tracking. Future 6DoF work may investigate ARCore, visual-inertial tracking, or external tracking systems behind a separate capability interface.

### Standalone experience

Standalone mode must run locally and remain useful with no PC connected.

Core direction:
- Stereoscopic VR home environment.
- App library with search, favorites, and recent apps where practical.
- Controller navigation as the main interaction method. Gaze selection is optional and low priority: keep it from getting in the way, but do not spend milestone work on it.
- Support for compatible Bluetooth controllers and other external input.
- Settings, calibration, battery/connection status, and recovery UI.
- A clear way to return to the VR home environment.
- App lifecycle and interruption recovery.

Treat ordinary Android apps as 2D virtual-screen content unless they provide their own VR/stereo behavior. Do not imply that launching an app guarantees it can be rendered inside the VR environment.

For virtual-screen support, prefer supported Android APIs and user-consented capture mechanisms. Android virtual displays, task embedding, cross-app capture, accessibility control, and system UI access can be restricted by OS version or privilege. Put these capabilities behind interfaces, check support at runtime, request consent where required, and provide clear fallbacks.

### Startup and persistent sessions

Aim for a power-on-to-VR experience where the device permits it, but never promise universal boot takeover.

Use supported lifecycle, boot, launcher-role, and foreground-execution mechanisms. Respect background execution limits, battery optimization, lock-screen behavior, permissions, and manufacturer restrictions. Device-owner/kiosk or custom-ROM integration may be documented as optional advanced configuration.

Persist enough state to recover safely after process death, restart, app interruption, or a PC disconnect. Do not use an endless background service as the sole foundation.

### PC server

The PC server is a standalone application and must not exist only as part of SteamVR.

The planned shared core is C++20 with CMake. Keep these responsibilities separable:
- Connection and device management.
- USB transport.
- Video capture and encoding.
- Tracking conversion, timing, and prediction.
- Controller input and pose publication.
- Configuration and diagnostics.

Linux is the primary PC platform. Windows is a supported secondary target. Put OS-specific USB and HID operations behind platform interfaces.

### SteamVR integration

Use a separate SteamVR driver based on Valve's OpenVR Driver API, subject to current API and runtime verification.

The driver is responsible for exposing a virtual HMD and, when implemented, virtual controllers. Investigate `IVRVirtualDisplay` as a possible initial final-compositor-frame path, but verify that it is available and appropriate for the target SteamVR versions before depending on it.

Keep the driver isolated from the main server. A failure in the driver should not corrupt shared configuration or unrelated server functions.

The initial PC headset target is 3DoF. Games requiring positional tracking will have limitations until an additional tracking solution exists.

### USB and OCL Protocol

AOA and OCL Protocol exist for Android, Linux and Windows (see `docs/PROTOCOL.md`). USB was tried with a Galaxy Note 4 and a Fedora PC, not on Windows. The app's localhost helper protocol (see `docs/ARCHITECTURE.md`) is separate from OCL Protocol.

The preferred initial wired connection is direct USB using Android Open Accessory Protocol (AOA), not USB tethering or a virtual IP network. ADB may be used for development and debugging but must not be a normal runtime requirement.

Planned platform implementations:
- Android: Android USB accessory APIs.
- Linux: libusb.
- Windows: libusb or a compatible Windows USB backend/driver such as WinUSB, after validation.

AOA support and performance vary by device, cable, and USB hardware. Detect unsupported devices and report actionable errors.

The binary protocol is named **OCL Protocol**. It must be versioned and validated. Planned message families include:
- `HELLO` / `HELLO_ACK`
- `DEVICE_INFO`
- `HMD_CONFIG`
- `HEAD_POSE`
- `CONTROLLER_POSE`
- `VIDEO_CONFIG`
- `VIDEO_FRAME`
- `PING` / `PONG`
- `CONFIG_UPDATE`
- `MODE_CHANGE`
- `APP_STATUS` where needed
- `DISCONNECT`

Packet framing should include a magic value, protocol version, message type, sequence number, timestamp, payload length, and payload. Validate all lengths and message types before parsing or allocating memory. Define byte order and serialization rules explicitly.

Use separate priority paths or queues for tracking/control and video. Tracking must not be queued behind large video transfers. Version protocol changes deliberately and document compatibility behavior.

### Controllers

Joy-Cons are an initial controller research target. For PC VR, connect them directly to the PC over Bluetooth where practical; the phone's USB headset connection should not be an unnecessary hop.

Support may include IMU samples, calibration, sensor fusion, button mapping, joystick input, and virtual controller poses. Gyroscope-derived orientation is rotational tracking, not accurate physical position. Use configurable fixed controller offsets until a real positional-tracking solution is available.

Keep controller support behind a general input abstraction so other Bluetooth controllers, keyboards, mice, and future tracking devices can be added.

### Future compatibility work

OpenXR, wireless streaming, 6DoF, and Meta Quest APK compatibility are future or experimental areas unless the current issue explicitly targets them.

Quest APKs may rely on Meta services, proprietary APIs, Quest hardware, OpenXR extensions, authentication, or controller tracking that a phone cannot reproduce. Never claim universal Quest compatibility. Keep experiments isolated from the stable standalone and PC paths and publish per-app results.

## 5. Technology direction

Use the repository's existing choices where already established. The intended direction is:

| Area | Preferred direction |
|---|---|
| Android app | Kotlin |
| Android UI/setup | Jetpack Compose for phone setup screens (none exist yet); Canvas-drawn panels in VR |
| Android native code | C++ / Android NDK when justified |
| Android graphics | OpenGL ES initially |
| Video decoding | Android MediaCodec |
| Android sensors | SensorManager |
| Viewer support | Configurable Cardboard-compatible profiles; Cardboard components where useful |
| Android USB | USB accessory APIs |
| PC core | C++20 |
| PC build | CMake |
| USB on PC | libusb / platform backend |
| Controller HID | HIDAPI, hidraw, or platform HID |
| Video encoding | FFmpeg and hardware encoder backends where appropriate |
| SteamVR | OpenVR driver API |
| Desktop UI | Qt 6 if/when a desktop UI is part of the current milestone |
| Protocol | Versioned compact binary OCL Protocol |
| Future XR research | OpenXR / Monado |

Do not add every listed technology at once. A technology in this table is a direction, not permission to introduce a dependency before it is needed.

## 6. Implementation workflow

For every task:

1. **Understand:** Read the relevant code and identify the existing behavior.
2. **Plan:** State the files/modules to change and the intended behavior. Keep the plan proportional to the task.
3. **Implement:** Make the smallest coherent change. Preserve established APIs unless a change is necessary.
4. **Validate:** Run the most relevant build, tests, static checks, or manual verification available.
5. **Review:** Check error paths, lifecycle behavior, resource cleanup, logging, and compatibility.
6. **Report:** Summarize what changed, what was tested, and anything not verified.

When working on a milestone, deliver a runnable or testable result. Avoid large amounts of placeholder code, fake success states, TODO-only implementations, or interfaces that are not connected to a working path.

If blocked by missing hardware, credentials, proprietary APIs, or platform restrictions, implement a simulator or unit-testable abstraction where useful and clearly label what remains unverified.

## 7. Code quality rules

- Follow the style, naming, formatting, and file organization already used in the relevant module.
- Prefer clear, small components with explicit responsibilities.
- Use interfaces at genuine platform or subsystem boundaries; avoid abstraction for its own sake.
- Handle errors explicitly. Do not swallow exceptions or return success when an operation failed.
- Release USB handles, file descriptors, decoder/encoder resources, graphics resources, and sensor listeners deterministically.
- Make lifecycle transitions and connection states explicit.
- Avoid blocking the Android main thread or real-time tracking/render loops.
- Avoid unbounded queues. Drop stale video frames when necessary rather than allowing latency to grow without limit.
- Use monotonic clocks for elapsed-time and latency measurements.
- Keep units and coordinate systems explicit in names and documentation.
- Document thread ownership and synchronization for shared state.
- Avoid global mutable state unless the existing architecture requires it and the trade-off is documented.
- Do not log personal data, screen contents, credentials, pairing secrets, or unnecessary device identifiers.
- Do not commit generated build output, local IDE state, secrets, signing keys, or machine-specific configuration.

## 8. Android-specific rules

- Check runtime permissions and API-level availability before using platform features.
- Respect package visibility requirements when discovering installed apps.
- Use explicit user consent for screen capture and sensitive cross-app interactions.
- Handle permission denial and unsupported APIs without crashing.
- Respect activity/service lifecycle and modern background execution restrictions.
- Do not assume the app can suppress the lock screen, replace the system launcher, control all notifications, or force itself to launch after boot.
- Keep setup UI usable on a normal phone screen; keep the headset UI usable without touch.
- Test pause/resume, screen-off/on, incoming system UI, app switching, thermal events, and process recreation.
- Do not hold sensor, camera, USB, or graphics resources longer than necessary.

## 9. Real-time rendering and streaming rules

- Keep head tracking responsive even when video encoding, decoding, or USB transfers are busy.
- Use bounded queues and explicit backpressure.
- Timestamp frames and poses; do not assume message arrival time is capture time.
- Drop obsolete video frames instead of displaying increasingly stale frames.
- Measure sensor-to-render, encode, transport, decode, and motion-to-photon latency separately where possible.
- Use hardware codecs when supported, with a documented fallback.
- Adapt resolution, bitrate, and rendering complexity to device capability and thermal state.
- Avoid allocating memory in high-frequency loops unless profiling shows it is acceptable.
- Handle codec reconfiguration, stream interruption, USB disconnect, and device sleep.
- Never report a target frame rate or latency as achieved unless it has been measured.

## 10. Security and reliability

- Treat USB and controller input as untrusted data.
- Validate packet headers, lengths, enum values, timestamps, and protocol versions.
- Guard against integer overflow and oversized allocations.
- Authenticate or explicitly authorize PC sessions where appropriate.
- Do not expose an unauthenticated network service as a side effect of USB support.
- Fail safely on malformed packets and unexpected disconnects.
- Keep the user able to exit VR mode and recover normal phone use.
- Store secrets using platform-appropriate secure storage; never hardcode keys or credentials.
- Do not add telemetry or screen capture beyond what is necessary and disclosed.

## 11. Testing expectations

Add or update tests with behavior changes. Prefer deterministic tests for logic that does not require hardware.

Test areas should include:
- Protocol framing, version negotiation, malformed packets, and size limits.
- Pose math, coordinate conversion, recentering, and timestamp handling.
- Viewer profile parsing and calibration.
- Renderer state transitions and stereo layout where testable.
- Connection state machine, disconnect, and reconnect behavior.
- Video queue bounds and stale-frame dropping.
- Android lifecycle and permission-denial paths.
- App discovery/launch fallback behavior.
- Controller sample parsing and calibration.
- Platform-specific USB/HID error handling.

Hardware-dependent tests must be identified as such. Do not claim hardware compatibility based only on a mock or unit test.

## 12. Documentation expectations

Update documentation when changing:
- Build steps or dependencies.
- Supported Android versions or device requirements.
- USB setup or driver installation.
- Protocol messages or compatibility.
- Permissions, boot behavior, or device-owner setup.
- Viewer calibration or tracking behavior.
- SteamVR driver installation.
- Known limitations or compatibility claims.

Document the difference between:
- Implemented and tested.
- Implemented but not hardware-tested.
- Experimental.
- Planned.
- Unsupported.

Keep troubleshooting instructions actionable and include relevant logs or diagnostic information without exposing sensitive data.

## 13. Milestone priorities

Unless the issue or maintainers explicitly reprioritize work, follow this general order:

1. Standalone renderer, viewer calibration, and 3DoF tracking.
2. Standalone VR home, controller navigation, and recovery.
3. App discovery and launching.
4. Virtual-screen feasibility and supported app integration.
5. Session persistence and best-effort startup.
6. Linux AOA and OCL Protocol prototype.
7. SteamVR virtual HMD prototype.
8. PC video streaming and latency improvements.
9. Joy-Con and general controller support.
10. Windows support and release polish.
11. Optional 6DoF, wireless streaming, OpenXR, and Quest compatibility research.

Do not let experimental Quest compatibility, advanced 6DoF, or wireless streaming block the basic standalone or wired PC experience.

## 14. Definition of done

A change is complete when:
- It solves the stated task without unrelated scope expansion.
- It follows the architecture boundaries and product principles above.
- It handles expected errors and lifecycle transitions.
- Relevant tests/builds/checks pass, or failures and limitations are clearly reported.
- Documentation is updated where behavior, setup, compatibility, or protocol changes.
- No secrets, generated artifacts, or unrelated user changes are included.

In the final task report, include:
- A concise summary of the implementation.
- Important files or modules changed.
- Commands/tests run and their results.
- Hardware/platform behavior that remains unverified.
- Known limitations or follow-up work.

## 15. Decision rule

When uncertain, choose the option that keeps standalone Android VR usable without a PC, keeps PC streaming independently testable, preserves low-latency tracking, respects Android's actual permissions and lifecycle model, and avoids promising capabilities that have not been demonstrated.
