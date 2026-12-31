package org.jw.calendarfilesync.data.calendar

import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import android.provider.CalendarContract.Attendees
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import org.jw.calendarfilesync.data.model.Attendee
import org.jw.calendarfilesync.data.model.DtValue
import org.jw.calendarfilesync.data.model.EventException
import org.jw.calendarfilesync.data.model.EventRecord
import org.jw.calendarfilesync.data.model.Reminder
import org.jw.calendarfilesync.data.prefs.SyncWindow
import java.util.TimeZone
import java.util.UUID

/** One calendar on the device. [key] is the cross-cycle selection identity (local [id] varies). */
data class CalendarInfo(
    val id: Long,
    val displayName: String,
    val accountType: String?,
    val accountName: String?,
    val ownerAccount: String?,
    val color: Int?,
    val isPrimary: Boolean,
    val isWritable: Boolean,
    val isLocal: Boolean,
    val timeZone: String?,
) {
    /** Stable within a device: two calendars with the same display name are disambiguated by account. */
    val key: String get() = "${accountType ?: ""}|${accountName ?: ""}|$displayName"

    /**
     * True for Exchange ActiveSync calendars (WeCom/Outlook etc.). Any write through the provider —
     * even stamping UID_2445 or deleting an event — is synced to the server and can make it notify
     * every attendee of a meeting update/cancellation, so these calendars are treated as
     * export-only (device -> folder).
     */
    val isExchange: Boolean
        get() = accountType?.contains("exchange", ignoreCase = true) == true
}

/** Cheap change-detection row for one master event: its stable [uid] (may be null until stamped)
 *  and a [signature] over the event + its reminders/attendees/exception rows. */
data class EventMeta(
    val eventId: Long,
    val uid: String?,
    val signature: String,
)

/**
 * Reads and writes events through CalendarContract.
 *
 * The stable identity is the iCalendar UID, stored in [Events.UID_2445] (generated and written back
 * when a foreign app left it blank). Because some OEM providers drop such writes from a non-sync
 * adapter, the sync engine also keeps a `(calendarId,eventId) -> uid` association in Room as a
 * backstop, so identity is never lost.
 *
 * Imported events are written into an app-owned LOCAL calendar (see [ensureLocalCalendar]) so
 * nothing leaks to a cloud service — the calendar analogue of contacts converging to the DEVICE
 * account.
 */
class CalendarRepository(private val context: Context) {

    private val resolver get() = context.contentResolver

    /**
     * Collection URI for reading events. Passing `caller_is_syncadapter=true` makes CalendarProvider
     * also return locally-created events that don't have a UID_2445 yet (plus soft-deleted rows —
     * callers must keep filtering `DELETED = 0`). Without it, Android 16 hides such events from
     * normal collection queries (e.g. events created by WeCom/Xiaomi Calendar), so they would
     * never be exported.
     */
    private val eventsReadUri = Events.CONTENT_URI.buildUpon()
        .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
        .build()

    companion object {
        /**
         * Used only on a device with no offline calendar yet to copy an account name from. Matches
         * Etar's `offline_account_name` string (English), so a fresh device groups with Etar's own
         * offline calendars. When an offline calendar already exists, [offlineAccountName] reuses its
         * account instead — which is what adapts to Etar's localized name (e.g. Dutch "Offline agenda").
         */
        private const val DEFAULT_OFFLINE_ACCOUNT = "Offline Calendar"

        // Documented, stable CalendarContract ints (kept local for clarity).
        private const val CAL_ACCESS_CONTRIBUTOR = 500
        private const val CAL_ACCESS_OWNER = 700
    }

    // ---- calendars ----

    fun listCalendars(): List<CalendarInfo> {
        val projection = arrayOf(
            Calendars._ID,
            Calendars.CALENDAR_DISPLAY_NAME,
            Calendars.ACCOUNT_TYPE,
            Calendars.ACCOUNT_NAME,
            Calendars.OWNER_ACCOUNT,
            Calendars.CALENDAR_COLOR,
            Calendars.IS_PRIMARY,
            Calendars.CALENDAR_ACCESS_LEVEL,
            Calendars.CALENDAR_TIME_ZONE,
        )
        val out = ArrayList<CalendarInfo>()
        resolver.query(Calendars.CONTENT_URI, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val type = c.getStringOrNull(2)
                val access = if (c.isNull(7)) 0 else c.getInt(7)
                out += CalendarInfo(
                    id = c.getLong(0),
                    displayName = c.getStringOrNull(1) ?: "Calendar ${c.getLong(0)}",
                    accountType = type,
                    accountName = c.getStringOrNull(3),
                    ownerAccount = c.getStringOrNull(4),
                    color = if (c.isNull(5)) null else c.getInt(5),
                    isPrimary = !c.isNull(6) && c.getInt(6) == 1,
                    isWritable = access >= CAL_ACCESS_CONTRIBUTOR,
                    isLocal = type == CalendarContract.ACCOUNT_TYPE_LOCAL,
                    timeZone = c.getStringOrNull(8),
                )
            }
        }
        return out.sortedBy { it.displayName.lowercase() }
    }

    /**
     * Create (or reuse) an offline (device-local) calendar named [displayName]. It is placed under
     * the device's existing offline account (the one the user's own offline calendars already use,
     * e.g. Etar's "Offline calendar"/"Offline agenda") so imported calendars group with them rather
     * than each spawning its own account. Requires sync-adapter mode to insert into Calendars;
     * writing events into it afterward needs only WRITE_CALENDAR.
     */
    fun ensureLocalCalendar(displayName: String): Long? {
        val account = offlineAccountName()
        listCalendars().firstOrNull {
            it.isLocal && it.accountName == account && it.displayName == displayName
        }?.let { return it.id }

        val uri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, account)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build()
        val values = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, account)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.NAME, displayName)
            put(Calendars.CALENDAR_DISPLAY_NAME, displayName)
            put(Calendars.CALENDAR_ACCESS_LEVEL, CAL_ACCESS_OWNER)
            put(Calendars.OWNER_ACCOUNT, account)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().id)
        }
        return runCatching { resolver.insert(uri, values)?.let { ContentUris.parseId(it) } }.getOrNull()
    }

    /**
     * The account name to file imported offline calendars under. Prefers the device's existing
     * shared offline account — identified as a local account hosting a calendar whose display name
     * differs from the account name (a genuine shared account like "Offline agenda", as opposed to a
     * per-calendar account). Falls back to any local account, then to a sensible default.
     */
    private fun offlineAccountName(): String {
        val locals = listCalendars().filter { it.isLocal && !it.accountName.isNullOrBlank() }
        locals.firstOrNull { it.accountName != it.displayName }?.let { return it.accountName!! }
        locals.firstOrNull()?.let { return it.accountName!! }
        return DEFAULT_OFFLINE_ACCOUNT
    }

    // ---- change detection ----

    /**
     * Cheap metadata scan of one calendar: one master [EventMeta] per non-exception event, whose
     * [EventMeta.signature] folds in the event row, its reminders, its attendees, and any exception
     * rows — so any edit on any of those changes it. Opens no files and builds no records.
     */
    fun listEventScans(calendarId: Long, window: SyncWindow? = null): List<EventMeta> {
        val (masters, exceptionsByOriginal) = queryEventRows(calendarId, window)
        if (masters.isEmpty()) return emptyList()
        val ids = masters.keys + exceptionsByOriginal.values.flatten().map { it.eventId }
        val reminders = bulkReminders(ids)
        val attendees = bulkAttendees(ids)

        return masters.values.map { row ->
            val sb = StringBuilder(row.metaSignature())
            reminders[row.eventId]?.sortedWith(compareBy({ it.minutes }, { it.method }))
                ?.forEach { sb.append("|r:${it.minutes},${it.method}") }
            attendees[row.eventId]?.sortedWith(compareBy({ it.email ?: "" }))
                ?.forEach { sb.append("|a:${it.email},${it.status},${it.relationship},${it.type}") }
            exceptionsByOriginal[row.eventId]?.sortedBy { it.originalInstanceTime }?.forEach { ex ->
                sb.append("|x:${ex.metaSignature()}")
                reminders[ex.eventId]?.forEach { sb.append(",r${it.minutes}") }
            }
            EventMeta(eventId = row.eventId, uid = row.uid?.takeIf { it.isNotBlank() }, signature = sb.toString())
        }
    }

    /**
     * Which of [ids] still exist on the device (not deleted). Used to tell a real deletion apart
     * from an event that merely fell outside the configured sync window. Projects `_ID` only, so
     * it stays cheap even for a large calendar.
     */
    fun existingEventIds(calendarId: Long, ids: List<Long>): Set<Long> {
        if (ids.isEmpty()) return emptySet()
        val out = HashSet<Long>()
        ids.chunked(400).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = (listOf(calendarId.toString()) + chunk.map { it.toString() }).toTypedArray()
            resolver.query(
                eventsReadUri,
                arrayOf(Events._ID),
                "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0 AND ${Events._ID} IN ($placeholders)",
                args,
                null,
            )?.use { c -> while (c.moveToNext()) out += c.getLong(0) }
        }
        return out
    }

    // ---- full read ----

    /**
     * Build full [EventRecord]s for the given master events in one calendar, folding in each one's
     * exception instances. [uidByEventId] supplies the stable uid for each requested master; events
     * not listed are skipped. One cursor pass over the calendar regardless of how many are requested.
     */
    fun readEvents(
        calendarId: Long,
        uidByEventId: Map<Long, String>,
        window: SyncWindow? = null,
    ): Map<Long, EventRecord> {
        if (uidByEventId.isEmpty()) return emptyMap()
        val (masters, exceptionsByOriginal) = queryEventRows(calendarId, window)
        val wantedExceptionIds = uidByEventId.keys.flatMap { exceptionsByOriginal[it].orEmpty() }.map { it.eventId }
        val ids = uidByEventId.keys + wantedExceptionIds
        val reminders = bulkReminders(ids)
        val attendees = bulkAttendees(ids)

        val out = LinkedHashMap<Long, EventRecord>()
        for ((eventId, uid) in uidByEventId) {
            val master = masters[eventId] ?: continue
            val exRows = exceptionsByOriginal[eventId].orEmpty()
            val exceptions = exRows.map { ex ->
                val cancelled = ex.status == 2
                EventException(
                    recurrenceId = ex.recurrenceIdValue(),
                    cancelled = cancelled,
                    event = if (cancelled) null else ex.toRecord(uid, reminders[ex.eventId], attendees[ex.eventId]),
                )
            }
            out[eventId] = master.toRecord(uid, reminders[eventId], attendees[eventId]).copy(exceptions = exceptions)
        }
        return out
    }

    /**
     * Find the (oldest) non-deleted master event in [calendarId] carrying [uid], or null.
     * Used to adopt an event that already exists on the device when the Room mapping was lost
     * (fresh install / cleared data) instead of inserting a duplicate copy.
     */
    fun findEventIdByUid(calendarId: Long, uid: String): Long? {
        resolver.query(
            eventsReadUri,
            arrayOf(Events._ID),
            "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0 AND ${Events.ORIGINAL_ID} IS NULL" +
                " AND ${Events.UID_2445} = ?",
            arrayOf(calendarId.toString(), uid),
            "${Events._ID} ASC",
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return null
    }

    /**
     * Existing master event with the same title/start/all-day whose UID is blank or already [uid].
     * Covers providers that drop UID_2445 writes (e.g. Exchange/WeCom): after the mapping is lost
     * this finds the original event instead of inserting a duplicate. Events carrying a different
     * non-blank uid are never matched.
     */
    fun findEventIdByContent(calendarId: Long, record: EventRecord, uid: String): Long? {
        val sb = StringBuilder(
            "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0 AND ${Events.ORIGINAL_ID} IS NULL" +
                " AND ${Events.DTSTART} = ? AND ${Events.ALL_DAY} = ?" +
                " AND (${Events.UID_2445} IS NULL OR ${Events.UID_2445} = '' OR ${Events.UID_2445} = ?)",
        )
        val args = mutableListOf(
            calendarId.toString(),
            record.start.utcMillis.toString(),
            if (record.allDay) "1" else "0",
            uid,
        )
        if (record.title == null) {
            sb.append(" AND ${Events.TITLE} IS NULL")
        } else {
            sb.append(" AND ${Events.TITLE} = ?")
            args += record.title
        }
        resolver.query(
            eventsReadUri, arrayOf(Events._ID), sb.toString(), args.toTypedArray(), "${Events._ID} ASC",
        )?.use { c -> if (c.moveToFirst()) return c.getLong(0) }
        return null
    }

    /**
     * Groups of master events in [calendarId] that share the same app-stamped uid — leftovers of an
     * older duplicate-import bug. Only groups without any real attendee rows are returned, so
     * deleting the surplus rows cannot trigger meeting notifications. (Note: some providers set
     * HAS_ATTENDEE_DATA / ORGANIZER on ordinary personal events, so those flags are not reliable —
     * only rows in the Attendees table count.)
     */
    fun findDuplicateMasters(calendarId: Long): Map<String, List<Long>> {
        val byUid = HashMap<String, MutableList<Long>>()
        resolver.query(
            eventsReadUri,
            arrayOf(Events._ID, Events.UID_2445),
            "${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0 AND ${Events.ORIGINAL_ID} IS NULL" +
                " AND ${Events.UID_2445} IS NOT NULL AND ${Events.UID_2445} != ''",
            arrayOf(calendarId.toString()),
            "${Events._ID} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val uid = c.getStringOrNull(1) ?: continue
                if (!uid.endsWith("@calendarfilesync")) continue
                byUid.getOrPut(uid) { ArrayList() }.add(c.getLong(0))
            }
        }
        return byUid.filter { (_, ids) -> ids.size > 1 && ids.none { eventHasAttendees(it) } }
    }

    /** True if the master event still exists on the device. */
    fun eventExists(eventId: Long): Boolean =
        resolver.query(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), arrayOf(Events._ID), null, null, null)
            ?.use { it.moveToFirst() } ?: false

    /**
     * True when the event has any real attendee row. On Exchange/WeCom calendars modifying or
     * deleting such an event makes the server notify every attendee, so those rows must never be
     * written by this app. Deliberately checks the Attendees table only: some providers set
     * HAS_ATTENDEE_DATA / ORGANIZER on ordinary personal events too.
     */
    fun eventHasAttendees(eventId: Long): Boolean =
        resolver.query(
            Attendees.CONTENT_URI, arrayOf(Attendees._ID),
            "${Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()), null,
        )?.use { it.moveToFirst() } ?: false

    /** Best-effort write of the stable UID back to [Events.UID_2445]. */
    fun writeUid(eventId: Long, uid: String): Boolean {
        val values = ContentValues().apply { put(Events.UID_2445, uid) }
        return runCatching {
            resolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), values, null, null) > 0
        }.getOrDefault(false)
    }

    fun newUid(): String = "${UUID.randomUUID()}@calendarfilesync"

    // ---- write ----

    /**
     * Create or fully rewrite the event identified by [record].uid in [targetCalendarId]. Reuses
     * [existingEventId] when known. Returns the event's id.
     */
    fun upsert(record: EventRecord, targetCalendarId: Long, existingEventId: Long?): Long? {
        val eventId = if (existingEventId != null && eventExists(existingEventId)) {
            updateEvent(existingEventId, record, targetCalendarId)
            existingEventId
        } else {
            insertEvent(record, targetCalendarId) ?: return null
        }
        // Reminders + attendees: wipe and rebuild.
        resolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()))
        resolver.delete(Attendees.CONTENT_URI, "${Attendees.EVENT_ID} = ?", arrayOf(eventId.toString()))
        writeReminders(eventId, record.reminders)
        writeAttendees(eventId, record)
        // Exception instances.
        writeExceptions(eventId, record, targetCalendarId)
        return eventId
    }

    fun deleteEvent(eventId: Long): Boolean =
        runCatching {
            resolver.delete(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), null, null) > 0
        }.getOrDefault(false)

    // ---- internals: reading ----

    private class EventRow(
        val eventId: Long,
        val uid: String?,
        val title: String?,
        val description: String?,
        val location: String?,
        val dtStart: Long,
        val dtEnd: Long?,
        val duration: String?,
        val timezone: String?,
        val endTimezone: String?,
        val allDay: Boolean,
        val rrule: String?,
        val rdate: String?,
        val exrule: String?,
        val exdate: String?,
        val status: Int?,
        val availability: Int?,
        val accessLevel: Int?,
        val color: Int?,
        val originalId: Long?,
        val originalInstanceTime: Long?,
        val originalAllDay: Boolean,
    ) {
        fun metaSignature(): String =
            "$dtStart;$dtEnd;$duration;$title;$description;$location;$allDay;$rrule;$rdate;$exdate;$timezone;$status;$originalInstanceTime;$accessLevel;$availability"

        fun startValue() = DtValue(dtStart, if (allDay) null else timezone, allDay)
        fun recurrenceIdValue() = DtValue(originalInstanceTime ?: dtStart, if (originalAllDay) null else timezone, originalAllDay)

        fun toRecord(uid: String, reminders: List<Reminder>?, attendees: List<Attendee>?): EventRecord {
            val organizer = attendees?.firstOrNull { it.relationship == 2 } // RELATIONSHIP_ORGANIZER
            return EventRecord(
                uid = uid,
                title = title,
                description = description,
                location = location,
                start = startValue(),
                end = if (duration == null && dtEnd != null) DtValue(dtEnd, if (allDay) null else (endTimezone ?: timezone), allDay) else null,
                duration = duration,
                allDay = allDay,
                status = status,
                availability = availability,
                accessLevel = accessLevel,
                color = color,
                rrule = rrule.toRuleList(),
                rdate = rdate.toRuleList(),
                exrule = exrule.toRuleList(),
                exdate = exdate.toRuleList(),
                reminders = reminders.orEmpty(),
                attendees = attendees?.filter { it.relationship != 2 } ?: emptyList(),
                organizer = organizer,
            )
        }
    }

    /** One events cursor for [calendarId], split into masters (by _ID) and exceptions (by ORIGINAL_ID). */
    private fun queryEventRows(
        calendarId: Long,
        window: SyncWindow?,
    ): Pair<Map<Long, EventRow>, Map<Long, List<EventRow>>> {
        val projection = arrayOf(
            Events._ID, Events.UID_2445, Events.TITLE, Events.DESCRIPTION, Events.EVENT_LOCATION,
            Events.DTSTART, Events.DTEND, Events.DURATION, Events.EVENT_TIMEZONE, Events.EVENT_END_TIMEZONE,
            Events.ALL_DAY, Events.RRULE, Events.RDATE, Events.EXRULE, Events.EXDATE, Events.STATUS,
            Events.AVAILABILITY, Events.ACCESS_LEVEL, Events.EVENT_COLOR,
            Events.ORIGINAL_ID, Events.ORIGINAL_INSTANCE_TIME, Events.ORIGINAL_ALL_DAY,
        )
        val masters = LinkedHashMap<Long, EventRow>()
        val exceptions = HashMap<Long, MutableList<EventRow>>()

        val selection = StringBuilder("${Events.CALENDAR_ID} = ? AND ${Events.DELETED} = 0")
        val args = mutableListOf(calendarId.toString())
        if (window != null) {
            // Keep exception rows (ORIGINAL_ID set) and recurring masters (RRULE set) regardless of
            // where the window sits: dropping an exception would make a peer regenerate a cancelled
            // instance, and dropping an old series would hide an event that still repeats today.
            selection.append(
                " AND (${Events.ORIGINAL_ID} IS NOT NULL" +
                    " OR (${Events.RRULE} IS NOT NULL AND ${Events.RRULE} != '')" +
                    " OR (${Events.DTSTART} <= ?" +
                    " AND COALESCE(${Events.DTEND}, ${Events.DTSTART}) >= ?))",
            )
            args += window.endMillis.toString()
            args += window.startMillis.toString()
        }

        resolver.query(
            eventsReadUri, projection,
            selection.toString(),
            args.toTypedArray(), null,
        )?.use { c ->
            while (c.moveToNext()) {
                val row = EventRow(
                    eventId = c.getLong(0),
                    uid = c.getStringOrNull(1),
                    title = c.getStringOrNull(2),
                    description = c.getStringOrNull(3),
                    location = c.getStringOrNull(4),
                    dtStart = if (c.isNull(5)) 0 else c.getLong(5),
                    dtEnd = if (c.isNull(6)) null else c.getLong(6),
                    duration = c.getStringOrNull(7),
                    timezone = c.getStringOrNull(8),
                    endTimezone = c.getStringOrNull(9),
                    allDay = !c.isNull(10) && c.getInt(10) == 1,
                    rrule = c.getStringOrNull(11),
                    rdate = c.getStringOrNull(12),
                    exrule = c.getStringOrNull(13),
                    exdate = c.getStringOrNull(14),
                    status = if (c.isNull(15)) null else c.getInt(15),
                    availability = if (c.isNull(16)) null else c.getInt(16),
                    accessLevel = if (c.isNull(17)) null else c.getInt(17),
                    color = if (c.isNull(18)) null else c.getInt(18),
                    originalId = if (c.isNull(19)) null else c.getLong(19),
                    originalInstanceTime = if (c.isNull(20)) null else c.getLong(20),
                    originalAllDay = !c.isNull(21) && c.getInt(21) == 1,
                )
                if (row.originalId != null) {
                    exceptions.getOrPut(row.originalId) { ArrayList() }.add(row)
                } else {
                    masters[row.eventId] = row
                }
            }
        }
        return masters to exceptions
    }

    private fun bulkReminders(eventIds: Collection<Long>): Map<Long, List<Reminder>> {
        if (eventIds.isEmpty()) return emptyMap()
        val out = HashMap<Long, MutableList<Reminder>>()
        resolver.query(
            Reminders.CONTENT_URI,
            arrayOf(Reminders.EVENT_ID, Reminders.MINUTES, Reminders.METHOD),
            inClause(Reminders.EVENT_ID, eventIds), null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out.getOrPut(id) { ArrayList() }.add(
                    Reminder(minutes = if (c.isNull(1)) 0 else c.getInt(1), method = if (c.isNull(2)) 0 else c.getInt(2)),
                )
            }
        }
        return out
    }

    private fun bulkAttendees(eventIds: Collection<Long>): Map<Long, List<Attendee>> {
        if (eventIds.isEmpty()) return emptyMap()
        val out = HashMap<Long, MutableList<Attendee>>()
        resolver.query(
            Attendees.CONTENT_URI,
            arrayOf(
                Attendees.EVENT_ID, Attendees.ATTENDEE_NAME, Attendees.ATTENDEE_EMAIL,
                Attendees.ATTENDEE_RELATIONSHIP, Attendees.ATTENDEE_TYPE, Attendees.ATTENDEE_STATUS,
            ),
            inClause(Attendees.EVENT_ID, eventIds), null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out.getOrPut(id) { ArrayList() }.add(
                    Attendee(
                        name = c.getStringOrNull(1),
                        email = c.getStringOrNull(2),
                        relationship = if (c.isNull(3)) 0 else c.getInt(3),
                        type = if (c.isNull(4)) 0 else c.getInt(4),
                        status = if (c.isNull(5)) 0 else c.getInt(5),
                    ),
                )
            }
        }
        return out
    }

    // ---- internals: writing ----

    private fun baseValues(record: EventRecord, calendarId: Long): ContentValues = ContentValues().apply {
        put(Events.CALENDAR_ID, calendarId)
        put(Events.TITLE, record.title)
        put(Events.DESCRIPTION, record.description)
        put(Events.EVENT_LOCATION, record.location)
        put(Events.DTSTART, record.start.utcMillis)
        put(Events.ALL_DAY, if (record.allDay) 1 else 0)
        val tz = if (record.allDay) "UTC" else (record.start.tzId ?: TimeZone.getDefault().id)
        put(Events.EVENT_TIMEZONE, tz)
        if (record.duration != null) {
            put(Events.DURATION, record.duration)
            putNull(Events.DTEND)
        } else if (record.end != null) {
            put(Events.DTEND, record.end.utcMillis)
            putNull(Events.DURATION)
            put(Events.EVENT_END_TIMEZONE, if (record.allDay) "UTC" else (record.end.tzId ?: tz))
        }
        putRule(Events.RRULE, record.rrule)
        putRule(Events.RDATE, record.rdate)
        putRule(Events.EXRULE, record.exrule)
        putRule(Events.EXDATE, record.exdate)
        record.status?.let { put(Events.STATUS, it) }
        record.availability?.let { put(Events.AVAILABILITY, it) }
        record.accessLevel?.let { put(Events.ACCESS_LEVEL, it) }
        record.color?.let { put(Events.EVENT_COLOR, it) }
        put(Events.HAS_ALARM, if (record.reminders.isNotEmpty()) 1 else 0)
        put(Events.HAS_ATTENDEE_DATA, if (record.attendees.isNotEmpty() || record.organizer != null) 1 else 0)
    }

    private fun ContentValues.putRule(key: String, rules: List<String>) {
        if (rules.isEmpty()) putNull(key) else put(key, rules.joinToString("\n"))
    }

    private fun insertEvent(record: EventRecord, calendarId: Long): Long? {
        val values = baseValues(record, calendarId).apply { put(Events.UID_2445, record.uid) }
        return runCatching { resolver.insert(Events.CONTENT_URI, values)?.let { ContentUris.parseId(it) } }.getOrNull()
    }

    private fun updateEvent(eventId: Long, record: EventRecord, calendarId: Long) {
        val values = baseValues(record, calendarId).apply { put(Events.UID_2445, record.uid) }
        runCatching { resolver.update(ContentUris.withAppendedId(Events.CONTENT_URI, eventId), values, null, null) }
    }

    private fun writeReminders(eventId: Long, reminders: List<Reminder>) {
        reminders.forEach { r ->
            val v = ContentValues().apply {
                put(Reminders.EVENT_ID, eventId)
                put(Reminders.MINUTES, r.minutes)
                put(Reminders.METHOD, r.method)
            }
            runCatching { resolver.insert(Reminders.CONTENT_URI, v) }
        }
    }

    private fun writeAttendees(eventId: Long, record: EventRecord) {
        val all = buildList {
            record.organizer?.let { add(it.copy(relationship = 2)) } // RELATIONSHIP_ORGANIZER
            addAll(record.attendees)
        }
        all.forEach { a ->
            val v = ContentValues().apply {
                put(Attendees.EVENT_ID, eventId)
                put(Attendees.ATTENDEE_NAME, a.name)
                put(Attendees.ATTENDEE_EMAIL, a.email)
                put(Attendees.ATTENDEE_RELATIONSHIP, a.relationship)
                put(Attendees.ATTENDEE_TYPE, a.type)
                put(Attendees.ATTENDEE_STATUS, a.status)
            }
            runCatching { resolver.insert(Attendees.CONTENT_URI, v) }
        }
    }

    /** Recreate the master's overridden/cancelled instances via the exception content URI. */
    private fun writeExceptions(masterId: Long, record: EventRecord, calendarId: Long) {
        record.exceptions.forEach { ex ->
            val exUri = ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, masterId)
            val values = ContentValues().apply {
                put(Events.ORIGINAL_INSTANCE_TIME, ex.recurrenceId.utcMillis)
                put(Events.ORIGINAL_ALL_DAY, if (ex.recurrenceId.allDay) 1 else 0)
                if (ex.cancelled) {
                    put(Events.STATUS, Events.STATUS_CANCELED)
                } else ex.event?.let { e ->
                    put(Events.TITLE, e.title)
                    put(Events.DESCRIPTION, e.description)
                    put(Events.EVENT_LOCATION, e.location)
                    put(Events.DTSTART, e.start.utcMillis)
                    e.end?.let { put(Events.DTEND, it.utcMillis) }
                    put(Events.ALL_DAY, if (e.allDay) 1 else 0)
                    put(Events.EVENT_TIMEZONE, if (e.allDay) "UTC" else (e.start.tzId ?: TimeZone.getDefault().id))
                    e.status?.let { put(Events.STATUS, it) }
                }
            }
            runCatching { resolver.insert(exUri, values) }
        }
    }

    // ---- helpers ----

    private fun inClause(column: String, ids: Collection<Long>): String =
        "$column IN (${ids.joinToString(",")})"

    private fun android.database.Cursor.getStringOrNull(idx: Int): String? =
        if (isNull(idx)) null else getString(idx)
}

private fun String?.toRuleList(): List<String> =
    this?.split("\n")?.map { it.trim() }?.filter { it.isNotBlank() } ?: emptyList()
