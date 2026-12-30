# SteamVR driver

SteamVR loads this into its own process. It shows SteamVR the phone as headset and the controllers, and takes the finished
frames. It does not talk to the phone: that is the PC client's job, which this driver finds by itself.

**State:** shows SteamVR's own picture on a phone with SteamVR 2.19.7 and an AMD Radeon 780M (2026-12-30). The Lab came
through for a moment there and then stopped, so games are not confirmed. Automatic tests use a fake SteamVR and a
software GPU.

## Build

Ubuntu packages besides those of the PC client: `glslang-tools libvulkan-dev`. The tests that check pixels also want
`mesa-vulkan-drivers`, and are skipped without any Vulkan device.

The build leaves the complete driver in `<build>/driver/opencardboardlink`; `cmake --install` puts it into
`share/opencardboardlink/driver/opencardboardlink`.

Build on the PC that runs it, or on an older distribution. The driver contains its C++ library but uses the system's glibc,
so it does not load where glibc is older than on the PC it was built on. SteamVR's log then says `version GLIBC_... not found`.

## Register

SteamVR 2.5 or newer is required. Close SteamVR, then give the full path of the driver folder:

```bash
~/.local/share/Steam/steamapps/common/SteamVR/bin/vrpathreg.sh adddriver "$PWD/build/driver/opencardboardlink"
```

`removedriver` with the same path undoes it. Start the PC client and connect the phone before SteamVR. If the phone comes
later, the headset is added then, but SteamVR may need a restart.

If SteamVR prefers another headset, set `"forcedDriver": "opencardboardlink"` in the `steamvr` section of
`~/.local/share/Steam/config/steamvr.vrsettings`, and remove it again to use the other one.

When it starts, the driver sets `enableLinuxVulkanAsync` in that section to `false`, because SteamVR's own reprojection is
unreliable with drivers like this one. SteamVR keeps that setting, so turn it on again for another headset that needs it.

## Settings

In `steamvr.vrsettings`, section `driver_opencardboardlink`:

| Setting | Default | Meaning |
|---|---|---|
| `gpu` | `""` | Part of the name of the GPU SteamVR uses, e.g. `"RTX 4070"`. Empty: the first one that can read SteamVR's textures, dedicated GPUs first |
| `unsyncedFrameDelayMs` | `4` | Wait before reading a frame if the GPU driver does not say when it is finished (NVIDIA). Raise it if the picture tears or shows parts of old frames |
| `startupWaitSeconds` | `3.0` | How long SteamVR's start waits for the phone while the PC client is running |
| `connectionName` | `""` | For tests |

## Limits

- SteamVR does not tell drivers which GPU it uses. With several GPUs the guess can be wrong; then set `gpu`.
- The compositor's layers are drawn over each other without correcting for different head poses.
- Frames go through the CPU's memory to the PC client.
- The refresh rate and picture size can change while SteamVR runs, but applications may only notice after a restart.
- Controllers have no finger tracking (skeletal input). Games without bindings for them get those of Oculus Touch, Index or
  Vive controllers, converted by SteamVR.
- The room is a fixed area of 2 x 2 m with the floor at height 0. For seated games, use SteamVR's "Reset seated position".

## Problems

Messages of this driver are in `~/.local/share/Steam/logs/vrserver.txt`, on lines with `opencardboardlink`. "No picture: ..."
says why there are no frames; tracking works all the same.
