# OpenCardboardLink for Windows (experimental)

The PC client and SteamVR driver for Windows 10 and 11, 64 bit. They do the same as the [Linux client](../linux/README.md): your phone becomes a SteamVR headset, by USB
cable or Wi-Fi, with Joy-Cons as controllers.

**Nobody has used this with a real phone, SteamVR or Joy-Cons yet.** What has been checked, on GitHub's Windows machines only: the client streams to a simulated phone,
and the driver passes pictures on from a pretend SteamVR. If you try it, please [tell us](#tell-us-how-it-went) how it went, also when it works.

## Get it

1. Open the [Windows client runs](../../../actions/workflows/windows.yml?query=branch%3Amain), choose the newest one with a green mark, and download **OpenCardboardLink-Windows** at
   its bottom. GitHub only offers this when you are signed in.
2. Unpack it into a folder that stays, because SteamVR loads the driver from there.
3. Start `opencardboardlink-gui.exe`. The programs are not signed, so Windows may warn about them.

Or [build it yourself](#build).

## Set up

### SteamVR

Close SteamVR. On the window's **Setup** page choose **Check this PC**, then **Install** next to the driver. SteamVR must have been started once before.

### The phone

Windows needs the WinUSB driver for the phone, which [Zadig](https://zadig.akeo.ie) installs. The phone shows up as two devices, first in its normal mode and then in accessory
mode, and each needs it once.

> While the phone has this driver, Windows does not show its files. To undo it, open the Device Manager, right-click the phone, and choose **Uninstall device** with **Attempt to
> remove the driver for this device**. Then plug it in again.

1. Connect the phone by cable, and turn on **Options > List All Devices** in Zadig.
2. Choose the phone. Its name is that of the model, or "MTP". Be sure that it is the phone: another device would stop working with its own programs. Choose **WinUSB** as new driver
   and install it.
3. Leave the OpenCardboardLink window running with the phone connected. The phone switches to accessory mode, and Windows sees a new device.
4. Choose that one in Zadig. Its USB ID begins with `18D1 2D0`. Install WinUSB for it too.
5. Unplug the phone and connect it again.

If USB debugging is on, the phone may have several parts in Zadig. Then give the driver to "Interface 0" of the accessory device.

### Joy-Cons

Pair them in Windows' Bluetooth settings: hold the small button on the rail until the lights run. Close other programs that use them, such as BetterJoy, and turn off Steam Input for them.

## Use

1. Start `opencardboardlink-gui.exe` and leave it open. Without a window: `opencardboardlink.exe` in a terminal.
2. Connect the phone, and open **PC VR** in the app.
3. Start SteamVR. It looks for headsets only when it starts, so do this last.

For Wi-Fi, connect once by cable and choose Wi-Fi in the app. When Windows asks whether the program may use the network, allow private networks. Your Wi-Fi must be set as a private network
in Windows' settings.

The settings are in `%LOCALAPPDATA%\opencardboardlink\client.conf` and are [the same as on Linux](../linux/README.md#settings), except that `encoder` is `auto`, `nvenc` (NVIDIA), `amf` (AMD), `qsv` (Intel)
or `software`.

## Problems

| Problem | What to do |
| --- | --- |
| "Windows has no fitting driver for the phone" | Do both rounds with [Zadig](#the-phone) |
| "The phone did not switch to accessory mode" | Unlock the phone, restart it, and try again |
| SteamVR shows no headset | Start this program and connect the phone first, then restart SteamVR. See in SteamVR's settings under Startup > Manage Add-Ons that "opencardboardlink" is on |
| Tracking works, but no picture | Look for "No picture" and "sync texture" in `C:\Program Files (x86)\Steam\logs\vrserver.txt` |
| No picture on a PC with two GPUs | Set `gpu` to a part of the fast one's name in the [driver's settings](../linux/driver/README.md#settings), and restart SteamVR |
| Slow or coarse picture | As [on Linux](../linux/README.md#slow-or-coarse-picture) |

## Tell us how it went

Choose **Save a report** on the Setup page after trying, look through the file, and attach it to a [new issue](../../../issues/new). Add your phone's model and what you saw. It has the
GPU, Windows' version, the USB devices' drivers and SteamVR's lines about this driver. Your user name is left out, and nothing is sent by itself.

These are the parts that only a real PC can show:

- Does SteamVR load the driver and show the headset?
- Does the picture appear, first of SteamVR's own menus and then of a game?
- Does the phone connect by cable after the rounds with Zadig, and by Wi-Fi?
- Which encoder does the window name behind "Video"?
- Do the Joy-Cons point the right way, and do their buttons and rumble work?

## Build

SteamVR needs a driver built by Visual Studio 2022, and the client is built with [MSYS2](https://www.msys2.org), which has its libraries.

```bat
rem The driver, in a Developer Command Prompt
cmake -S windows -B build-driver -A x64
cmake --build build-driver --config Release
```

```bash
# The client, in MSYS2's UCRT64 shell
pacman -S --needed mingw-w64-ucrt-x86_64-{gcc,cmake,ninja,pkgconf,ffmpeg,libusb,openssl,qt6-base}
cmake -S windows -B build -G Ninja
cmake --build build
ctest --test-dir build
sh windows/package.sh build build-driver/driver OpenCardboardLink
```

The last line makes a folder that runs without MSYS2.

## Parts

Most of the code is shared and lies in [`linux/`](../linux/README.md#parts), also its protocol, encoder, Joy-Con and window code. This folder has what differs:

| Folder | What it is |
| --- | --- |
| `transport/` | Sockets, and files that only you can read |
| `ipc/` | The connection between client and driver: a named pipe and shared memory |
| `joycon/` | Finding and opening Joy-Cons |
| `server/` | Starting programs, and what the Setup page looks at |
| `driver/` | Taking SteamVR's pictures with Direct3D 11 |
