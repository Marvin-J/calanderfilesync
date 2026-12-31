package org.jw.calendarfilesync.data.model

/**
 * A device-independent representation of a single calendar event (a recurring master carries its
 * overridden/cancelled instances in [exceptions]).
 *
 * This is the pivot between [org.jw.calendarfilesync.data.calendar.CalendarRepository]
 * (CalendarContract) and [org.jw.calendarfilesync.data.ical.ICalCodec] (an iCalendar file).
 * Identity is the [uid] only — never the title — so events with identical titles are handled
 * correctly. The exact Android type integers ([status], [availability], [accessLevel], reminder
 * [Reminder.method], attendee [Attendee.relationship]/[Attendee.type]/[Attendee.status]) are kept
 * verbatim so a round trip between two instances of this app is lossless.
 */
data class EventRecord(
    val uid: String,
    val title: String? = null,
    val description: String? = null,
    val location: String? = null,
    /** Start instant. Required for a real event; recurring masters keep [duration] instead of [end]. */
    val start: DtValue,
    /** End instant. Null when [duration] is used (recurring events). */
    val end: DtValue? = null,
    /** RFC 5545 duration (e.g. "PT1H"). Set for recurring masters; mutually exclusive with [end]. */
    val duration: String? = null,
    val allDay: Boolean = false,
    /** CalendarContract.Events.STATUS int (CONFIRMED=1, TENTATIVE=0, CANCELED=2), or null. */
    val status: Int? = null,
    /** CalendarContract.Events.AVAILABILITY int (BUSY=0, FREE=1) → iCal TRANSP, or null. */
    val availability: Int? = null,
    /** CalendarContract.Events.ACCESS_LEVEL int → iCal CLASS, or null. */
    val accessLevel: Int? = null,
    /** CalendarContract.Events.EVENT_COLOR int, or null. */
    val color: Int? = null,
    val rrule: List<String> = emptyList(),
    val rdate: List<String> = emptyList(),
    val exrule: List<String> = emptyList(),
    val exdate: List<String> = emptyList(),
    val reminders: List<Reminder> = emptyList(),
    val attendees: List<Attendee> = emptyList(),
    val organizer: Attendee? = null,
    /** Overridden or cancelled instances of a recurring master; each shares [uid]. */
    val exceptions: List<EventException> = emptyList(),
)

/** A date-time value: [utcMillis] since the epoch, plus its timezone / all-day flag. */
data class DtValue(
    val utcMillis: Long,
    val tzId: String? = null,
    val allDay: Boolean = false,
)

/** A reminder: [minutes] before the event, and the CalendarContract.Reminders.METHOD int. */
data class Reminder(
    val minutes: Int,
    val method: Int = 0, // Reminders.METHOD_DEFAULT
)

/** An attendee. Android type ints are preserved for a lossless round trip. */
data class Attendee(
    val email: String? = null,
    val name: String? = null,
    val relationship: Int = 0, // Attendees.RELATIONSHIP_NONE
    val type: Int = 0, // Attendees.TYPE_NONE
    val status: Int = 0, // Attendees.ATTENDEE_STATUS_NONE
)

/**
 * One instance of a recurring series that differs from the rule. [recurrenceId] is the original
 * instance start (CalendarContract ORIGINAL_INSTANCE_TIME). [cancelled] events carry a null
 * [event]; overridden instances carry the replacement [event].
 */
data class EventException(
    val recurrenceId: DtValue,
    val cancelled: Boolean,
    val event: EventRecord? = null,
)
