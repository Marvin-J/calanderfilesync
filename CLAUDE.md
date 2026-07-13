# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

An Android app (Kotlin, Jetpack Compose, Material 3) that mirrors device calendars to a user-chosen
folder — **one directory per calendar, one iCalendar (`.ics`) file per event** — for bidirectional
replication to other devices via **Syncthing**. `minSdk = compileSdk = targetSdk = 36` (Android 16
only). It is the calendar counterpart of the sibling `contactsfilesync` app and was built by cloning
it and swapping the platform layer (ContactsContract → CalendarContract, vCard → iCalendar).

## Build & test

There is **no system JDK, Android SDK, or Gradle** on this machine — they were installed under
`~/androidbuild` (outside the repo) and `local.properties` points `sdk.dir` there. Every Gradle
invocation needs these env vars:

```bash
export JAVA_HOME=~/androidbuild/jdk/jdk-17.0.19+10
export ANDROID_HOME=~/androidbuild/sdk
export PATH="$JAVA_HOME/bin:$PATH"
GRADLE=~/androidbuild/gradle-8.13/bin/gradle   # use this, not ./gradlew (wrapper jar is absent)

"$GRADLE" :app:assembleDebug --no-daemon                 # build APK
"$GRADLE" :app:testDebugUnitTest --no-daemon             # JVM unit tests
"$GRADLE" :app:compileDebugKotlin --no-daemon            # fast compile-only check
```

`adb` is at `~/androidbuild/sdk/platform-tools/adb`; `aapt2` at
`~/androidbuild/sdk/build-tools/36.0.0/aapt2`. No device is normally connected.

Only **pure-JVM logic is unit-tested** (`app/src/test`): `ICalCodecTest` (iCalendar round-trip +
content hashing) and `SyncSignatureTest` (the early-out signature). Anything touching
CalendarContract / SAF / WorkManager is verified on a device — keep such logic out of `ICalCodec`
and the `signature()` helper so they stay testable.

## Architecture

The pivot type is `data/model/EventRecord` — a device-independent event (with nested exception
instances for recurring series). `CalendarRepository` (CalendarContract) ⇄ `EventRecord` ⇄
`ICalCodec` (iCalendar text). Identity is always the UID, never the title.

**`SyncEngine.sync()` is the whole system** and runs as ordered phases in one mutex-guarded cycle
(`sync/SyncEngine.kt`), with a **battery early-out**: it computes an order-independent
`signature(events, files)` from the cheap per-calendar cursor scans + one folder listing it needs
anyway, and if it equals the stored `lastSyncSignature`, it records "No changes" and returns.
Phases:

- **A — device → folder:** for each selected calendar, for each event whose cheap metadata
  `signature` changed, encode and write `<calendarDir>/<uid>.ics`.
- **B — folder → device:** for each file whose mtime/size changed and is not owned by a still-present
  device event this cycle, decode and upsert into the directory's target calendar.
- **C — deletions:** propagate missing-on-one-side removals, gated by safety guards; only for
  currently-selected calendars (deselected calendars' directories are "frozen").
- **D — conflicts:** record `*.sync-conflict-*.ics` for the UI; never auto-import them.

Key invariants (do not break):

1. **Filenames are stable `<uid>.ics`, never hash-based** — only stable paths let two devices'
   simultaneous edits collide so Syncthing produces `*.sync-conflict-*` files. Change detection uses
   directory metadata (mtime+size) and the per-event metadata signature, not the filename.
2. **`EventMapping` (Room) is the arbiter of "what changed since last sync."** `lastContentHash`
   (SHA-256 of the normalized `.ics`) breaks the export↔import feedback loop.
3. **Deletions hard-delete the mapping row** (no live tombstone), so a restored `.ics` re-imports.

### Calendar-specific notes (differ from contactsfilesync)

- **No cheap per-event timestamp exists.** CalendarContract exposes no reliable per-event
  last-modified to a non-sync adapter, so the cheap change signal is a metadata signature computed
  from three bulk cursor scans (Events row + Reminders + Attendees + exception rows) in
  `CalendarRepository.listEventScans`.
- **Stable UID = `Events.UID_2445`.** Generated and written back when blank; a
  `(localCalendarId, localEventId) → uid` association in `EventMapping` is the backstop if an OEM
  provider drops the write.
- **Imports land in an app-owned LOCAL calendar** created in sync-adapter mode
  (`CALLER_IS_SYNCADAPTER=true`, `ACCOUNT_TYPE_LOCAL`, `CAL_ACCESS_OWNER`) — see
  `CalendarRepository.ensureLocalCalendar`. A received calendar is auto-added to the selected set so
  it becomes fully bidirectional.
- **`ICalCodec` is hand-rolled, not library-backed, on purpose** (`data/ical/ICalCodec.kt`). Two
  devices must emit **byte-identical** files or Syncthing manufactures spurious conflicts; a general
  iCal library adds a live `DTSTAMP`, tzdb-dependent `VTIMEZONE` blocks, and reserialised `RRULE`.
  The codec pins `PRODID`, uses a fixed `DTSTAMP`, references `TZID` without `VTIMEZONE`, writes raw
  `RRULE`/`RDATE`/`EXDATE` strings, and sorts every repeatable collection. Android type ints are
  preserved in `X-CALFS-*` properties for a lossless app→app round trip. **No Android imports** so it
  unit-tests on the JVM. Known caveat to verify on-device: `VTIMEZONE`-free output relies on the peer
  resolving `TZID` by name; if that proves fragile for recurring events, switch the content hash to a
  canonical `EventRecord` serialization.

**Scope is a user-selected subset of calendars** (Settings → "Calendars to sync"), stored as a set
of `accountType|accountName|displayName` keys in DataStore (local `_ID` differs per device).
Cross-device calendar identity is the sanitized display name = directory name.

**DI is a hand-rolled `AppContainer`, not Hilt.** **UI** (`ui/`): Compose + Material 3, no
ViewModels — screens read repo/DAO Flows via `collectAsStateWithLifecycle` and call
repositories/`SyncScheduler` directly.

## Gotchas

- Kotlin is 2.1.20 here: **`break`/`continue` inside an inline lambda** (e.g. `?: run { … continue }`)
  is a 2.2 feature — use an explicit `if` instead.
- `ICalCodec` must stay pure-JVM; CalendarContract type ints are hardcoded there as documented stable
  constants (STATUS/ACCESS_LEVEL/AVAILABILITY, reminder method, attendee relationship/type/status).
- Reminders need `HAS_ALARM=1` and attendees need `HAS_ATTENDEE_DATA=1` on the event row or the
  provider ignores them (`CalendarRepository.baseValues`).
- Recurring events use `DURATION` (null `DTEND`); single events use `DTEND`. Handle both directions.
- All-day events are stored at UTC midnight with `EVENT_TIMEZONE = "UTC"`; iCal uses
  `DTSTART;VALUE=DATE` (exclusive end) — watch off-by-one on `DTEND`.
