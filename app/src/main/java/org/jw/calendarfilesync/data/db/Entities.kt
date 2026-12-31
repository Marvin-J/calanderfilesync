package org.jw.calendarfilesync.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * The record of what the app last synced for one event. This table — not the phone and not the
 * folder — is the arbiter of "has anything changed since last time".
 */
@Entity(
    tableName = "event_mapping",
    indices = [
        Index(value = ["localCalendarId", "localEventId"]),
        Index(value = ["lastFileDocId"]),
    ],
)
data class EventMapping(
    @PrimaryKey val uid: String,
    /** Sanitized display name of the calendar directory this event's file lives in. */
    val calendarDirName: String,
    /** CalendarContract Calendars._ID the event currently lives in on this device. */
    val localCalendarId: Long?,
    /** CalendarContract Events._ID; the backstop identity link when UID_2445 can't be written. */
    val localEventId: Long?,
    /** Cheap per-event metadata signature recorded at last export (the "changed?" signal). */
    val lastPhoneSignature: String? = null,
    /** SAF document id of the event's file, if present. */
    val lastFileDocId: String? = null,
    val lastFileModified: Long = 0,
    val lastFileSize: Long = 0,
    /** SHA-256 of the normalized iCalendar we last wrote/read; breaks export↔import loops. */
    val lastContentHash: String? = null,
    /** True once the event has been deleted on both sides (kept briefly to avoid resurrection). */
    val deletedTombstone: Boolean = false,
    /**
     * True when the event falls outside the configured sync window. Its file (and its device
     * event) are left alone: no export, no import, and — crucially — no deletion propagation,
     * because "not scanned" must never be mistaken for "deleted".
     */
    val outOfWindow: Boolean = false,
    val lastSyncedAt: Long = 0,
)

/**
 * Maps a synced calendar directory (the cross-device identity) to a local calendar on this device.
 * [isAppOwnedLocal] is true when we created the calendar as the import target for a directory that
 * had no matching device calendar.
 */
@Entity(tableName = "calendar_mapping")
data class CalendarMapping(
    @PrimaryKey val directoryName: String,
    val localCalendarId: Long?,
    val accountType: String?,
    val accountName: String?,
    val displayName: String,
    val isAppOwnedLocal: Boolean = false,
    val lastKnownDirDocId: String? = null,
)

@Entity(tableName = "sync_event")
data class SyncEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val timestamp: Long,
    /** One of SyncEventType names. */
    val type: String,
    val uid: String? = null,
    val message: String,
)

enum class SyncEventType { EXPORT, IMPORT, DELETE_PHONE, DELETE_FILE, CONFLICT, INFO, ERROR }

/** A Syncthing conflict file (`<uid>.sync-conflict-*.ics`) awaiting manual resolution. */
@Entity(tableName = "conflict_entry")
data class ConflictEntry(
    @PrimaryKey val docId: String,
    val fileName: String,
    /** The calendar directory the conflict file lives in. */
    val calendarDir: String,
    val uid: String?,
    val modified: Long,
    val firstSeen: Long,
)
