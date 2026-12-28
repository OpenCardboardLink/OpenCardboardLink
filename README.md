OpenCardboardLink
An open-source Android VR platform for standalone and PC-connected virtual reality.

OpenCardboardLink aims to turn compatible Android phones into phone-based VR headsets. It is designed around two equally important experiences:
- Standalone VR: Use your phone inside a compatible headset without needing a PC. The goal is a VR home environment with app launching, virtual-screen experiences, settings, and gaze or controller navigation.
- PC VR: Connect your phone directly to a PC over USB and use it as a tracked VR display for SteamVR.
The project is intended to be modular, open-source, and Linux-first, with Windows support planned.
Project status: Early development / planning. Features described below are goals unless explicitly marked as implemented in the repository. OpenCardboardLink is not yet a finished VR headset solution.

Vision
Most phone-based VR viewers are limited to simple Cardboard experiences. OpenCardboardLink aims to build a more complete platform around the phone already in your pocket.

The long-term vision includes:
- A standalone VR home environment that can be used without a PC.
- A launcher for compatible Android applications.
- Virtual screens for viewing and interacting with supported 2D Android apps.
- Stereoscopic rendering and configurable headset/viewer profiles.
- 3DoF head tracking using the phone's motion sensors.
- Direct USB streaming from a PC.
- A virtual SteamVR headset.
- Motion-controller experiments, beginning with Nintendo Switch Joy-Cons.
- Future research into OpenXR, positional tracking, and broader XR compatibility.
Standalone VR is not just a fallback for when a PC is unavailable. It is a core part of the project.
Operating modes
Standalone Android VR
The phone runs OpenCardboardLink locally and remains inside the headset during normal use.

The intended experience includes:
- A stereoscopic VR home interface.
- Gaze-based navigation as a baseline input method.
- App discovery and launching through supported Android APIs.
- Virtual-screen support for compatible 2D applications.
- Headset calibration and viewer profiles.
- Settings, status information, and recovery controls.
- Optional Bluetooth controller support.
- Best-effort session restoration and startup behavior where Android allows it.
Ordinary Android apps should be treated as 2D virtual-screen content unless they provide their own VR or stereoscopic support. Compatibility will vary by app and Android version.
PC VR streaming
When connected to a PC, the phone acts as the headset display and head-tracking endpoint.

The planned data path is:
1. A SteamVR application renders a VR scene.
2. SteamVR produces the composited eye images.
3. The OpenCardboardLink PC components capture and encode the frames.
4. Encoded video is sent to the Android device over direct USB.
5. The Android client decodes the video and displays it in the headset.
6. The phone sends timestamped head orientation data back to the PC.
The initial target is a wired USB connection using Android Open Accessory Protocol (AOA), not USB tethering or a virtual IP network.
Planned architecture
OpenCardboardLink is designed as a set of cooperating components rather than one monolithic application.
Component	Responsibility	Planned technologies
Android client	Standalone VR, UI, sensors, rendering, decoding, USB	Kotlin, Android NDK, OpenGL ES
Standalone environment	VR home, app launcher, virtual screens, settings	Android APIs and shared renderer
Shared tracking and rendering	Pose handling, stereo rendering, viewer calibration	C++ where useful, OpenGL ES
PC server	Device connection, streaming, tracking, configuration	C++20, CMake
USB transport	Direct phone-to-PC communication	Android USB accessory APIs, libusb
SteamVR driver	Expose a virtual HMD and supported controllers	OpenVR Driver API
Controller support	Input and motion data from external controllers	HIDAPI / platform HID backends
Desktop configuration app	PC settings, diagnostics, and driver management	Qt 6 (planned)
The standalone and PC streaming pipelines remain separate where their requirements differ. They can share suitable foundations such as tracking, rendering, viewer profiles, input, and configuration.
Tracking
The first tracking target is 3DoF rotational tracking using Android motion sensors:
- Gyroscope
- Accelerometer
- Android rotation-vector sensor, when available
- Recenter and calibration controls
- Timestamped orientation updates
3DoF tracks the direction the user's head is facing. It does not track the user's physical position in the room.

Future 6DoF research may investigate ARCore, visual-inertial tracking, or external tracking systems. Positional tracking should not be advertised as supported until it is implemented and tested.
USB connection and protocol
The preferred wired connection is Android Open Accessory Protocol (AOA). The goal is to communicate directly over USB without requiring USB tethering, a network connection, or ADB at runtime.

The planned OCL Protocol is a compact, versioned binary protocol. Message families are expected to include:
- HELLO / HELLO_ACK
- DEVICE_INFO
- HMD_CONFIG
- HEAD_POSE
- CONTROLLER_POSE
- VIDEO_CONFIG
- VIDEO_FRAME
- PING / PONG
- CONFIG_UPDATE
- MODE_CHANGE
- DISCONNECT
Tracking and control messages must not be held up behind large video transfers. The protocol and transport will need testing across different phones, cables, and USB implementations.
Controllers
Nintendo Switch Joy-Cons are an initial controller research target.

The planned PC-side implementation will connect Joy-Cons over Bluetooth, read their motion sensors and buttons, calibrate their IMU data, and expose supported input as virtual SteamVR controllers.

Gyroscope-based orientation is rotational tracking only. It does not provide reliable physical controller position or room-scale tracking.

The input architecture should remain open to other Bluetooth controllers and future tracking devices.
Technology stack
The intended technology direction is:
- Android: Kotlin, Jetpack Compose, Android NDK
- Graphics: Custom OpenGL ES renderer initially
- Video decoding: Android MediaCodec
- Sensors: Android SensorManager
- Viewer support: Configurable Cardboard-compatible profiles; Cardboard SDK components where useful
- PC core: C++20 and CMake
- USB: Android USB accessory APIs and libusb
- Video encoding: FFmpeg and hardware encoder backends where appropriate
- SteamVR: Valve OpenVR Driver API
- Controller input: HIDAPI or platform-specific HID interfaces
- Desktop UI: Qt 6, if used for the PC configuration application
- Future XR research: OpenXR and projects such as Monado
These are intended technologies, not a claim that every dependency or subsystem is already integrated. Existing repository decisions take precedence.
Android platform limitations
A normal Android application cannot completely replace the operating system or guarantee control over every system feature.

In particular:
- Boot-time startup behavior varies by Android version and manufacturer.
- Background execution and persistent sessions are restricted by Android.
- Capturing or displaying another app inside a VR environment may require user consent or APIs that are unavailable to ordinary apps.
- Some apps depend on system services, hardware, or display behavior that may not work in a virtual screen.
- A full appliance-like startup experience may require optional device-owner, kiosk, manufacturer-specific, or custom-ROM configuration.
OpenCardboardLink should use public Android APIs for its standard experience, clearly report unsupported capabilities, and provide safe ways to exit VR mode and return to normal phone use. Root access is not intended to be a standard requirement.
Development roadmap
Development is milestone-based. Each phase should produce something that can be built, tested, or demonstrated.
- [ ] Foundation: Repository structure, Android app skeleton, shared interfaces, and build setup.
- [ ] Standalone renderer: Stereo test scene, viewer profiles, lens correction, and 3DoF tracking.
- [ ] Standalone home: VR home environment, gaze navigation, settings, and recovery.
- [ ] Android app integration: App discovery, launching, and virtual-screen feasibility prototypes.
- [ ] Session handling: Lifecycle recovery and best-effort startup behavior.
- [ ] USB prototype: Linux AOA connection and basic OCL Protocol communication.
- [ ] SteamVR prototype: A virtual HMD recognized by SteamVR.
- [ ] PC streaming: Stereo video encoding, USB transport, Android decoding, and latency measurements.
- [ ] Controllers: Joy-Con IMU and button input, calibration, and virtual controller support.
- [ ] Windows support: USB/HID backends, SteamVR driver, and PC application.
- [ ] Release quality: Compatibility testing, diagnostics, packaging, and documentation.
- [ ] Future research: 6DoF, wireless streaming, OpenXR, and experimental Quest app compatibility.
The roadmap may change as technical prototypes reveal platform or hardware limitations.
Building and running
Build and installation instructions will be added as the repository's build system and first working milestones are established.

At this stage, do not assume that a complete Android client, PC server, or SteamVR driver is available. Check the repository's current source tree and project documentation for the components that can actually be built.

Contributions that establish reproducible development builds, hardware test procedures, and clear setup documentation are especially useful.
Contributing
Contributions are welcome. Before starting a large change:
1. Check the existing issues and project documentation.
2. Keep changes focused on a specific milestone.
3. Preserve the separation between standalone Android VR and PC streaming.
4. Avoid claiming support for hardware or Android features that have not been tested.
5. Add or update tests and documentation when behavior changes.
AI coding agents should read [AGENTS.md](AGENTS.md) before making changes. It describes the project's architecture, engineering expectations, testing approach, and development priorities.
Project principles
- Standalone Android VR and PC VR are equally important.
- The phone should normally stay inside the headset during standalone use.
- Direct USB is preferred for the initial PC connection.
- Linux is the primary PC development target; Windows is planned.
- 3DoF must be clearly distinguished from 6DoF.
- Android restrictions and application compatibility must be described honestly.
- Experimental XR compatibility must not block the core product.
License
The project license has not been specified here. Check the repository's LICENSE file for the terms that apply to the current source code.
OpenCardboardLink — Open-source VR, powered by Android.
