package org.jw.calendarfilesync.sync

import org.jw.calendarfilesync.data.calendar.EventMeta
import org.jw.calendarfilesync.data.files.RemoteFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SyncSignatureTest {

    private fun event(id: Long, sig: String, uid: String? = "uid$id") = EventMeta(id, uid, sig)
    private fun file(dir: String, uid: String, mod: Long, size: Long, conflict: Boolean = false) =
        RemoteFile("doc-$dir-$uid", "$uid.ics", dir, uid, mod, size, conflict)

    private val events = listOf(event(1, "a"), event(2, "b"), event(3, "c"))
    private val files = listOf(file("Personal", "a", 10, 100), file("Work", "b", 20, 200))
    private val dirs = setOf("Personal", "Work")

    private fun sig(e: List<EventMeta>, f: List<RemoteFile>, d: Set<String> = dirs) =
        SyncEngine.signature(e, f, d)

    @Test
    fun sameStateSameSignature() {
        assertEquals(sig(events, files), sig(events, files))
    }

    @Test
    fun orderIndependent() {
        assertEquals(sig(events, files), sig(events.reversed(), files.reversed()))
    }

    @Test
    fun eventEditChangesSignature() {
        val edited = listOf(event(1, "a"), event(2, "b2"), event(3, "c"))
        assertNotEquals(sig(events, files), sig(edited, files))
    }

    @Test
    fun eventAddOrRemoveChangesSignature() {
        assertNotEquals(sig(events, files), sig(events + event(4, "d"), files))
        assertNotEquals(sig(events, files), sig(events.dropLast(1), files))
    }

    @Test
    fun fileChangeChangesSignature() {
        val newMtime = listOf(file("Personal", "a", 11, 100), file("Work", "b", 20, 200))
        val newSize = listOf(file("Personal", "a", 10, 101), file("Work", "b", 20, 200))
        val added = files + file("Personal", "c", 30, 300)
        assertNotEquals(sig(events, files), sig(events, newMtime))
        assertNotEquals(sig(events, files), sig(events, newSize))
        assertNotEquals(sig(events, files), sig(events, added))
    }

    @Test
    fun sameUidDifferentDirIsDistinct() {
        val a = listOf(file("Personal", "a", 10, 100))
        val b = listOf(file("Work", "a", 10, 100))
        assertNotEquals(sig(events, a), sig(events, b))
    }

    @Test
    fun newConflictFileChangesSignature() {
        val withConflict = files + file("Personal", "a", 10, 100, conflict = true)
        assertNotEquals(sig(events, files), sig(events, withConflict))
    }

    @Test
    fun selectingANewCalendarChangesSignature() {
        // A file waiting in a not-yet-selected directory must move the signature once that directory
        // is selected — otherwise the newly imported calendar would never sync (the "No changes" bug).
        val filesWithNewDir = files + file("Holidays", "h", 40, 400)
        val before = sig(events, filesWithNewDir, setOf("Personal", "Work"))
        val after = sig(events, filesWithNewDir, setOf("Personal", "Work", "Holidays"))
        assertNotEquals(before, after)
    }

    @Test
    fun fileInUnselectedDirDoesNotChangeSignature() {
        val extra = files + file("Holidays", "h", 40, 400) // Holidays not selected
        assertEquals(sig(events, files), sig(events, extra))
    }
}
