# RadioPit for Android

An internet radio player for Android: your stations and playlists, synced with [radiopit.fm](https://radiopit.fm).
It includes its own USB audio driver, which can play straight to an external DAC.

[Get it on Google Play](https://play.google.com/store/apps/details?id=com.radiopit) · [Web player](https://radiopit.fm) ·
[Windows app](https://github.com/andrisdru/radiopit-desktop)

<p>
  <img src="docs/screenshots/now-playing.jpg" width="200" alt="Now Playing screen with cover art, station and song title">
  <img src="docs/screenshots/library.jpg" width="200" alt="Station library with playlists">
  <img src="docs/screenshots/ask-ai.jpg" width="200" alt="Ask AI: finding stations from a sentence">
  <img src="docs/screenshots/equalizer.jpg" width="200" alt="10-band equalizer">
</p>

*The stations and songs in the pictures are made up.*

## Features

- Playlists that sync between phone, web and desktop, with sharing
- Station search by name, genre, country, language and quality, or by describing what you want to hear (Ask AI)
- Automatic reconnect after a dropout, built for patchy mobile coverage
- Chromecast, Android Auto, a home-screen widget and a Quick Settings tile
- Remote control: use the phone to steer RadioPit on another device, or the other way round
- 10-band equalizer, full-screen visualizer and song history
- **USB direct** (experimental): bypasses Android's audio system and sends the decoded stream unchanged to a USB DAC

## The USB audio driver

Android normally mixes and may resample everything it plays. With USB direct on, the app talks to the DAC itself:

- [`usb_audio.cpp`](app/src/main/cpp/usb_audio.cpp) keeps a queue of isochronous transfers running through the kernel's
  `usbfs`, and follows the DAC's own clock using its feedback endpoint. No root and no libusb.
- [`usb/`](app/src/main/java/com/radiopit/usb) reads the UAC1/UAC2 descriptors, claims the device and sets its volume.

If the DAC can't take a stream as it is, playback falls back to normal Android audio. The driver has been tested on very
little hardware so far, so reports from other DACs and phones are very welcome. Please include the output of
`adb logcat -s UsbAudio`.

## Build

You need JDK 17 or newer and the Android SDK with the NDK and CMake 3.22.1. The easiest way is to open the project in
Android Studio. From the command line, set `ANDROID_HOME` or put `sdk.dir` in `local.properties`, then:

```bash
./gradlew assembleDebug       # debug APK
./gradlew testDebugUnitTest   # unit tests
```

Your own build is signed with a different key, so it can't be installed over the Google Play version. Before you uninstall
that one, copy your account key from the app: you need it to get back into your account.

## Finding your way around

Kotlin and Jetpack Compose, in an MVVM layout. Everything is under
[`app/src/main/java/com/radiopit/`](app/src/main/java/com/radiopit):

- `service/`: background playback with Media3/ExoPlayer, and reconnecting after a dropout
- `usb/`: USB direct output; the native half is in `app/src/main/cpp/`
- `audiofx/`: the equalizer and the visualizer's data
- `data/`: the RadioPit API, live sync, remote control and station search
- `ui/`: the screens, and `RadioViewModel`, which holds the app's state
- `cast/` and `widget/`: Chromecast setup and the home-screen widget

Comments that mention `web/` or `backend/` files point to RadioPit's private server code. Release builds are minified and
debug builds are not, so try a release build too if you add code that relies on reflection, such as new Gson models.

[CLAUDE.md](CLAUDE.md) goes deeper: how each part works and which details are easy to break. Open work is in
[ROADMAP.md](ROADMAP.md).

## The server

The app uses the RadioPit API at `api.radiopit.fm`. The server itself is not open source, but its API is documented in the
[client guide](https://github.com/andrisdru/radiopit-client-docs), so you can write a client of your own.

## Contributing

Bug reports and pull requests are welcome. By sending a pull request you agree that your change is licensed under the same
terms as the rest of the project, including the additional permission below. Please report security problems privately to
contact@radiopit.fm, not in a public issue.

## Licence

Copyright © 2026 Andris ([andrisdru](https://github.com/andrisdru)).

RadioPit for Android is free software under the **GNU General Public License v3.0** ([LICENSE](LICENSE)), with an
[additional permission](LICENSE-EXCEPTION.md) to combine it with Google Play services, which Chromecast support needs.
Libraries it uses are listed in [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

**The RadioPit name and logo are not covered by the licence.** If you publish your own version, please:

- give it another name, icon and application id, so nobody mistakes it for the official app
- register your own Google Cast receiver and put its id in
  [`CastOptionsProvider.kt`](app/src/main/java/com/radiopit/cast/CastOptionsProvider.kt)
- point the source code link on the About screen at your own repository (`SOURCE_CODE_URL` in
  [`AboutScreen.kt`](app/src/main/java/com/radiopit/ui/screens/AboutScreen.kt))
- point "Rate on Google Play" in the menu at your own listing, or remove it (`PLAY_LISTING_URL` in
  [`Feedback.kt`](app/src/main/java/com/radiopit/ui/screens/Feedback.kt))
