# Roadmap — Android

Android-only plans. Statuses are `idea`, `designed` and `in progress`; an entry is deleted once it ships. Paths are relative to this repo; `web/` and `backend/` mean RadioPit's private server repo.

## Android playback recovery: check it on a real phone — `in progress`

**Status: the fix is in the app since 1.53, but verified on the emulator only.**
The original report was a player that stayed silent after a stretch of bad
mobile coverage and did not restart by itself. What was built (stall watchdog,
bounded wake lock, a network callback that also reacts to `VALIDATED`, focus loss
during an outage, a 20 s backoff ceiling, "Reconnecting…" with Retry now) and the
log lines to follow it (`adb logcat -s RadioPlayer:I`) are in `RadioPlayerService.kt`.

Still to do:
- A real phone with the screen off and real Doze: does the service stay in the
  foreground through the idle gaps, and does the retry timer fire on time after the
  5-minute wake-lock window?
- A call or a second media app, to see what audio-focus loss really does.
- The battery-optimisation prompt, if some makers still freeze the service while
  the screen is off. No code change helps there.
- The home-screen widget does not show the "Reconnecting…" state.

Delete this entry once a real phone has confirmed the first two.

**Touches:** `RadioPlayerService.kt`, `RadioViewModel.kt`, and the
player bar and Now Playing UI. No backend or web change. No automated tests
cover this, so verify on a device.

## Android first-run genre picker: check it on a device — `in progress`

**Status:** in the app since 1.64. Its rules and view-independent logic have JVM unit
tests. It was tried on an emulator (debug build) only; the minified release build
and a real phone are still to do.

Still to do:
- On the build from Play (minified, unlike debug), create a new account:
  chips only, then a typed sentence through Ask AI, preview, "Add & play", and
  check the playlists and the playing station afterwards.
- Sign in with an existing key, and open a share link on a fresh install: the
  picker must not appear.

Delete this entry once a real phone has run it.

**Touches:** `TasteScreen.kt`, `data/taste/`, `RadioViewModel.kt`.

## Android feedback card and "Send feedback": check them on a device — `in progress`

**Status:** in the app since 1.65. When the card may ask has JVM unit tests. Tried on an
emulator: with a debug build against the real server (the card appeared after 3 minutes
of radio and a message arrived), and with a minified build against a test server (the
card, turning the phone, "Don't ask again", sending). A real phone is still to do.

Still to do, on the build from Play:
- "Send feedback" from the menu: a message goes through, and what was typed survives
  turning the phone.
- "Rate on Google Play" opens the listing.
- The card, on an account the server chooses to ask: it sits above the player bar, and
  the + button is clear of the system's navigation bar once it is gone.

Delete this entry once a real phone has run it.

**Touches:** `Feedback.kt`, `data/feedback/`, `HomeScreen.kt`, `NavGraph.kt`.

## Android opens on the last playlist: check it on a device — `in progress`

**Status (2026-12-28):** built after 1.66, not in a released version yet. Tried on a phone
emulator with a debug build only; no automated tests cover it.

Still to do, on the build from Play:
- Choose a playlist far to the right, close the app and open it again, with and without
  a network: it opens on that playlist, with its pill in view.
- Log out and sign in again: the home screen starts on All.

Delete this entry once a real phone has run it.

**Touches:** `RadioViewModel.kt`, `HomeScreen.kt`, `UserPreferences.kt`.

## Android Add Station search: what the web has and Android does not — `idea`

The country list, Quality filter and search as you type are in the app since 1.60,
Station info on a library tile since 1.61. Gaps left against the web player:

- Language is still a free-text field; the web offers the `/json/languages` list
  (`rbLoadFilterLists()`).
- The web keeps the last search across reloads (`rp_rb_last`); Android starts
  empty each time the screen opens.
- Still to check on a device, in a release build: Station info, the search, the ✕ in
  the search fields and the Reset icon, and the USB direct changes since 1.57 on a
  real phone with a DAC.

**Touches:** `AddEditStationScreen.kt`, `DirectorySearch.kt`. No
backend work; no automated tests cover these screens, so verify on a device.

## Android main screen filter: the directory section — `idea`

**Status:** the box was relabelled a filter in 1.63 (funnel icon, "Filter your stations",
"No stations match your filter"), the way the web header already is. That
relabel was done alone, on purpose, without deciding the question below.

**Left open:** Android's box is not only a filter. While the query is non-blank,
`HomeScreen.kt` also appends a "From Radio Browser directory" section (`browserResults`,
`isSearchingBrowser`, "No directory matches"), which the web box does not do. Decide:
either drop that section, so the box really is a filter and the directory lives only in
Add Station, or keep it and find wording that is true for both ("Find in your stations
and the directory"). Today the section's own heading is what tells the two apart.

**Touches:** `HomeScreen.kt`.
No backend or web change. No automated tests cover it; verify on a device. Delete this entry once decided.
