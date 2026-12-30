# OCL Protocol, version 1

How the phone and the PC talk while the phone shows PC VR. The PC's side is in `linux/protocol/`, the phone's in
`Ocl.kt` and `PcLink.kt`.
Change this page, `protocol.h` and its tests together.

This is not the [helper protocol](ARCHITECTURE.md#helper-protocol) inside the phone, and not the socket between the PC client and its SteamVR
driver (`linux/ipc/`).

- [Connection](#connection)
- [Wi-Fi](#wi-fi)
- [Messages](#messages)
- [Session](#session)
- [Tracking and controllers](#tracking-and-controllers)
- [Video](#video)
- [USB 2.0 budget](#usb-20-budget)
- [Security](#security)
- [Changing the protocol](#changing-the-protocol)

## Connection

The phone is plugged into the PC with USB, or connects over [Wi-Fi](#wi-fi) after it was paired by cable once. Over USB, the PC switches it to accessory mode
([Android Open Accessory](https://source.android.com/docs/core/interaction/accessories/aoa)), with these strings. The phone app's accessory filter
must match them exactly:

| String | Value |
| --- | --- |
| Manufacturer | `OpenCardboardLink` |
| Model | `OpenCardboardLink PC` |
| Description | `Streams PC VR to this phone` |
| Version | `1` |
| URI | `https://github.com/OpenCardboardLink/OpenCardboardLink` |
| Serial | empty |

The app's filter leaves out the version on purpose: both sides agree on that in the handshake.

Accessory mode gives one stream of bytes in each direction. For development the same bytes can go over TCP to `127.0.0.1`,
where the phone (through `adb forward`) or the simulator `ocl-phone-sim` listens and the PC connects.

### Transfers

A **transfer** is one USB write. It holds one or more whole messages, and:

- It is at most **16383 bytes**. Android's accessory driver works with buffers of 16384.
- Its length is never a multiple of **64**, also over Wi-Fi, where it does not matter. Such a transfer would end with a full USB packet, and the receiver would keep waiting for more. The sender
  adds an empty `PADDING` message, which makes it 24 bytes longer.

Read with a buffer of at least 16384 bytes, because Android throws away what does not fit. Do not rely on one read being one transfer: take
messages out of the byte stream wherever they are cut. The phone makes one exception for USB: if a read ends inside a message, that message was cut
by a lost connection. The phone drops it, or the next `HELLO` would be taken for the missing rest.

## Wi-Fi

Only a phone that was paired with this PC gets in. **Pairing needs the cable**, so nobody on the network can take part in it and there is no code to
type:

1. In a session over USB, the user chooses to use the phone without the cable. The phone sends `WIFI_REQUEST`.
2. The PC makes a random key for this phone and answers with `WIFI_OFFER`. The phone stores it where other apps cannot read it.

**WIFI_REQUEST** has no fields. The PC ignores it in a session over Wi-Fi.

**WIFI_OFFER**

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u8 | 0 paired, 1 Wi-Fi is turned off in the PC's settings, 2 the PC cannot use its network. If not 0, ignore everything but the text |
| 1 | u8 | Number of addresses, at most 8 |
| 2 | u16 | Port, for TCP and UDP. Normally 47810 |
| 4 | 32 bytes | SHA-256 of the PC's TLS certificate (DER) |
| 36 | 32 bytes | Key of this phone |
| 68 | 4 bytes each | IPv4 addresses of the PC, first byte first, the likeliest first |
| | text | Name of the PC, or what is wrong |

Later, the phone connects to the PC:

1. **Find it.** The phone sends the query below as UDP broadcast to the port, a few times, 300 ms apart. Without an answer it tries the last address that
   worked and those of the offer. A wrong PC cannot pass the next step, so the answer need not be trusted.
2. **TLS 1.2 or newer** over TCP to that port. The phone is the client. It accepts exactly the certificate whose SHA-256 it stored, and
   checks neither names, dates nor issuers. The PC's key is ECDSA P-256. The PC offers only ECDHE with AES-GCM or ChaCha20-Poly1305.
3. **WIFI_LOGIN**, the phone's first message: 32 bytes, its key. It must come within 5 seconds after connecting. Never send it before the certificate was checked.
4. The PC sends `HELLO`, and everything goes on as over USB. If it does not know the key, it sends `DISCONNECT(4)` instead; then the phone has to be paired
   again.

| Query (phone) | | Answer (PC) | |
| --- | --- | --- | --- |
| 4 bytes | `OCLQ` | 4 bytes | `OCLA` |
| u8 | 1 | u8 | 1 |
| 16 bytes | Start of the certificate's SHA-256 | 16 bytes | The same |
| | | u16 | TCP port |

The newest connection wins: the PC ends the session it has, with `DISCONNECT(2)`. After that reason, a phone must not connect again by itself, or two phones would
push each other out forever.

Wi-Fi is slower than a cable and its delay varies, so a phone should ask for less in `DEVICE_INFO`, about half the width, height and frame rate: 1280x720 at
30 for the Galaxy Note 4. Both ends set `TCP_NODELAY`. The PC keeps at most about 16 KB unsent in its socket, so that poses, pings and new frames do not wait behind old ones.

## Messages

Numbers are little endian. `f32` is an IEEE 754 float and must be finite. `text` is a `u8` length of at most 64 and that many bytes of UTF-8.
Fields marked *zero* are sent as 0 and ignored.

Each message starts with a header of 24 bytes:

| Offset | Type | Field |
| --- | --- | --- |
| 0 | 4 bytes | `OCLP` (`4F 43 4C 50`) |
| 4 | u8 | Protocol version, 1 |
| 5 | u8 | Type |
| 6 | u16 | Flags, *zero* |
| 8 | u32 | Sequence number, one more with every message in this direction |
| 12 | u32 | Payload length, at most 16320 |
| 16 | u64 | Time of writing, in nanoseconds of the sender's clock |

Example: a `PING` with sequence 0, written at `0x1112131415161718`, sent time `0x0102030405060708`:

```
4F 43 4C 50 01 30 00 00  00 00 00 00 08 00 00 00
18 17 16 15 14 13 12 11  08 07 06 05 04 03 02 01
```

| Type | Name | From | Payload bytes |
| --- | --- | --- | --- |
| `01` | [HELLO](#session) | PC | 9 + name |
| `02` | [HELLO_ACK](#session) | phone | 8 |
| `03` | [DEVICE_INFO](#session) | phone | 57 + model, or 63 + model |
| `04` | [HMD_CONFIG](#session) | PC | 44 |
| `05` | [CONFIG_UPDATE](#session) | phone | 8 |
| `06` | [MODE_CHANGE](#session) | phone | 1 |
| `07` | [APP_STATUS](#session) | PC | 2 + text |
| `08` | [DISCONNECT](#session) | both | 1 |
| `09` | [WIFI_REQUEST](#wi-fi) | phone, USB only | 0 |
| `0A` | [WIFI_OFFER](#wi-fi) | PC, USB only | 69 + addresses + text |
| `0B` | [WIFI_LOGIN](#wi-fi) | phone, Wi-Fi only | 32 |
| `10` | [HEAD_POSE](#tracking-and-controllers) | phone | 52 |
| `11` | [CONTROLLER_POSE](#tracking-and-controllers) | phone | 60 |
| `12` | [CONTROLLER_HAPTIC](#tracking-and-controllers) | PC | 12 |
| `20` | [VIDEO_CONFIG](#video) | PC | 18 + codec data |
| `21` | [VIDEO_FRAME](#video) | PC | 44 or 20, + piece |
| `22` | [VIDEO_REQUEST](#video) | phone | 8 |
| `23` | [VIDEO_STATS](#video) | phone | 36 |
| `30` | [PING](#clocks) | both | 8 |
| `31` | [PONG](#clocks) | both | 24 |
| `3F` | PADDING | both | 0 |

A receiver **ignores** types it does not know, and bytes after the fields it knows. It **ends the session** with
`DISCONNECT(1)` if a payload is too short, a number is out of its range, or bytes appear between messages after the handshake.

## Session

```
PC                                          phone
HELLO, every 500 ms until answered -------->
      <------------------------------------ HELLO_ACK
      <------------------------------------ DEVICE_INFO, MODE_CHANGE
HMD_CONFIG, APP_STATUS -------------------->
      <------------------------------------ HEAD_POSE, about 200 a second
VIDEO_CONFIG, VIDEO_FRAME ... ------------->
      <------------------------------------ VIDEO_STATS
```

USB may still hold bytes of an earlier session. So before the handshake both ends skip whatever is not a message. The PC ignores all but a
`HELLO_ACK` with its own session number. The phone ignores all but `HELLO`, and a `HELLO` with a new session number at any time means
that the PC started again: the phone drops the old session and answers.

An end that hears nothing for 3 seconds treats the other as gone. Both send `PING` at least once a second, so silence is a fault.

**HELLO**: u16 lowest and u16 highest version the PC speaks, u32 session number (random), text name of the PC.

**HELLO_ACK**: u16 version the phone chose, the highest that both speak; u16 status: 0 accepted, 1 no version in common, 2 refused by the user;
u32 session number from `HELLO`.

**DEVICE_INFO**

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u16 ×2 | Screen width and height in landscape, pixels |
| 4 | u32 | Refresh rate in millihertz, 60000 for 60 Hz |
| 8 | u32 | Codecs the phone decodes in hardware: 1 H.264, 2 H.265 |
| 12 | u16 ×3 | Largest video width, height and frame rate that every codec named above decodes |
| 18 | u16 | *zero* |
| 20 | f32 | Distance between the eyes in meters, 0.03 to 0.1 |
| 24 | f32 ×4 | Left eye: view to the left, right, top and bottom |
| 40 | f32 ×4 | Right eye: the same |
| 56 | text | Model, to show to the user |
| after it | u16 ×3 | Optional: larger limits for H.265 only. Width, height and frame rate; left out or all 0 if there are none |

A view value is the tangent of the angle from straight ahead to that edge, positive outwards, at most 5. It describes the area the phone's lens
correction reads from. **The phone corrects the lens distortion**; the PC sends undistorted images. Send `DEVICE_INFO` again if any of it changes, such as
after choosing another viewer. It must come within 3 seconds of `HELLO_ACK`. Until then the PC ignores everything but `PING`, `PONG` and `DISCONNECT`.

The limits for H.265 are for phones such as the Galaxy Note 4, which decodes H.264 up to 1920x1080 and H.265 up to 2560x1440. The PC uses them if its
hardware encodes H.265 in that size and the frame rate is not lower. An older PC ignores them. A phone that decodes only H.265 needs just the fields at offset 12.

**HMD_CONFIG**: what the PC made of it. u16 width and u16 height of one eye, u32 refresh rate of the headset in SteamVR in millihertz (it can be twice
the video's rate, which `VIDEO_CONFIG` tells), f32 distance between the eyes, then
the views as in `DEVICE_INFO`. The phone draws with these, not with its own wishes.

**CONFIG_UPDATE**: u8 key, u8 *zero*, u16 *zero*, f32 value. Keys: 1 highest bitrate in kbit/s, 2 distance between the eyes in
meters, 3 recenter the controllers (value ignored). Unknown keys are ignored.

**MODE_CHANGE**: u8: 0 the phone shows its own VR, 1 it shows the PC, 2 paused. The PC sends video only after mode 1, but the session stays. Each mode 1
starts a new stream with a keyframe.

**APP_STATUS**: u8: 0 SteamVR is not running, 1 waiting for its picture, 2 streaming, 3 problem; then a text for the user.

**DISCONNECT**: u8: 0 closing, 1 protocol error, 2 replaced by another connection, 3 the user asked for it, 4 not paired. Nothing follows it.

### Clocks

Times are monotonic nanoseconds: `SystemClock.elapsedRealtimeNanos()` on the phone, `CLOCK_MONOTONIC` on the PC. Sensor times with another base have to be
converted by the phone first. The PC works out the difference between both clocks:

- **PING**: u64 time sent. It is answered at once with
- **PONG**: u64 time sent from the ping, u64 time the ping arrived, u64 time the pong was sent.

With `t0` to `t3` as the times of ping sent, ping received, pong sent, pong received:

```
round trip = (t3 - t0) - (t2 - t1)
offset     = ((t1 - t0) + (t2 - t3)) / 2        phone clock minus PC clock
```

The PC uses the offset of the shortest round trip among the last 16.

## Tracking and controllers

Axes: +x right, +y up, -z forward; meters and radians. A quaternion (`x y z w`) turns device axes into world axes. Angular velocity is in world
axes, in rad/s.

**HEAD_POSE**

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u64 | Time the sensor measured it, phone clock |
| 8 | f32 ×4 | Orientation, recentered by the phone |
| 24 | f32 ×3 | Angular velocity |
| 36 | f32 ×3 | Position, only used if marked below |
| 48 | u8 | 1 if tracking works |
| 49 | u8 | 1 if the position was measured. A phone with only motion sensors must send 0 |
| 50 | u16 | *zero* |

Send the measured rotation, **not a predicted one**. The PC predicts, and predicting twice overshoots. Never queue poses: an unsent one is replaced by the newer one.

**CONTROLLER_POSE**, one for each hand of a controller connected to the phone, at every change and at least every 100 ms. Without one for 500 ms the controller counts as gone.
Joy-Cons are better connected to the PC itself, and then win over these.

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u64 | Time measured, phone clock |
| 8 | u8 | 0 left, 1 right |
| 9 | u8 | 1 if connected |
| 10 | u8 | 1 if the orientation can be used |
| 11 | u8 | Battery in percent, 255 unknown |
| 12 | u32 | Buttons: 1 A, 2 B, 4 system, 8 menu, 16 stick, 32 trigger, 64 grip |
| 16 | f32 ×2 | Stick, -1 to 1, right and up positive |
| 24 | f32 ×2 | Trigger and grip, 0 to 1 |
| 32 | f32 ×4 | Orientation; -z is where it points |
| 48 | f32 ×3 | Angular velocity |

**CONTROLLER_HAPTIC**: u8 hand, u8 *zero*, u16 duration in ms (0 is one short pulse), f32 frequency in Hz (0 is the phone's choice), f32 strength 0 to 1.

## Video

One H.264 or H.265 stream with both eyes side by side, left eye left. At most **2560x1440**, the screen of the Galaxy Note 4, and never
more than the phone's own screen or decoder. 8-bit 4:2:0, BT.709 limited range, Annex B, no B-frames, so each frame can be shown as soon as it is decoded.

**VIDEO_CONFIG**: u32 stream number, u8 codec (1 H.264, 2 H.265), u8 *zero*, u16 width, u16 height, u16 frames per second, u32 bitrate in kbit/s,
u16 length of codec data (at most 1024), codec data: SPS and PPS (for H.265 also VPS) with start codes, for `csd-0` of MediaCodec. It comes before
the first frame and whenever something changes, also the bitrate, with a new stream number. The next frame is then a keyframe. Frame numbers go on across streams.

**VIDEO_FRAME**: one piece of an encoded frame. Pieces come in order and pieces of two frames are never mixed, but other messages may come between them.

| Offset | Type | Field |
| --- | --- | --- |
| 0 | u32 | Stream number |
| 4 | u32 | Frame number |
| 8 | u32 | Size of the whole frame, at most 8 MiB |
| 12 | u32 | Where this piece starts in it |
| 16 | u32 | 1 for a keyframe |
| 20 | u64 | Only if the piece starts at 0: time the frame was finished, PC clock |
| 28 | f32 ×4 | Only if the piece starts at 0: head orientation it was drawn for |
| 20 or 44 | bytes | The piece, up to the end of the payload |

Just before showing a frame the phone turns it from the orientation it was drawn for to the head's latest one. That hides most of the
delay of the link for rotation.

**VIDEO_STATS**, for each frame, once it is shown or given up: u32 stream, u32 frame, u64 time received completely, u64 time decoded, u64 time
shown (phone clock, 0 if it did not happen), u32 frames dropped so far.

**VIDEO_REQUEST**: u32 stream, u32 last good frame. Asks for a keyframe, after a decoding error or with a new decoder. The PC sends at most one every 250 ms. Stream 0
means the current one; requests for an older stream are ignored.

Falling behind:

- An encoded frame is never dropped by the PC, because the next ones build on it. It skips images **before** encoding while an encoded frame is
  waiting to be sent, or too many have not been reported in `VIDEO_STATS`. That is three at first, and up to eight if the phone shows more
  pictures that way, because some decoders need several frames before they give one out. After 500 ms without a report it goes on, with a keyframe.
- The phone decodes everything and shows the newest frame.

## USB 2.0 budget

The protocol is made for a phone that only has USB 2.0. Its 480 Mbit/s leave roughly 20 to 35 MB/s for accessory mode; this has not been measured
with this project yet.

| | Bytes | Share of 20 MB/s |
| --- | --- | --- |
| Video, 2560x1440, 60 frames, 40 Mbit/s | 5.0 MB/s | 25% |
| Headers of it | under 0.5% of the video | 0.1% |
| Head poses, 200 a second, other direction | 15 KB/s | 0.1% |

What keeps it there without lowering the resolution:

- **Full transfers.** Pieces are as large as Android's buffer allows, so a frame of 83 KB is six writes.
- **Even frames.** The encoder may use only about one frame's share of the bitrate for each frame, and makes keyframes only when asked. A
  frame of 83 KB is through in about 4 ms.
- **Tracking never waits for video.** Poses go the other way. Control messages for the phone go between two pieces, so they wait for one, less than 1 ms.
- **Bitrate before resolution.** If the link is slower than expected, the PC lowers the bitrate, never the resolution.
- **Nothing sent twice.** Fields that belong to a frame are only in its first piece.

## Security

- All lengths are checked before memory is used for them. Numbers that are not finite or out of range are refused.
- Android asks the user before an app may use the accessory. The PC accepts a phone that is plugged in and answers as this app.
- Over USB the protocol is not encrypted and has no login. That is acceptable on a cable.
- Over [Wi-Fi](#wi-fi) everything is encrypted. The phone knows the PC by its certificate, and the PC knows the phone by its key.
  Both were exchanged over the cable. The PC stores only the SHA-256 of the key.
- The PC opens its port only once a phone is paired, and only answers private IPv4 addresses. Forgetting the phones closes it.
- Messages before the login are not read, except the login itself.

## Changing the protocol

- New message types, new config keys and new fields at the end of a payload do not need a new version. Old receivers ignore them.
- Anything else gets a new version number. The header, `HELLO` and `HELLO_ACK` keep their form in all versions, so two ends can always find out
  that they do not match.
- `40` to `4F` are kept free for sound.

[`linux/protocol/vectors.txt`](../linux/protocol/vectors.txt) holds one message of each type and some that must be refused, as hex with their values. The
tests of both sides read it. `linux/protocol/tests/protocol_test.cpp` also checks payload sizes, cut messages and random bytes.
