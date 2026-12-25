# Third-party notices

RadioPit for Android is licensed under the GNU General Public License v3.0 ([LICENSE](LICENSE)) with an
[additional permission for Google Play services](LICENSE-EXCEPTION.md). None of the libraries below are copied into this
repository; Gradle downloads them, and release builds include them. Licences are the ones each library declares in its
Maven POM, checked for version 1.64.

## Apache License 2.0

Licence text: https://www.apache.org/licenses/LICENSE-2.0

- AndroidX: Jetpack Compose, Material 3, Media3/ExoPlayer, Navigation, Lifecycle, DataStore, MediaRouter, AppCompat, Core
  and their dependencies — The Android Open Source Project
- Kotlin standard library and kotlinx.coroutines — JetBrains
- Compose Multiplatform runtime, foundation and animation — JetBrains (used by Reorderable)
- Retrofit, OkHttp and Okio — Square
- Gson, Guava, Accompanist, Firebase encoders and Google DataTransport — Google
- Coil — Coil Contributors
- Reorderable (`sh.calvin.reorderable`) — Calvin Liang
- `javax.inject`

## Android Software Development Kit License (closed source)

Terms: https://developer.android.com/studio/terms

- Google Play services: `play-services-cast-framework`, `play-services-cast`, `play-services-base`,
  `play-services-basement`, `play-services-flags`, `play-services-tasks` — Google. Used for Chromecast only.

## Data and services

- Station directory data comes from the community project [Radio Browser](https://www.radio-browser.info), through
  RadioPit's own mirror.
- Cover art is looked up with Apple's iTunes Search API.
