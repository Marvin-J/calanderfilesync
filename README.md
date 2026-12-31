# Calendar File Sync

> 中文说明（含 fork 后的改进）：[README.zh-CN.md](README.zh-CN.md)

An Android app that mirrors your device calendars to a folder — one directory per calendar, one
iCalendar (`.ics`) file per event — so you can replicate that folder to other devices with
[Syncthing](https://syncthing.net/) and keep calendars in sync **both ways**.

- **One directory per calendar, one file per event** — `<calendar>/<uid>.ics` (iCalendar). Full
  fidelity: title, times, all-day, location, description, recurrence (RRULE/RDATE/EXDATE),
  reminders (VALARM), attendees, timezone, and recurring-event exceptions.
- **You choose which calendars sync** — a multi-select list in Settings. Only the calendars you
  enable are exported and imported into.
- **Bidirectional** — device edits are written to files; file changes arriving via Syncthing are
  written back to the device. Deletions propagate.
- **Efficient** — it never opens a file it doesn't have to. Because CalendarContract exposes no
  per-event last-modified timestamp, change detection uses a cheap per-event metadata signature
  (built from bulk cursor scans) plus the folder's directory metadata (modification time + size);
  events/files are read and encoded only when that cheap signal changed.
- **Background** — runs on a schedule (15 min by default, configurable) via WorkManager ordinary
  background work; restarts after reboot; also triggers near-real-time on calendar changes and on app foreground.
- **Safe by design** — deletions are the only irreversible action, so the engine refuses to
  propagate them when a whole side reads as empty or a suspiciously large fraction would be wiped
  (a transient glitch, not a real mass delete). It logs a "Safety stop" instead.
- **Modern UI** — Jetpack Compose + Material 3 (Material You dynamic color).
- **Android 16+ only** (`minSdk = 36`).

## How identity and filenames work

Every event has a stable iCalendar UID, stored in `CalendarContract.Events.UID_2445` (generated and
written back when another app left it blank, with a Room-tracked backstop in case an OEM provider
drops the write). **The filename is always `<uid>.ics` and never changes** — even when the event's
content changes.

Why not put a content hash in the filename? Because Syncthing owns conflict resolution: when two
devices edit the same event, both must write to the **same path** so Syncthing detects the
collision and produces `<uid>.sync-conflict-*.ics`. A hash-in-name scheme would make each edit a
different path, so Syncthing would never see a conflict.

Detected `*.sync-conflict-*.ics` files are surfaced in the app's **Conflicts** screen for you to
resolve ("keep device version" / "use this file"); they're never imported silently.

Calendars are matched across devices by their **directory name** (the sanitized display name). When
the sync folder contains a calendar this device doesn't have yet, it appears in
**Settings → Available in the sync folder**; tap **Import** to create it as an offline calendar (or
reuse a same-named one) and start syncing it. The app never creates calendars behind your back.

## Building

This is a standard Gradle Android project targeting Android 16 (API 36).

On this machine the toolchain lives under `~/androidbuild` (there is no system JDK/SDK/Gradle):

```bash
export JAVA_HOME=~/androidbuild/jdk/jdk-17.0.19+10
export ANDROID_HOME=~/androidbuild/sdk
export PATH="$JAVA_HOME/bin:$PATH"
GRADLE=~/androidbuild/gradle-8.13/bin/gradle

"$GRADLE" :app:assembleDebug --no-daemon        # build the APK
"$GRADLE" :app:testDebugUnitTest --no-daemon    # JVM unit tests (iCalendar round-trip, hashing, signature)
```

> **Note:** the binary `gradle/wrapper/gradle-wrapper.jar` is **not** committed. Android Studio
> recreates it on first sync, or run `gradle wrapper --gradle-version 8.13` once with a system
> Gradle.

## First run

1. Grant **Calendar** (read + write).
2. Allow **notifications** (used for occasional status/error alerts).
3. Pick the **sync folder** — the folder Syncthing will replicate (Storage Access Framework; no
   broad storage permission needed).
4. Optionally allow the app to **ignore battery optimizations** for reliable background sync.

Then open **Settings → Calendars to sync** and enable the calendars you want to export. The next
sync writes each as a directory of `.ics` files. On another device, calendars arriving via Syncthing
show under **Settings → Available in the sync folder** — tap **Import** to create and sync them.

## Syncthing setup

1. Install Syncthing on this device and your other devices.
2. Share the folder you picked between the devices.
3. Install this app on the other Android devices too. Each device keeps its own local calendars in
   sync with the shared folder.

Tip: keep the folder used **only** for these calendar files so Syncthing's conflict files stay easy
to spot.

## Settings

- **Calendars to sync** — multi-select list of the device's calendars (read-only ones are marked).
- **Sync frequency:** 15 min (default) / 30 min / 1 h / 2 h / 6 h / 12 h / daily / manual only.
- **Time range:** past/future window options (default Unlimited).
- **All files access & in-app sync folder picker** (fixes system folder picker crashes on some ROMs).
- **Change sync folder.**

## Architecture

```
ui/            Jetpack Compose screens (onboarding, home, settings, conflicts, history)
data/
  db/          Room: EventMapping (last-synced state), CalendarMapping (dir↔calendar), SyncEvent, ConflictEntry
  prefs/       DataStore settings
  calendar/    CalendarContract read/write + UID markers + change detection
  files/       SAF folder I/O — nested dirs, metadata-only listing
  ical/        iCalendar encode/decode + stable content hashing (hand-rolled, deterministic)
sync/          SyncEngine (the bidirectional algorithm), SyncWorker, SyncScheduler, BootReceiver
```

The `EventMapping` table — not the device and not the folder — is the arbiter of "what changed
since last time". A `lastContentHash` per event breaks the export↔import feedback loop so a change
the app itself just made is not re-processed on the next cycle. Dependency injection is a small
hand-rolled `AppContainer` (not Hilt).

This app is the calendar counterpart of the sibling **contactsfilesync** app and shares its design.

## Known limitations (v1)

- Calendars are matched across devices by display name; renaming a calendar looks like a
  delete + re-create.
- iCalendar timezone handling references `TZID` by name without embedding `VTIMEZONE` blocks;
  verify round-trips on your devices if you rely heavily on recurring events across regions.
- Syncthing conflict files are resolved manually, not auto-merged.
