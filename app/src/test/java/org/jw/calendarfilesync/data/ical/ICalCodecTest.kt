package org.jw.calendarfilesync.data.ical

import org.jw.calendarfilesync.data.model.Attendee
import org.jw.calendarfilesync.data.model.DtValue
import org.jw.calendarfilesync.data.model.EventException
import org.jw.calendarfilesync.data.model.EventRecord
import org.jw.calendarfilesync.data.model.Reminder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ICalCodecTest {

    // 2024-01-15T09:00:00Z and +1h
    private val start = 1_705_309_200_000L
    private val end = start + 3_600_000L

    private fun timedSample(uid: String) = EventRecord(
        uid = uid,
        title = "Team meeting; weekly",
        description = "Discuss\nmultiple, lines",
        location = "Room 1, Building A",
        start = DtValue(start, "Europe/Brussels", false),
        end = DtValue(end, "Europe/Brussels", false),
        allDay = false,
        status = 1,
        availability = 0,
        accessLevel = 2,
        rrule = listOf("FREQ=WEEKLY;BYDAY=MO"),
        reminders = listOf(Reminder(10, 1), Reminder(60, 2)),
        attendees = listOf(Attendee(email = "a@example.com", name = "Alice", relationship = 1, type = 1, status = 1)),
        organizer = Attendee(email = "org@example.com", name = "Org", relationship = 2, type = 1, status = 1),
    )

    @Test
    fun roundTripTimedEvent() {
        val original = timedSample("11111111@calendarfilesync")
        val text = ICalCodec.encode(original)
        val decoded = ICalCodec.decode(text, "unused")
        assertNotNull(decoded); decoded!!
        assertEquals(original.uid, decoded.uid)
        assertEquals(original.title, decoded.title)
        assertEquals(original.description, decoded.description)
        assertEquals(original.location, decoded.location)
        assertEquals(original.start.utcMillis, decoded.start.utcMillis)
        assertEquals("Europe/Brussels", decoded.start.tzId)
        assertEquals(original.end?.utcMillis, decoded.end?.utcMillis)
        assertEquals(original.rrule, decoded.rrule)
        assertEquals(1, decoded.status)
        assertEquals(2, decoded.accessLevel)
        assertEquals(2, decoded.reminders.size)
        assertTrue(decoded.reminders.any { it.minutes == 10 && it.method == 1 })
        assertTrue(decoded.reminders.any { it.minutes == 60 && it.method == 2 })
        assertEquals("a@example.com", decoded.attendees.first().email)
        assertEquals(1, decoded.attendees.first().status)
        assertEquals("org@example.com", decoded.organizer?.email)
    }

    @Test
    fun roundTripAllDayEvent() {
        // All-day events are stored at UTC midnight (2024-01-15T00:00:00Z).
        val midnight = 1_705_276_800_000L
        val original = EventRecord(
            uid = "allday@calendarfilesync",
            title = "Holiday",
            start = DtValue(midnight, null, allDay = true),
            end = DtValue(midnight + 86_400_000L, null, allDay = true),
            allDay = true,
        )
        val decoded = ICalCodec.decode(ICalCodec.encode(original), "unused")
        assertNotNull(decoded); decoded!!
        assertTrue(decoded.allDay)
        assertEquals(original.start.utcMillis, decoded.start.utcMillis)
        assertEquals("Holiday", decoded.title)
    }

    @Test
    fun roundTripRecurringWithException() {
        val master = timedSample("rec@calendarfilesync").copy(
            exceptions = listOf(
                EventException(
                    recurrenceId = DtValue(start + 7 * 86_400_000L, "Europe/Brussels", false),
                    cancelled = true,
                    event = null,
                ),
            ),
        )
        val decoded = ICalCodec.decode(ICalCodec.encode(master), "unused")
        assertNotNull(decoded); decoded!!
        assertEquals(1, decoded.exceptions.size)
        assertTrue(decoded.exceptions.first().cancelled)
        assertEquals(start + 7 * 86_400_000L, decoded.exceptions.first().recurrenceId.utcMillis)
    }

    @Test
    fun contentHashIsStableAndDeterministic() {
        val a = timedSample("aaaa@calendarfilesync")
        assertEquals(ICalCodec.contentHash(a), ICalCodec.contentHash(a))
        // Encoding twice must be byte-identical (no live timestamps / ordering drift).
        assertEquals(ICalCodec.encode(a), ICalCodec.encode(a))
    }

    @Test
    fun hashIsUidIndependentOfTitle() {
        val a = timedSample("aaaa@calendarfilesync")
        val b = timedSample("bbbb@calendarfilesync") // identical but different uid
        assertNotEquals(ICalCodec.contentHash(a), ICalCodec.contentHash(b))
    }

    @Test
    fun editingContentChangesHash() {
        val base = timedSample("cccc@calendarfilesync")
        val edited = base.copy(title = "Renamed meeting")
        assertNotEquals(ICalCodec.contentHash(base), ICalCodec.contentHash(edited))
    }

    @Test
    fun reminderOrderDoesNotAffectOutput() {
        val a = timedSample("dddd@calendarfilesync")
        val b = a.copy(reminders = a.reminders.reversed())
        assertEquals(ICalCodec.encode(a), ICalCodec.encode(b))
    }
}
