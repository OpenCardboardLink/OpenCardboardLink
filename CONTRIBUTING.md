# Contributing

Thanks for helping. [AGENTS.md](AGENTS.md) holds the full project rules; this page is the short version.

## Setup

Fork and clone, then follow the [build steps](android/README.md#build-and-install). Run the tests from
`android/`:

```bash
./gradlew testDebugUnitTest assembleDebug
```

There is no CI yet, so run this yourself before opening a pull request.

## Good places to start

- Run the app on your phone and report what breaks. Most of it is untested on hardware.
- Viewer profiles, building on the lens correction in `Lens.kt`.
- App search, favorites and recent apps.
- A media projection service, so apps can open on Android 14 and later.
- A CI workflow that runs the command above.

For anything large, open an issue first.

## Making a change

1. Branch from `main` and keep the change to one topic.
2. Follow the style of the surrounding code.
3. Put logic that needs no Android APIs in plain Kotlin and unit test it, as `Ui.kt`, `Pointer.kt` and
   `DualSense.kt` do.
4. Update the docs when behavior, controls or compatibility change.
5. Open a pull request.

## In your pull request

- What changed and why.
- What you tested, on which phone, Android version and controller.
- What you did **not** test. A passing unit test is not hardware support.

## Rules that matter most

- Standalone VR must work with no PC or network (the browser's web pages aside).
- Do not require root for core features.
- Do not claim 6DoF, or compatibility you have not seen.
- Keep every menu usable without touch.
- Treat controller, socket and web input as untrusted. The helper runs with high privilege, so take special
  care with anything it accepts.
- Never commit keys, signing files or local configuration. Only add assets you may redistribute, and say what
  their license is.

## Reporting a bug

Include the phone, Android version, whether it is rooted, how the helper was started, the controller, the steps,
and the helper output or `adb logcat` lines. Remove personal information first.
