# Joy-Cons

Reads a left and a right Joy-Con over Bluetooth and turns them into two VR controllers. Not tried on real Joy-Cons yet;
the tests use a simulated one.

A Joy-Con measures rotation only (3DoF). Its position is simulated: an arm model places the hand below and in front of
the head and moves it when the Joy-Con turns, and the alternate controls below move it on purpose. Nothing measures the
direction around the vertical axis, so it drifts slowly. Recenter when it is off.

## Setup

1. Pair each Joy-Con in the desktop's Bluetooth settings: hold the small round button on the rail until the lights run.
   The Joy-Cons must be off the console and off any grip that covers SL and SR.
2. Give yourself access, then disconnect and reconnect the Joy-Cons:

   ```bash
   sudo cp 71-opencardboardlink-joycon.rules /etc/udev/rules.d/
   sudo udevadm control --reload
   ```

   Steam's own udev rules may already do this.
3. Run `ocl-joycon-test`. It says what is connected or what is missing, and shows live values. Pulling a trigger
   vibrates that Joy-Con.
4. Lay both on a table for two seconds now and then. The sensors' error is learned while they lie still, which slows the
   drift.

Hold each Joy-Con upright like a TV remote, buttons up and triggers pointing away from you.

The kernel's `hid-nintendo` driver can stay loaded. Other programs, such as Steam, also see the Joy-Cons and may react
to their buttons, Home and Capture most of all.

## Buttons

| VR controller | Left Joy-Con | Right Joy-Con |
|---|---|---|
| A (lower button) | Down | A |
| B (upper button) | Up | B |
| Application menu | Left | X |
| System (SteamVR menu) | Minus or Capture | Plus or Home |
| Stick, stick press | Stick | Stick |
| Trigger (pulled or not) | ZL | ZR |
| Grip (held or not) | L | R |
| Not used | Right | Y |

## Alternate controls

SL and SR are the small buttons on the rail.

| Hold | Stick does |
|---|---|
| SL on one Joy-Con | Moves that hand forward, back, left and right, seen from where you look |
| SR on one Joy-Con | Moves that hand up, down, left and right |
| SL on both | Left stick walks, right stick crouches and stands up |
| SL and SR on one, 0.5 s | Recenters it: points it where you look and puts the hand back. It vibrates briefly |
| SL and SR on both, 0.5 s | Recenters both, and puts the body back |

Hands and body stay where they were moved to. A hand goes no further than an arm reaches, the body no further than 2 m
to each side, 1.2 m down and 0.5 m up. The game does not see the stick meanwhile, nor after letting go until the stick
has been back in the middle.
