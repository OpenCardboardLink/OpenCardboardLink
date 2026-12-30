# Contributing

Thanks for helping. [AGENTS.md](AGENTS.md) holds the full project rules; this page is the short version.

## Setup

Fork and clone, then follow the [build steps](android/README.md#build). Run the tests from
`android/`:

```bash
./gradlew testDebugUnitTest assembleDebug
```

GitHub runs the unit tests on every pull request.

## Good places to start

- Run the app on your phone and report what breaks. Most of it is untested on hardware.
- Go through the [phone checklist](ROADMAP.md#phone-checklist).
- Trying app windows on Android 14 and later.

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

## Making a release (maintainers)

1. Raise `versionCode` and `versionName` in `android/app/build.gradle.kts`, and the version in `android/README.md` and `AGENTS.md`.
2. Run `./gradlew assembleRelease` and sign the APK with the same key as the releases before it, or it cannot update them.
3. Name it exactly `OpenCardboardLink.apk` and attach it to a release that is not marked as a prerelease. The website links to
   `releases/latest/download/OpenCardboardLink.apk`.

## Reporting a bug

Include the phone, Android version, whether it is rooted, how the helper was started, the controller, the steps,
and the helper output or `adb logcat` lines. Remove personal information first.
