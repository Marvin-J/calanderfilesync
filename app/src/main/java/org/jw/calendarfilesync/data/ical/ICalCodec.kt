package org.jw.calendarfilesync.data.ical

import org.jw.calendarfilesync.data.model.Attendee
import org.jw.calendarfilesync.data.model.DtValue
import org.jw.calendarfilesync.data.model.EventException
import org.jw.calendarfilesync.data.model.EventRecord
import org.jw.calendarfilesync.data.model.Reminder
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Converts [EventRecord] ⇄ iCalendar (RFC 5545) text and derives a stable content hash.
 *
 * This is hand-rolled rather than library-backed on purpose: two devices must emit **byte-identical**
 * files for the same logical event, or Syncthing manufactures spurious `*.sync-conflict-*` files.
 * A general iCalendar library auto-generates a live `DTSTAMP`, embeds `VTIMEZONE` blocks whose text
 * varies with the JVM's tz database, and reserialises `RRULE` through structured objects — all
 * non-deterministic. Here every byte is under our control: fixed `PRODID`, a fixed `DTSTAMP`, `TZID`
 * references without `VTIMEZONE`, raw `RRULE`/`RDATE`/`EXDATE` strings exactly as Android stores
 * them, and every repeatable collection sorted. The exact Android type integers are preserved in
 * `X-CALFS-*` properties so an app→app round trip is lossless, while standard `STATUS`/`TRANSP`/
 * `CLASS`/`ATTENDEE` keep the file readable by other calendar apps.
 *
 * Pure Kotlin/Java — no Android framework calls — so it is unit-testable on the JVM.
 */
object ICalCodec {

    const val PRODID = "-//jw//calendarfilesync//EN"

    /** Fixed DTSTAMP: this app treats events as content, not messages, so the "sent" time is
     *  irrelevant — pinning it keeps output reproducible across devices and time. */
    private const val FIXED_DTSTAMP = "19700101T000000Z"

    private const val X_METHOD = "X-CALFS-METHOD"
    private const val X_REL = "X-CALFS-REL"
    private const val X_TYPE = "X-CALFS-TYPE"
    private const val X_PARTSTAT = "X-CALFS-PARTSTAT"
    private const val X_COLOR = "X-CALFS-COLOR"
    private const val X_AVAIL = "X-CALFS-AVAILABILITY"

    private val DATE = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val DATETIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    // ---- encode ----

    fun encode(record: EventRecord): String {
        val sb = StringBuilder()
        sb.appendLine("BEGIN:VCALENDAR")
        sb.appendLine("VERSION:2.0")
        sb.appendLine("PRODID:$PRODID")
        sb.appendLine("CALSCALE:GREGORIAN")
        appendVEvent(sb, record, recurrenceId = null)
        // Exceptions share the UID and carry a RECURRENCE-ID; sorted for determinism.
        record.exceptions.sortedBy { it.recurrenceId.utcMillis }.forEach { ex ->
            val base = ex.event?.copy(uid = record.uid) ?: cancelledStub(record.uid, ex)
            appendVEvent(sb, base, recurrenceId = ex.recurrenceId, forceCancelled = ex.cancelled)
        }
        sb.append("END:VCALENDAR\r\n")
        return sb.toString()
    }

    private fun cancelledStub(uid: String, ex: EventException) =
        EventRecord(uid = uid, start = ex.recurrenceId, allDay = ex.recurrenceId.allDay)

    private fun StringBuilder.appendLine(line: String) {
        fold(line, this)
        append("\r\n")
    }

    private fun appendVEvent(
        sb: StringBuilder,
        e: EventRecord,
        recurrenceId: DtValue?,
        forceCancelled: Boolean = false,
    ) {
        sb.appendLine("BEGIN:VEVENT")
        sb.appendLine("UID:${escape(e.uid)}")
        sb.appendLine("DTSTAMP:$FIXED_DTSTAMP")
        sb.appendLine(dtProperty("DTSTART", e.start))
        when {
            e.duration != null -> sb.appendLine("DURATION:${e.duration}")
            e.end != null -> sb.appendLine(dtProperty("DTEND", e.end))
        }
        recurrenceId?.let { sb.appendLine(dtProperty("RECURRENCE-ID", it)) }
        e.title?.let { sb.appendLine("SUMMARY:${escape(it)}") }
        e.description?.let { sb.appendLine("DESCRIPTION:${escape(it)}") }
        e.location?.let { sb.appendLine("LOCATION:${escape(it)}") }
        e.rrule.forEach { sb.appendLine("RRULE:$it") }
        e.rdate.sorted().forEach { sb.appendLine("RDATE:$it") }
        e.exrule.forEach { sb.appendLine("EXRULE:$it") }
        e.exdate.sorted().forEach { sb.appendLine("EXDATE:$it") }
        val status = if (forceCancelled) 2 else e.status
        status?.let { sb.appendLine("STATUS:${statusText(it)}") }
        e.availability?.let {
            sb.appendLine("TRANSP:${if (it == 1) "TRANSPARENT" else "OPAQUE"}") // AVAILABILITY_FREE=1
            sb.appendLine("$X_AVAIL:$it")
        }
        e.accessLevel?.let { sb.appendLine("CLASS:${classText(it)}") }
        e.color?.let { sb.appendLine("$X_COLOR:$it") }
        e.organizer?.let { sb.appendLine(attendeeProperty("ORGANIZER", it)) }
        e.attendees.sortedWith(compareBy({ it.email ?: "" }, { it.name ?: "" })).forEach {
            sb.appendLine(attendeeProperty("ATTENDEE", it))
        }
        e.reminders.sortedWith(compareBy({ it.minutes }, { it.method })).forEach { appendAlarm(sb, it) }
        sb.appendLine("END:VEVENT")
    }

    private fun appendAlarm(sb: StringBuilder, r: Reminder) {
        sb.appendLine("BEGIN:VALARM")
        sb.appendLine("ACTION:DISPLAY")
        sb.appendLine("DESCRIPTION:Reminder")
        // Negative duration = before start. 0 → PT0M.
        sb.appendLine("TRIGGER:-PT${r.minutes}M")
        sb.appendLine("$X_METHOD:${r.method}")
        sb.appendLine("END:VALARM")
    }

    private fun dtProperty(name: String, dt: DtValue): String {
        if (dt.allDay) {
            val d = Instant.ofEpochMilli(dt.utcMillis).atZone(ZoneOffset.UTC).toLocalDate()
            return "$name;VALUE=DATE:${d.format(DATE)}"
        }
        val zone = dt.tzId?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        return if (zone != null) {
            val local = Instant.ofEpochMilli(dt.utcMillis).atZone(zone).toLocalDateTime()
            "$name;TZID=${dt.tzId}:${local.format(DATETIME)}"
        } else {
            // No timezone, or an id the JVM can't resolve → write a UTC instant.
            val utc = Instant.ofEpochMilli(dt.utcMillis).atZone(ZoneOffset.UTC).toLocalDateTime()
            "$name:${utc.format(DATETIME)}Z"
        }
    }

    private fun attendeeProperty(name: String, a: Attendee): String {
        val params = StringBuilder()
        a.name?.let { params.append(";CN=${escapeParam(it)}") }
        params.append(";$X_REL=${a.relationship};$X_TYPE=${a.type};$X_PARTSTAT=${a.status}")
        // Best-effort standard params for third-party readers.
        params.append(";PARTSTAT=${partstatText(a.status)}")
        val value = a.email?.let { "mailto:$it" } ?: "invalid:nomail"
        return "$name$params:$value"
    }

    // ---- decode ----

    /** Parse iCalendar text. [fallbackUid] is used when a VEVENT carries no UID. */
    fun decode(text: String, fallbackUid: String): EventRecord? {
        val lines = unfold(text)
        // Split into VEVENT blocks (ignoring VALARM nesting handled inline).
        val events = ArrayList<ParsedEvent>()
        var i = 0
        while (i < lines.size) {
            if (lines[i].name.equals("BEGIN", true) && lines[i].value.equals("VEVENT", true)) {
                val (parsed, next) = parseVEvent(lines, i + 1, fallbackUid)
                events.add(parsed)
                i = next
            } else i++
        }
        if (events.isEmpty()) return null
        val master = events.firstOrNull { it.recurrenceId == null } ?: events.first()
        val exceptions = events.filter { it.recurrenceId != null }.map { pe ->
            EventException(
                recurrenceId = pe.recurrenceId!!,
                cancelled = pe.record.status == 2,
                event = if (pe.record.status == 2) null else pe.record,
            )
        }
        return master.record.copy(uid = master.record.uid, exceptions = exceptions)
    }

    private class ParsedEvent(val record: EventRecord, val recurrenceId: DtValue?)

    private fun parseVEvent(lines: List<Line>, start: Int, fallbackUid: String): Pair<ParsedEvent, Int> {
        var uid: String? = null
        var summary: String? = null
        var description: String? = null
        var location: String? = null
        var dtStart: DtValue? = null
        var dtEnd: DtValue? = null
        var duration: String? = null
        var recurrenceId: DtValue? = null
        val rrule = ArrayList<String>()
        val rdate = ArrayList<String>()
        val exrule = ArrayList<String>()
        val exdate = ArrayList<String>()
        var status: Int? = null
        var availability: Int? = null
        var accessLevel: Int? = null
        var color: Int? = null
        var organizer: Attendee? = null
        val attendees = ArrayList<Attendee>()
        val reminders = ArrayList<Reminder>()

        var i = start
        while (i < lines.size) {
            val ln = lines[i]
            if (ln.name.equals("END", true) && ln.value.equals("VEVENT", true)) { i++; break }
            if (ln.name.equals("BEGIN", true) && ln.value.equals("VALARM", true)) {
                val (rem, next) = parseValarm(lines, i + 1)
                if (rem != null) reminders.add(rem)
                i = next
                continue
            }
            when (ln.name.uppercase()) {
                "UID" -> uid = unescape(ln.value)
                "SUMMARY" -> summary = unescape(ln.value)
                "DESCRIPTION" -> description = unescape(ln.value)
                "LOCATION" -> location = unescape(ln.value)
                "DTSTART" -> dtStart = parseDt(ln)
                "DTEND" -> dtEnd = parseDt(ln)
                "DURATION" -> duration = ln.value
                "RECURRENCE-ID" -> recurrenceId = parseDt(ln)
                "RRULE" -> rrule.add(ln.value)
                "RDATE" -> rdate.add(ln.value)
                "EXRULE" -> exrule.add(ln.value)
                "EXDATE" -> exdate.add(ln.value)
                "STATUS" -> status = statusInt(ln.value)
                "TRANSP" -> if (availability == null) availability = if (ln.value.equals("TRANSPARENT", true)) 1 else 0
                X_AVAIL -> availability = ln.value.trim().toIntOrNull()
                "CLASS" -> accessLevel = classInt(ln.value)
                X_COLOR -> color = ln.value.trim().toIntOrNull()
                "ORGANIZER" -> organizer = parseAttendee(ln)
                "ATTENDEE" -> attendees.add(parseAttendee(ln))
            }
            i++
        }

        val record = EventRecord(
            uid = uid?.takeIf { it.isNotBlank() } ?: fallbackUid,
            title = summary,
            description = description,
            location = location,
            start = dtStart ?: DtValue(0, null, false),
            end = if (duration == null) dtEnd else null,
            duration = duration,
            allDay = dtStart?.allDay ?: false,
            status = status,
            availability = availability,
            accessLevel = accessLevel,
            color = color,
            rrule = rrule,
            rdate = rdate,
            exrule = exrule,
            exdate = exdate,
            reminders = reminders,
            attendees = attendees,
            organizer = organizer,
        )
        return ParsedEvent(record, recurrenceId) to i
    }

    private fun parseValarm(lines: List<Line>, start: Int): Pair<Reminder?, Int> {
        var minutes: Int? = null
        var method = 0
        var i = start
        while (i < lines.size) {
            val ln = lines[i]
            if (ln.name.equals("END", true) && ln.value.equals("VALARM", true)) { i++; break }
            when (ln.name.uppercase()) {
                "TRIGGER" -> minutes = parseTriggerMinutes(ln.value)
                X_METHOD -> method = ln.value.trim().toIntOrNull() ?: 0
            }
            i++
        }
        return (minutes?.let { Reminder(it, method) }) to i
    }

    /** Parse a "-PT30M" / "-PT1H" / "-P1D" style trigger into minutes-before-start. */
    private fun parseTriggerMinutes(raw: String): Int? {
        val v = raw.trim()
        val negative = v.startsWith("-")
        val body = v.trimStart('-', '+')
        if (!body.startsWith("P")) return null
        var minutes = 0
        var num = StringBuilder()
        var inTime = false
        for (c in body.drop(1)) {
            when {
                c == 'T' -> inTime = true
                c.isDigit() -> num.append(c)
                else -> {
                    val n = num.toString().toIntOrNull() ?: 0
                    num = StringBuilder()
                    minutes += when (c) {
                        'W' -> n * 7 * 24 * 60
                        'D' -> n * 24 * 60
                        'H' -> if (inTime) n * 60 else 0
                        'M' -> if (inTime) n else 0
                        'S' -> 0
                        else -> 0
                    }
                }
            }
        }
        return if (negative) minutes else -minutes // Android stores "minutes before" as a positive number
    }

    private fun parseDt(ln: Line): DtValue {
        val isDate = ln.params["VALUE"]?.equals("DATE", true) == true || (ln.value.length == 8 && !ln.value.contains('T'))
        val tzId = ln.params["TZID"]
        val v = ln.value.trim()
        return when {
            isDate -> {
                val d = LocalDate.parse(v, DATE)
                DtValue(d.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), null, allDay = true)
            }
            v.endsWith("Z") -> {
                val ldt = LocalDateTime.parse(v.dropLast(1), DATETIME)
                DtValue(ldt.toInstant(ZoneOffset.UTC).toEpochMilli(), null, false)
            }
            tzId != null -> {
                val ldt = LocalDateTime.parse(v, DATETIME)
                val zone = runCatching { ZoneId.of(tzId) }.getOrDefault(ZoneOffset.UTC)
                DtValue(ldt.atZone(zone).toInstant().toEpochMilli(), tzId, false)
            }
            else -> { // floating → treat as UTC
                val ldt = LocalDateTime.parse(v, DATETIME)
                DtValue(ldt.toInstant(ZoneOffset.UTC).toEpochMilli(), null, false)
            }
        }
    }

    private fun parseAttendee(ln: Line): Attendee {
        val email = ln.value.substringAfter("mailto:", "").takeIf { it.isNotBlank() && ln.value.startsWith("mailto:", true) }
            ?: ln.value.substringAfter(":", "").takeIf { it.contains("@") }
        return Attendee(
            email = email,
            name = ln.params["CN"]?.let { unescape(it) },
            relationship = ln.params[X_REL]?.toIntOrNull() ?: 0,
            type = ln.params[X_TYPE]?.toIntOrNull() ?: 0,
            status = ln.params[X_PARTSTAT]?.toIntOrNull() ?: partstatInt(ln.params["PARTSTAT"]),
        )
    }

    // ---- content hash ----

    fun contentHash(record: EventRecord): String = sha256(encode(record))

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    // ---- type mapping (documented stable CalendarContract ints, kept local for JVM tests) ----

    private fun statusText(i: Int) = when (i) {
        0 -> "TENTATIVE"; 2 -> "CANCELLED"; else -> "CONFIRMED" // STATUS_TENTATIVE=0, CANCELED=2, CONFIRMED=1
    }
    private fun statusInt(s: String) = when (s.trim().uppercase()) {
        "TENTATIVE" -> 0; "CANCELLED" -> 2; else -> 1
    }
    // CalendarContract.Events: ACCESS_DEFAULT=0, ACCESS_CONFIDENTIAL=1, ACCESS_PRIVATE=2, ACCESS_PUBLIC=3
    private fun classText(i: Int) = when (i) {
        2 -> "PRIVATE"; 1 -> "CONFIDENTIAL"; 3 -> "PUBLIC"; else -> "PUBLIC"
    }
    private fun classInt(s: String) = when (s.trim().uppercase()) {
        "PRIVATE" -> 2; "CONFIDENTIAL" -> 1; "PUBLIC" -> 3; else -> 0
    }
    private fun partstatText(i: Int) = when (i) {
        1 -> "ACCEPTED"; 2 -> "DECLINED"; 4 -> "TENTATIVE"; 3 -> "NEEDS-ACTION"; else -> "NEEDS-ACTION"
    }
    private fun partstatInt(s: String?) = when (s?.trim()?.uppercase()) {
        "ACCEPTED" -> 1; "DECLINED" -> 2; "TENTATIVE" -> 4; "NEEDS-ACTION" -> 3; else -> 0
    }

    // ---- RFC 5545 line handling ----

    /** Fold a content line to <=75 octets per RFC 5545 (continuation lines start with a space). */
    private fun fold(line: String, out: StringBuilder) {
        val bytes = line.toByteArray(Charsets.UTF_8)
        if (bytes.size <= 75) { out.append(line); return }
        var count = 0
        var first = true
        // Fold on character boundaries, budgeting by UTF-8 byte length.
        val sb = StringBuilder()
        for (ch in line) {
            val chBytes = ch.toString().toByteArray(Charsets.UTF_8).size
            val limit = if (first) 75 else 74 // continuation lines are prefixed with one space
            if (count + chBytes > limit) {
                out.append(sb).append("\r\n ")
                sb.setLength(0)
                count = 0
                first = false
            }
            sb.append(ch)
            count += chBytes
        }
        out.append(sb)
    }

    private data class Line(val name: String, val params: Map<String, String>, val value: String)

    /** Unfold folded lines and split each into name, params, value. */
    private fun unfold(text: String): List<Line> {
        val raw = text.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val logical = ArrayList<String>()
        for (l in raw) {
            if (l.isEmpty()) continue
            if ((l.startsWith(" ") || l.startsWith("\t")) && logical.isNotEmpty()) {
                logical[logical.size - 1] = logical.last() + l.substring(1)
            } else {
                logical.add(l)
            }
        }
        return logical.mapNotNull { parseLine(it) }
    }

    private fun parseLine(line: String): Line? {
        val colon = indexOfUnquoted(line, ':')
        if (colon < 0) return null
        val namePart = line.substring(0, colon)
        val value = line.substring(colon + 1)
        val segs = splitUnquoted(namePart, ';')
        if (segs.isEmpty()) return null
        val name = segs[0]
        val params = LinkedHashMap<String, String>()
        for (k in 1 until segs.size) {
            val eq = segs[k].indexOf('=')
            if (eq > 0) {
                val pv = segs[k].substring(eq + 1).trim().removeSurrounding("\"")
                params[segs[k].substring(0, eq).uppercase()] = pv
            }
        }
        return Line(name, params, value)
    }

    private fun indexOfUnquoted(s: String, ch: Char): Int {
        var quoted = false
        for (idx in s.indices) {
            val c = s[idx]
            if (c == '"') quoted = !quoted
            else if (c == ch && !quoted) return idx
        }
        return -1
    }

    private fun splitUnquoted(s: String, ch: Char): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        var quoted = false
        for (c in s) {
            when {
                c == '"' -> { quoted = !quoted; sb.append(c) }
                c == ch && !quoted -> { out.add(sb.toString()); sb.setLength(0) }
                else -> sb.append(c)
            }
        }
        out.add(sb.toString())
        return out
    }

    // TEXT value escaping per RFC 5545 §3.3.11
    private fun escape(v: String): String = v
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace(";", "\\;")
        .replace(",", "\\,")

    private fun unescape(v: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < v.length) {
            val c = v[i]
            if (c == '\\' && i + 1 < v.length) {
                when (val n = v[i + 1]) {
                    'n', 'N' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    ';' -> sb.append(';')
                    ',' -> sb.append(',')
                    else -> sb.append(n)
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private fun escapeParam(v: String): String =
        if (v.any { it == ';' || it == ':' || it == ',' }) "\"" + v.replace("\"", "") + "\"" else v
}
