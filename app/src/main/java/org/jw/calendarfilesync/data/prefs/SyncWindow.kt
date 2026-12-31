package org.jw.calendarfilesync.data.prefs

/**
 * The window of calendar events this device mirrors.
 *
 * A `null` window (see [of]) means "unlimited" and reproduces the pre-existing behaviour of
 * exporting every event. Otherwise an event is inside the window when its [startMillis] is not
 * after [endMillis] and its end (or start, for zero-length events) is not before [startMillis],
 * i.e. an event that merely overlaps the window counts as inside it.
 */
data class SyncWindow(
    val startMillis: Long,
    val endMillis: Long,
) {
    fun contains(start: Long, end: Long?): Boolean =
        start <= endMillis && (end ?: start) >= startMillis

    companion object {
        const val DAY_MS = 86_400_000L

        fun of(pastDays: Int, futureDays: Int, now: Long): SyncWindow? {
            if (pastDays < 0 && futureDays < 0) return null
            return SyncWindow(
                startMillis = if (pastDays < 0) Long.MIN_VALUE else now - pastDays * DAY_MS,
                endMillis = if (futureDays < 0) Long.MAX_VALUE else now + futureDays * DAY_MS,
            )
        }
    }
}
