# Linux client

Runs on the PC. It shows SteamVR the phone as a VR headset, sends the picture to the phone over USB and reads Joy-Cons.

**State:** built, with automatic tests against simulated devices. It has **not** been tried with SteamVR, a real GPU, a phone on USB or real Joy-Cons.
The Android app cannot connect to it yet; that is the next step on the [roadmap](../ROADMAP.md).

- [What it does](#what-it-does)
- [Build](#build)
- [Set up](#set-up)
- [Use](#use)
- [Settings](#settings)
- [Try it without a phone or SteamVR](#try-it-without-a-phone-or-steamvr)
- [Problems](#problems)
- [Parts](#parts)

## What it does

- **Headset:** the phone's rotation (3DoF) turns the view. Position is a fixed eye height, plus what you move with the Joy-Cons.
- **Picture:** H.264, or H.265 where the phone and GPU have it. At most 2560x1440 for both eyes, the screen of the Galaxy Note 4. Over a slow cable it lowers the
  bitrate, not the resolution.
- **Joy-Cons:** they point by their motion sensors (3DoF). Their position is simulated: an arm model moves the hand as you turn it, and the
  [SL and SR buttons](joycon/README.md#alternate-controls) let the stick move a hand, walk or crouch. Nothing measures where your hands are.
- **No sound yet.** Games play on the PC.

## Build

Ubuntu 24.04 or newer:

```bash
sudo apt install build-essential cmake ninja-build pkg-config libusb-1.0-0-dev \
  libavcodec-dev libavutil-dev libvulkan-dev glslang-tools
cmake -S linux -B build -G Ninja
cmake --build build
```

Other distributions need the same packages and FFmpeg 6.1 or newer. Build on the PC that runs it: the SteamVR driver does not load on systems older than the one it
was built on. `ctest --test-dir build` runs the tests; `mesa-vulkan-drivers` lets them check pixels without a GPU.

You also need:

- **SteamVR 2.5 or newer**, started once.
- **A video encoder on the GPU.** NVIDIA: the proprietary driver. AMD and Intel: a VAAPI driver with H.264 encoding, which some distributions leave out of
  Mesa. Encoding on the CPU works, but a four-core server managed only about 44 frames a second at full size.

## Set up

1. Give yourself access to the phone and the Joy-Cons, then unplug and connect them again:

   ```bash
   sudo cp linux/transport/70-opencardboardlink-usb.rules linux/joycon/71-opencardboardlink-joycon.rules /etc/udev/rules.d/
   sudo udevadm control --reload
   ```

   This gives access to whoever is logged in at the PC, not over SSH.
2. Close SteamVR and install its driver:

   ```bash
   build/server/opencardboardlink install-driver
   ```

3. Pair the Joy-Cons in the Bluetooth settings, see [Joy-Cons](joycon/README.md#setup).
4. See what is missing. This changes nothing:

   ```bash
   build/server/opencardboardlink status-check
   ```

## Use

1. Run `build/server/opencardboardlink` and leave it running.
2. Connect the phone with a USB cable, and open PC VR in the app (not there yet).
3. Start SteamVR. It looks for headsets only when it starts, so do this last.

Ctrl+C ends it. SteamVR stays open and picks it up again when it returns.

## Settings

Options on the command line win over `~/.config/opencardboardlink/client.conf`, which has lines like `bitrate_mbps = 30`.

| Option | In the file | Meaning |
| --- | --- | --- |
| `--bitrate` | `bitrate_mbps` | Highest bitrate. Default about 40 for 2560x1440 at 60 frames |
| `--codec` | `codec` | `auto`, `h264` or `h265` |
| `--encoder` | `encoder` | `auto`, `nvenc`, `vaapi` or `software` |
| | `vaapi_device` | For example `/dev/dri/renderD129` |
| | `eye_height_m` | Height of your eyes in VR, default 1.65 |
| `--no-joycons` | `joycons` | `yes` or `no` |
| | `joycon_hand_speed`, `joycon_body_speed` | Meters per second for the alternate controls |
| | `joycon_stick_deadzone`, `joycon_pointing_pitch_deg`, `joycon_arm_model` | Fine adjustment |
| `--verbose` | | Frames, bitrate and delays every 5 seconds |
| `--config FILE` | | Another settings file |

The SteamVR driver has [settings of its own](driver/README.md#settings), such as which GPU to use.

## Try it without a phone or SteamVR

`ocl-phone-sim` plays the phone, and `--test-pattern` replaces SteamVR. In two terminals:

```bash
build/server/ocl-phone-sim --port 5000 --seconds 10
build/server/opencardboardlink --port 5000 --test-pattern
```

- `ocl-joycon-test` (in `build/joycon`) shows what the Joy-Cons send.
- `ocl-video-bench --size 2560x1440 --bitrate 40000` (in `build/video`) measures the encoders. A frame may take at most 16.7 ms at 60 frames a second.

## Problems

| Problem | What to do |
| --- | --- |
| "Permission denied" for the phone | Install the udev rule from [Set up](#set-up) and plug the phone in again |
| The phone is not found | Set its USB mode to file transfer, or turn on USB debugging. Some cables only charge |
| SteamVR shows no headset | Start this program and connect the phone first, then restart SteamVR. With another headset installed, see [`forcedDriver`](driver/README.md#register) |
| Tracking works, but no picture | Look for "No picture" in `~/.local/share/Steam/logs/vrserver.txt` |
| Torn or old pieces in the picture (NVIDIA) | Raise [`unsyncedFrameDelayMs`](driver/README.md#settings) |
| The view turns the wrong way or swims | Please report it with the phone model; this is untested |
| A Joy-Con points beside the target | It drifts. Hold SL and SR for half a second while looking at the target |
| Joy-Con buttons also do something on the desktop | Turn off Steam Input for them |

Flatpak Steam keeps its files elsewhere, so `install-driver` does not find it.

## Parts

Each folder is a library or program with its own tests. They only meet in the headers under `*/include/ocl/`.

| Folder | What it is |
| --- | --- |
| `protocol/` | [OCL Protocol](../docs/PROTOCOL.md), the language between PC and phone |
| `transport/` | USB (Android Open Accessory), and TCP to this PC for tests |
| `joycon/` | [Joy-Cons](joycon/README.md): motion, buttons, simulated position |
| `driver/` | [SteamVR driver](driver/README.md), loaded by SteamVR |
| `ipc/` | Socket and shared memory between the driver and the client |
| `video/` | Encoding with FFmpeg |
| `server/` | The program `opencardboardlink`, and the simulated phone |
| `common/` | Math, clock, log, a small test helper |

```
SteamVR ── driver ──(ipc)── opencardboardlink ──(protocol over USB)── phone
                                   │
                              Joy-Cons (Bluetooth)
```
