# Linux client

Runs on the PC. It shows SteamVR the phone as a VR headset, sends the picture to the phone over USB or Wi-Fi and reads Joy-Cons.

**State:** built, with automatic tests against simulated devices. First try on real hardware (Fedora, Galaxy Note 4 over USB, December 2026): it works, but
the picture was slow and coarse. Wi-Fi was only tried with a simulated phone on the same PC.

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
  bitrate, not the resolution. A phone that takes a larger picture in H.265 gets that if the PC's GPU can encode it. SteamVR's picture size is set when it starts,
  so restart SteamVR after it changed.
- **Joy-Cons:** they point by their motion sensors (3DoF). Their position is simulated: an arm model moves the hand as you turn it, and the
  [SL and SR buttons](joycon/README.md#alternate-controls) let the stick move a hand, walk or crouch. Nothing measures where your hands are.
- **No sound yet.** Games play on the PC.

## Build

Ubuntu 24.04 or newer:

```bash
sudo apt install build-essential cmake ninja-build pkg-config libusb-1.0-0-dev libssl-dev \
  libavcodec-dev libavutil-dev libvulkan-dev glslang-tools qt6-base-dev
cmake -S linux -B build -G Ninja
cmake --build build
```

Fedora:

```bash
sudo dnf install gcc-c++ libstdc++-static cmake ninja-build pkgconf-pkg-config libusb1-devel openssl-devel \
  ffmpeg-free-devel vulkan-loader-devel glslang qt6-qtbase-devel
```

Then build in the same way. Fedora leaves H.264 out of its video drivers, so without
[RPM Fusion](https://rpmfusion.org/Configuration) most PCs encode on the CPU, which is slow:

```bash
sudo dnf install --allowerasing ffmpeg ffmpeg-devel    # then build again
sudo dnf install mesa-va-drivers-freeworld             # AMD only
```

Intel may need `intel-media-driver`, and NVIDIA the proprietary driver, both from RPM Fusion. `status-check` shows which encoder is used.
The RPM Fusion steps have not been tried with this project.

Other distributions need the same packages and FFmpeg 6.1 or newer. Build on the PC that runs it: the SteamVR driver does not load on systems older than the one it
was built on. `ctest --test-dir build` runs the tests; `mesa-vulkan-drivers` lets them check pixels without a GPU.

You also need:

- **SteamVR 2.5 or newer**, started once.
- **A video encoder on the GPU.** NVIDIA: the proprietary driver. AMD and Intel: a VAAPI driver with H.264 encoding, which some distributions leave out of
  Mesa. Encoding on the CPU works, but a four-core server managed only about 44 frames a second at full size.

## Set up

The window does steps 1, 2 and 4 on its **Setup** page:

```bash
build/gui/opencardboardlink-gui
```

By hand:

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

1. Run `build/gui/opencardboardlink-gui` and leave it open. Without a window: `build/server/opencardboardlink`. Only one of them can run at a time.
2. Connect the phone with a USB cable, and open **PC VR** in the app.
3. Start SteamVR. It looks for headsets only when it starts, so do this last.

### Without the cable

The phone has to be paired once by cable. After that it connects over Wi-Fi, encrypted, to this PC only.

1. Connect the phone by cable as above, open **PC VR** in the app and choose Wi-Fi there.
2. Unplug it. The PC and the phone must be in the same network. It works best with the PC on a network cable and the phone on 5 GHz Wi-Fi, because Bluetooth
   controllers share the 2.4 GHz band.

- The phone asks for less over Wi-Fi: 1280x720 at 30 frames a second on a Galaxy Note 4. SteamVR still runs at 60 Hz, and the view follows your head at the screen's
  rate.
- The PC's firewall must let port 47810 in, TCP and UDP. Fedora Workstation and Ubuntu normally do. Elsewhere with firewalld:
  `sudo firewall-cmd --permanent --add-port=47810/tcp --add-port=47810/udp && sudo firewall-cmd --reload`
- The port is only open while a phone is paired. `build/server/opencardboardlink forget-phones` removes them all.

Ctrl+C ends it. SteamVR stays open and picks it up again when it returns.

## Settings

The window's **Settings** page changes the common ones in the same file, and keeps the rest of it. Options on the command line win over `~/.config/opencardboardlink/client.conf`, which has lines like `bitrate_mbps = 30`.

| Option | In the file | Meaning |
| --- | --- | --- |
| `--bitrate` | `bitrate_mbps` | Highest bitrate. Default about 40 for 2560x1440 at 60 frames |
| `--codec` | `codec` | `auto`, `h264` or `h265` |
| `--encoder` | `encoder` | `auto`, `nvenc`, `vaapi` or `software` |
| | `vaapi_device` | For example `/dev/dri/renderD129` |
| | `eye_height_m` | Height of your eyes in VR, default 1.65 |
| `--no-wifi` | `wifi` | `yes` or `no`: let paired phones in over Wi-Fi |
| | `wifi_port` | Default 47810. Pair the phone again after changing it |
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

With `--wifi`, the simulator pairs first and then comes back the way a phone does over Wi-Fi. It stays in the list of phones until `forget-phones`.

- `ocl-joycon-test` (in `build/joycon`) shows what the Joy-Cons send.
- `ocl-video-bench --size 2560x1440 --bitrate 40000` (in `build/video`) measures the encoders. A frame may take at most 16.7 ms at 60 frames a second.

## Problems

| Problem | What to do |
| --- | --- |
| "Permission denied" for the phone | Install the udev rule from [Set up](#set-up) and plug the phone in again |
| The phone is not found | Set its USB mode to file transfer, or turn on USB debugging. Some cables only charge |
| SteamVR shows no headset | Start this program and connect the phone first, then restart SteamVR. With another headset installed, see [`forcedDriver`](driver/README.md#register) |
| Tracking works, but no picture | Look for "No picture" in `~/.local/share/Steam/logs/vrserver.txt` |
| A game stays on "Waiting" | In SteamVR's menu on the PC, choose **Display VR View**. If the game is there but not on the phone, it is this driver. Please send a [report](#report-a-problem) either way |
| A game stays on "Waiting" on a PC with two GPUs | SteamVR and the game must use the same one. To put a Direct3D game on SteamVR's, add `DXVK_FILTER_DEVICE_NAME=780M %command%` to its launch options in Steam, with part of the name behind "Taking frames with" in SteamVR's `vrserver.txt`. This got The Lab past "Waiting" on a laptop with a Radeon 780M and an RTX 5050 |
| A game's picture stops, and a square floats in the dark when you turn your head | That is the last picture. SteamVR's `vrserver.txt` has a line of this driver that says why, such as "Picture stopped". Please send a [report](#report-a-problem) |
| The phone does not find the PC over Wi-Fi | See that both are in the same network, that it is not a guest network, and that the [firewall](#without-the-cable) lets port 47810 in |
| Slow or coarse picture | See [below](#slow-or-coarse-picture) |
| SteamVR Home or the tutorial ends with "Unknown error" | Known on Linux without this driver too ([579](https://github.com/ValveSoftware/SteamVR-for-Linux/issues/579), [899](https://github.com/ValveSoftware/SteamVR-for-Linux/issues/899)). Turn SteamVR Home off in SteamVR's settings and start games directly |
| Torn or old pieces in the picture (NVIDIA) | Raise [`unsyncedFrameDelayMs`](driver/README.md#settings) |
| The view turns the wrong way or swims | Please report it with the phone model; this is untested |
| A Joy-Con points beside the target | It drifts. Hold SL and SR for half a second while looking at the target |
| Joy-Con buttons also do something on the desktop | Turn off Steam Input for them |

Flatpak Steam keeps its files elsewhere, so `install-driver` does not find it.

### Report a problem

After trying it, choose **Save a report** on the Setup page, or run this, and send the text. It has the GPU, `status-check`, and the lines about this driver, games and errors from SteamVR's
logs. It sends nothing by itself.

```bash
sh linux/report.sh > report.txt
```

### Slow or coarse picture

Start the client with `--verbose` and look at its lines:

| Line | Meaning |
| --- | --- |
| `Phone: screen ..., the video will be ...` | If the video is smaller than the screen, the phone says that its decoder cannot do more |
| `Video: libx264 ...` or `libopenh264 ...` | The CPU encodes. Install a driver that lets the GPU do it, see [Build](#build) |
| `only 12 Mbit/s` | A bad cable or port. The picture cannot be good this way |
| `encoded in` above 16 ms | The PC is too slow for 60 frames a second |
| `sent in` above 10 ms | The cable is slow, so the bitrate goes down |
| `decoded` much later than `received` | The phone's decoder is slow |
| Few frames, but none of the above | SteamVR or the game renders slowly. Lower its settings |

## Parts

Each folder is a library or program with its own tests. They only meet in the headers under `*/include/ocl/`.

| Folder | What it is |
| --- | --- |
| `cmake/` | What this build shares with the [Windows client](../windows/README.md), which uses most of these folders too |
| `protocol/` | [OCL Protocol](../docs/PROTOCOL.md), the language between PC and phone |
| `transport/` | USB (Android Open Accessory), Wi-Fi with its pairing, and TCP to this PC for tests |
| `joycon/` | [Joy-Cons](joycon/README.md): motion, buttons, simulated position |
| `driver/` | [SteamVR driver](driver/README.md), loaded by SteamVR |
| `gui/` | The window, with Qt 6. It runs the same client in its own process, and is left out if Qt is missing |
| `ipc/` | Socket and shared memory between the driver and the client |
| `video/` | Encoding with FFmpeg |
| `server/` | The program `opencardboardlink`, and the simulated phone |
| `common/` | Math, clock, log, a small test helper |

```
SteamVR ── driver ──(ipc)── opencardboardlink ──(protocol over USB)── phone
                                   │
                              Joy-Cons (Bluetooth)
```
