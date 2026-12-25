# Roadmap — Android

Android-only plans. Statuses are `idea`, `designed` and `in progress`; an entry is deleted once it ships. Paths are relative to this repo; `web/` and `backend/` mean RadioPit's private server repo.

## Android playback recovery: check it on a real phone — `in progress`

**Status (2026-11-28): the fix is written, merged and in production in 1.57
(folding in 1.53-1.56, which never reached users), but verified on the emulator
only.** The original report was a player that stayed silent after a stretch of bad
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

**Status (2026-12-25):** live in 1.64 (code 44). Its rules and view-independent logic have JVM unit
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

## Android Add Station search: what the web has and Android does not — `idea`

The country list, Quality filter, search as you type and Station info shipped to
users in Android 1.61 (live on Play 2026-12-06). Gaps left against the web player:

- Language is still a free-text field; the web offers the `/json/languages` list
  (`rbLoadFilterLists()`).
- The web keeps the last search across reloads (`rp_rb_last`); Android starts
  empty each time the screen opens.
- Before 1.61 was promoted, Station info and the search had not been seen on
  screen (the emulator crashed before the reviewed build installed), nor the USB
  direct changes since 1.57 on a real phone with a DAC. Whether that was done
  before the release is not recorded; check on the Play build. The same goes for
  the ✕ in the search fields and the Reset icon, with users since 1.64: not seen
  on a device or the emulator.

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
