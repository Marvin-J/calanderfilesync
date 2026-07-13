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

    @Test
    fun sameStateSameSignature() {
        assertEquals(SyncEngine.signature(events, files), SyncEngine.signature(events, files))
    }

    @Test
    fun orderIndependent() {
        assertEquals(
            SyncEngine.signature(events, files),
            SyncEngine.signature(events.reversed(), files.reversed()),
        )
    }

    @Test
    fun eventEditChangesSignature() {
        val edited = listOf(event(1, "a"), event(2, "b2"), event(3, "c")) // signature changed
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(edited, files))
    }

    @Test
    fun eventAddOrRemoveChangesSignature() {
        val added = events + event(4, "d")
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(added, files))
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(events.dropLast(1), files))
    }

    @Test
    fun fileChangeChangesSignature() {
        val newMtime = listOf(file("Personal", "a", 11, 100), file("Work", "b", 20, 200))
        val newSize = listOf(file("Personal", "a", 10, 101), file("Work", "b", 20, 200))
        val added = files + file("Personal", "c", 30, 300)
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(events, newMtime))
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(events, newSize))
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(events, added))
    }

    @Test
    fun sameUidDifferentDirIsDistinct() {
        val a = listOf(file("Personal", "a", 10, 100))
        val b = listOf(file("Work", "a", 10, 100))
        assertNotEquals(SyncEngine.signature(events, a), SyncEngine.signature(events, b))
    }

    @Test
    fun newConflictFileChangesSignature() {
        val withConflict = files + file("Personal", "a", 10, 100, conflict = true)
        assertNotEquals(SyncEngine.signature(events, files), SyncEngine.signature(events, withConflict))
    }
}
