package org.jw.calendarfilesync.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jw.calendarfilesync.data.calendar.CalendarInfo
import org.jw.calendarfilesync.data.calendar.CalendarRepository
import org.jw.calendarfilesync.data.calendar.EventMeta
import org.jw.calendarfilesync.data.db.CalendarMapping
import org.jw.calendarfilesync.data.db.ConflictEntry
import org.jw.calendarfilesync.data.db.EventMapping
import org.jw.calendarfilesync.data.db.SyncDao
import org.jw.calendarfilesync.data.db.SyncEvent
import org.jw.calendarfilesync.data.db.SyncEventType
import org.jw.calendarfilesync.data.files.FolderRepository
import org.jw.calendarfilesync.data.files.RemoteFile
import org.jw.calendarfilesync.data.ical.ICalCodec
import org.jw.calendarfilesync.data.prefs.SettingsRepository
import org.jw.calendarfilesync.data.prefs.SyncWindow

data class SyncProgress(val phase: String, val done: Int, val total: Int)

data class SyncResult(
    val ok: Boolean,
    val exported: Int = 0,
    val imported: Int = 0,
    val deletedOnDevice: Int = 0,
    val deletedInFolder: Int = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val message: String,
    /** True when the failure looks transient (folder temporarily unavailable, permission blip). */
    val retryable: Boolean = false,
)

/**
 * Runs one full bidirectional sync cycle. Guarded by a mutex so a periodic run, a manual "Sync now"
 * and a content-observer-triggered run never overlap.
 *
 * Change detection: because CalendarContract exposes no per-event last-modified to a non-sync
 * adapter, the cheap signal is a per-event metadata signature (from bulk cursor scans, no ICS
 * building); an event/file is read and encoded only when that signal or the file's mtime+size
 * differs from what the Room mapping recorded. A content hash then breaks the export/import
 * feedback loop.
 *
 * Time window: when the user bounds the range, the scan only returns events overlapping it. Events
 * outside it are parked ([EventMapping.outOfWindow]) — their files and device rows are kept, and
 * they never participate in deletion propagation, because "not scanned" is not "deleted".
 */
class SyncEngine(
    private val context: Context,
    private val dao: SyncDao,
    private val calendar: CalendarRepository,
    private val folder: FolderRepository,
    private val settings: SettingsRepository,
) {
    private val mutex = Mutex()

    /** One event on the device, tagged with the calendar it belongs to. */
    private data class ScanEntry(val cal: CalendarInfo, val dirName: String, val meta: EventMeta)

    fun hasCalendarPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun sync(onProgress: (SyncProgress) -> Unit = {}): SyncResult = mutex.withLock {
        isRunning = true
        try {
            syncLocked(onProgress)
        } finally {
            isRunning = false
        }
    }

    private suspend fun syncLocked(onProgress: (SyncProgress) -> Unit): SyncResult {
        val cfg = settings.snapshot()
        if (cfg.folderUri == null) return fail("No folder selected")
        if (!hasCalendarPermission()) return fail("Calendar permission not granted")
        if (cfg.selectedCalendars.isEmpty()) return fail("No calendars selected")
        val treeUri = runCatching { Uri.parse(cfg.folderUri) }.getOrNull()
            ?: return fail("Invalid folder")
        if (!folder.isAccessible(treeUri)) return fail("Folder no longer accessible", retryable = true)

        var exported = 0
        var imported = 0
        var deletedDevice = 0
        var deletedFolder = 0
        var errors = 0

        // null = unlimited, i.e. the historical behaviour of mirroring every event.
        val window = SyncWindow.of(cfg.windowPastDays, cfg.windowFutureDays, now())

        // Resolve selected calendars and assign each a (deterministic, collision-free) directory name.
        val allCalendars = calendar.listCalendars()
        val selected = allCalendars.filter { it.key in cfg.selectedCalendars }
        val dirNames = assignDirNames(selected)
        val selectedDirs = dirNames.values.toSet()

        // Repair duplicates left by older versions *before* the early-out: otherwise a state that
        // was already recorded with duplicates would early-out forever and never clean them.
        // Only same-uid event rows without any real attendees in non-Exchange calendars are
        // touched, keeping the mapped row (or the oldest).
        val mappingsForRepair = dao.getAllMappings().associateBy { it.uid }
        for (cal in selected) {
            if (cal.isExchange) continue
            calendar.findDuplicateMasters(cal.id).forEach { (uid, ids) ->
                val mapped = mappingsForRepair[uid]?.localEventId
                val keep = if (mapped != null && mapped in ids) mapped else ids.first()
                ids.filter { it != keep }.forEach { dupId ->
                    if (calendar.deleteEvent(dupId)) {
                        logEvent(SyncEventType.INFO, uid, "Removed duplicate event copy")
                    }
                }
            }
        }

        // Cheap reads we need regardless — reused for the early-out and the full cycle.
        val scans = scan(selected, dirNames, window)
        val filesStart = folder.listAll(treeUri)

        // Directory name -> local calendar id, for the selected calendars only. Imports are gated on
        // this: a folder directory is imported only into a calendar the user chose to sync. Calendars
        // present in the folder but not chosen are created/imported explicitly from Settings, never
        // automatically here (a background sync can't ask which calendar to create).
        val dirToCalId = selected.associate { dirNames.getValue(it.id) to it.id }

        // Early-out: nothing changed on either side since the last completed sync.
        val stateSig = signature(scans.map { it.meta }, filesStart, selectedDirs, window)
        if (stateSig == cfg.lastSyncSignature) {
            settings.recordSyncResult(now(), "No changes")
            return SyncResult(ok = true, message = "No changes")
        }

        val mappingByUid = dao.getAllMappings().associateBy { it.uid }.toMutableMap()

        // Built lazily only when a device event has no uid and no mapping (e.g. fresh install with
        // an Exchange/WeCom provider that drops UID_2445 writes): matches an existing folder file by
        // content so the event keeps its old uid instead of generating a new one and duplicating.
        val folderUidByContent: Map<String, String> by lazy(LazyThreadSafetyMode.NONE) {
            val map = HashMap<String, String>()
            for (rf in filesStart) {
                if (rf.isConflict || rf.calendarDir !in selectedDirs) continue
                val text = folder.read(treeUri, rf.docId) ?: continue
                val rec = ICalCodec.decode(text, rf.uid) ?: continue
                val key = contentKey(rf.calendarDir, rec.title, rec.start.utcMillis, rec.allDay)
                map.putIfAbsent(key, rf.uid)
            }
            map
        }

        // ---- Phase A: device -> folder ----
        val handledUids = HashSet<String>()
        for (cal in selected) {
            val dirName = dirNames.getValue(cal.id)
            ensureCalendarMapping(dirName, cal)
            val calScans = scans.filter { it.cal.id == cal.id }

            // Resolve uids and pick which events actually changed (cheap signal).
            val changed = LinkedHashMap<Long, String>() // eventId -> uid
            val metaByUid = HashMap<String, EventMeta>()
            for (entry in calScans) {
                val uid = entry.meta.uid ?: resolveOrCreateUid(
                    cal, entry.meta.eventId, dirName, folderUidByContent,
                )
                metaByUid[uid] = entry.meta
                val mapping = mappingByUid[uid]
                // A parked event that re-entered the window must be re-examined even when its
                // signature is unchanged, otherwise it would stay parked forever.
                if (mapping == null || mapping.outOfWindow ||
                    mapping.lastPhoneSignature != entry.meta.signature
                ) {
                    changed[entry.meta.eventId] = uid
                }
            }
            if (changed.isEmpty()) continue

            val dirDocId = folder.ensureCalendarDir(treeUri, dirName)
            if (dirDocId == null) {
                errors++
                logEvent(SyncEventType.ERROR, null, "Couldn't create folder for $dirName")
                continue
            }

            val records = calendar.readEvents(cal.id, changed, window)
            var i = 0
            for ((eventId, uid) in changed) {
                onProgress(SyncProgress("Exporting events", i++, changed.size))
                runCatching {
                    val record = records[eventId] ?: return@runCatching
                    val meta = metaByUid[uid]
                    val hash = ICalCodec.contentHash(record)
                    val mapping = mappingByUid[uid]
                    if (mapping != null && mapping.lastContentHash == hash) {
                        // Content unchanged (e.g. just-imported): only refresh the cheap signal.
                        val refreshed = mapping.copy(
                            calendarDirName = dirName,
                            localCalendarId = cal.id,
                            localEventId = eventId,
                            lastPhoneSignature = meta?.signature,
                            outOfWindow = false,
                            lastSyncedAt = now(),
                        )
                        dao.upsertMapping(refreshed)
                        mappingByUid[uid] = refreshed
                        return@runCatching
                    }
                    val content = ICalCodec.encode(record)
                    val docId = folder.write(treeUri, dirDocId, uid, content, mapping?.lastFileDocId)
                        ?: run {
                            errors++
                            logEvent(SyncEventType.ERROR, uid, "Failed to write file")
                            return@runCatching
                        }
                    val stat = folder.stat(treeUri, dirName, docId)
                    val m = EventMapping(
                        uid = uid,
                        calendarDirName = dirName,
                        localCalendarId = cal.id,
                        localEventId = eventId,
                        lastPhoneSignature = meta?.signature,
                        lastFileDocId = docId,
                        lastFileModified = stat?.modified ?: 0,
                        lastFileSize = stat?.size ?: content.length.toLong(),
                        lastContentHash = hash,
                        deletedTombstone = false,
                        outOfWindow = false,
                        lastSyncedAt = now(),
                    )
                    dao.upsertMapping(m)
                    mappingByUid[uid] = m
                    exported++
                    // Mark this uid as pushed device->file this cycle so Phase B doesn't read the
                    // file we just wrote straight back onto the device. Only *written* uids are
                    // marked: an untouched device event whose file a peer edited stays eligible for
                    // import (that's how "this and future" truncations and other peer edits arrive).
                    handledUids += uid
                    logEvent(SyncEventType.EXPORT, uid, "Exported ${record.title ?: uid}")
                }.onFailure { errors++; logEvent(SyncEventType.ERROR, uid, it.message ?: "export error") }
            }
        }

        // ---- Phase B: folder -> device (only for selected calendars' directories) ----
        // Skip only files this device just wrote in Phase A (handledUids); a file a peer edited for
        // an event still present here is imported so the peer's change (e.g. an Etar "this and
        // future" truncation of the original series) reaches this device.
        val toImport = filesStart.filter {
            !it.isConflict && it.uid !in handledUids && it.calendarDir in dirToCalId
        }
        toImport.forEachIndexed { i, rf ->
            onProgress(SyncProgress("Importing files", i, toImport.size))
            runCatching {
                val mapping = mappingByUid[rf.uid]

                // The event moved to another synced calendar on this device, so the file left in the
                // old directory is a stale copy. Removing it is what stops a later import from
                // moving the event back (upsert writes CALENDAR_ID), i.e. from undoing the move.
                if (mapping != null && mapping.localEventId != null &&
                    mapping.calendarDirName != rf.calendarDir
                ) {
                    if (folder.delete(treeUri, rf.docId)) {
                        logEvent(SyncEventType.INFO, rf.uid, "Removed stale copy in ${rf.calendarDir}")
                    }
                    return@runCatching
                }

                val changed = mapping == null || mapping.outOfWindow || mapping.lastFileDocId == null ||
                    mapping.lastFileModified != rf.modified || mapping.lastFileSize != rf.size
                if (!changed) return@runCatching

                val text = folder.read(treeUri, rf.docId)
                    ?: run {
                        errors++
                        logEvent(SyncEventType.ERROR, rf.uid, "Failed to read file")
                        return@runCatching
                    }
                val record = (ICalCodec.decode(text, rf.uid) ?: return@runCatching).copy(uid = rf.uid)
                val hash = ICalCodec.contentHash(record)

                // Outside the window: remember the file so it isn't re-read every cycle, but do not
                // write it to the device. Keeping the content hash means a later export still sees a
                // real difference instead of silently skipping the write.
                if (window != null && !window.contains(record.start.utcMillis, record.end?.utcMillis)) {
                    val parked = EventMapping(
                        uid = rf.uid,
                        calendarDirName = rf.calendarDir,
                        localCalendarId = mapping?.localCalendarId,
                        localEventId = mapping?.localEventId,
                        lastPhoneSignature = null,
                        lastFileDocId = rf.docId,
                        lastFileModified = rf.modified,
                        lastFileSize = rf.size,
                        lastContentHash = hash,
                        deletedTombstone = false,
                        outOfWindow = true,
                        lastSyncedAt = now(),
                    )
                    dao.upsertMapping(parked)
                    mappingByUid[rf.uid] = parked
                    return@runCatching
                }

                if (mapping != null && mapping.lastContentHash == hash) {
                    val refreshed = mapping.copy(
                        lastFileDocId = rf.docId,
                        lastFileModified = rf.modified,
                        lastFileSize = rf.size,
                        outOfWindow = false,
                        lastSyncedAt = now(),
                    )
                    dao.upsertMapping(refreshed)
                    mappingByUid[rf.uid] = refreshed
                    return@runCatching
                }

                val targetCalId = dirToCalId[rf.calendarDir] ?: return@runCatching
                val targetCal = selected.firstOrNull { it.id == targetCalId } ?: return@runCatching
                val existingId = mapping?.localEventId?.takeIf { calendar.eventExists(it) }
                    ?: calendar.findEventIdByUid(targetCalId, rf.uid)
                    ?: calendar.findEventIdByContent(targetCalId, record, rf.uid)
                // On Exchange (WeCom/Outlook) calendars, personal events without attendees sync
                // both ways (no one to notify), but meetings stay read-only: writing/deleting a
                // meeting makes the server send updates/cancellations to every attendee.
                val isMeeting = record.attendees.isNotEmpty() || record.organizer != null
                val existingHasAttendees = existingId != null && calendar.eventHasAttendees(existingId)
                if (targetCal.isExchange && (isMeeting || existingHasAttendees)) {
                    // Remember the file state (pointing at the existing device row when one matches)
                    // so we don't re-examine it every cycle.
                    val m = EventMapping(
                        uid = rf.uid,
                        calendarDirName = rf.calendarDir,
                        localCalendarId = targetCalId,
                        localEventId = existingId,
                        lastPhoneSignature = null,
                        lastFileDocId = rf.docId,
                        lastFileModified = rf.modified,
                        lastFileSize = rf.size,
                        lastContentHash = hash,
                        deletedTombstone = false,
                        outOfWindow = false,
                        lastSyncedAt = now(),
                    )
                    dao.upsertMapping(m)
                    mappingByUid[rf.uid] = m
                    logEvent(
                        SyncEventType.INFO, rf.uid,
                        "Ignored file change: meeting events on ${targetCal.displayName} are read-only",
                    )
                    return@runCatching
                }
                val eventId = calendar.upsert(record, targetCalId, existingId)
                    ?: run {
                        errors++
                        logEvent(SyncEventType.ERROR, rf.uid, "Failed to write event")
                        return@runCatching
                    }
                val m = EventMapping(
                    uid = rf.uid,
                    calendarDirName = rf.calendarDir,
                    localCalendarId = targetCalId,
                    localEventId = eventId,
                    // Leave the cheap signal null: next cycle Phase A re-reads it once, sees the
                    // content hash already matches, and refreshes the signal without re-exporting.
                    lastPhoneSignature = null,
                    lastFileDocId = rf.docId,
                    lastFileModified = rf.modified,
                    lastFileSize = rf.size,
                    lastContentHash = hash,
                    deletedTombstone = false,
                    outOfWindow = false,
                    lastSyncedAt = now(),
                )
                dao.upsertMapping(m)
                mappingByUid[rf.uid] = m
                imported++
                logEvent(SyncEventType.IMPORT, rf.uid, "Imported ${record.title ?: rf.uid}")
            }.onFailure { errors++; logEvent(SyncEventType.ERROR, rf.uid, it.message ?: "import error") }
        }

        // ---- Phase C: deletions (recompute both sides so this cycle's writes aren't misread) ----
        val windowedUids = collectDeviceUids(selected, window)
        // Events missing from the window scan are only really gone when the provider no longer has
        // them; otherwise they are parked and must not drive any deletion.
        val parkedUids = parkOutOfWindow(window, windowedUids)
        val deviceUids = windowedUids + parkedUids

        val filesAfter = folder.listAll(treeUri)
        val filesNormal = filesAfter.filter { !it.isConflict }
        val fileUids = filesNormal.map { it.uid }.toSet()
        val fileDocByUid = filesNormal.associate { it.uid to it.docId }
        val mappingsAfter = dao.getAllMappings()

        // Only propagate deletions for events whose calendar directory is currently selected. A
        // deselected calendar's directory is "frozen" — never deleted — so peers keep their data.
        // Parked (out-of-window) rows are frozen for the same reason.
        val tracked = mappingsAfter.filter {
            !it.deletedTombstone && it.lastFileDocId != null &&
                it.calendarDirName in selectedDirs && !it.outOfWindow && it.uid !in parkedUids
        }

        val deviceDeleteCandidates = tracked.count { it.uid in deviceUids && it.uid !in fileUids }
        val fileDeleteCandidates = tracked.count { it.uid !in deviceUids && it.uid in fileUids }
        val trackedOnDevice = tracked.count { it.uid in deviceUids }
        val trackedOnFile = tracked.count { it.uid in fileUids }

        val blockDeviceDeletions = deviceDeleteCandidates > 0 && (
            fileUids.isEmpty() ||
                (deviceDeleteCandidates >= DELETE_SAFETY_MIN && deviceDeleteCandidates * 2 >= trackedOnDevice)
            )
        val blockFileDeletions = fileDeleteCandidates > 0 && (
            deviceUids.isEmpty() ||
                (fileDeleteCandidates >= DELETE_SAFETY_MIN && fileDeleteCandidates * 2 >= trackedOnFile)
            )

        if (blockDeviceDeletions) {
            errors++
            logEvent(
                SyncEventType.ERROR, null,
                "Safety stop: the folder is empty or incomplete — kept $deviceDeleteCandidates event(s).",
            )
        }
        if (blockFileDeletions) {
            errors++
            logEvent(
                SyncEventType.ERROR, null,
                "Safety stop: events read as empty or incomplete — kept $fileDeleteCandidates file(s).",
            )
        }

        tracked.forEach { m ->
            val onDevice = m.uid in deviceUids
            val onFile = m.uid in fileUids
            when {
                onDevice && onFile -> Unit
                onDevice && !onFile -> {
                    if (blockDeviceDeletions) return@forEach
                    // On Exchange/WeCom calendars, deleting a meeting would notify all attendees of
                    // a cancellation; meetings therefore stay on the device. Personal events (no
                    // attendees) are deleted normally.
                    val calInfo = selected.firstOrNull { it.id == m.localCalendarId }
                    if (calInfo?.isExchange == true &&
                        (m.localEventId == null || calendar.eventHasAttendees(m.localEventId))
                    ) {
                        return@forEach
                    }
                    if (m.localEventId != null && calendar.deleteEvent(m.localEventId)) {
                        deletedDevice++
                        logEvent(SyncEventType.DELETE_PHONE, m.uid, "Deleted event (file removed)")
                    }
                    dao.deleteMappingByUid(m.uid)
                }
                !onDevice && onFile -> {
                    if (blockFileDeletions) return@forEach
                    val docId = fileDocByUid[m.uid]
                    if (docId != null && folder.delete(treeUri, docId)) {
                        deletedFolder++
                        logEvent(SyncEventType.DELETE_FILE, m.uid, "Deleted file (event removed)")
                    }
                    dao.deleteMappingByUid(m.uid)
                }
                else -> dao.deleteMappingByUid(m.uid)
            }
        }

        // Prune dead tracking rows (event gone AND file gone) for selected dirs — pure bookkeeping.
        mappingsAfter.forEach { m ->
            if (!m.deletedTombstone && m.calendarDirName in selectedDirs &&
                m.uid !in parkedUids && m.uid !in deviceUids && m.uid !in fileUids
            ) {
                dao.deleteMappingByUid(m.uid)
            }
        }

        // ---- Phase D: reconcile Syncthing conflict files ----
        val conflictFiles = filesAfter.filter { it.isConflict }
        val conflictDocIds = conflictFiles.map { it.docId }.toSet()
        dao.getConflicts().forEach { if (it.docId !in conflictDocIds) dao.deleteConflict(it.docId) }
        conflictFiles.forEach { cf ->
            dao.upsertConflict(
                ConflictEntry(
                    docId = cf.docId,
                    fileName = cf.fileName,
                    calendarDir = cf.calendarDir,
                    uid = cf.uid,
                    modified = cf.modified,
                    firstSeen = now(),
                ),
            )
        }
        if (conflictFiles.isNotEmpty()) {
            logEvent(SyncEventType.CONFLICT, null, "${conflictFiles.size} conflict file(s) need attention")
        }

        // Honest "events synced" figure: this device's events mirrored to a file, from live state.
        val syncedNow = dao.getAllMappings().count {
            !it.deletedTombstone && it.calendarDirName in selectedDirs &&
                it.uid in deviceUids && it.uid in fileUids
        }
        settings.setSyncedCount(syncedNow)

        // Record the settled state so the next idle tick can early-out. Re-scan since Phase A/B may
        // have stamped UID_2445 / created events (which changes the scan terms).
        val endScans = scan(selected, dirNames, window)
        settings.setLastSyncSignature(signature(endScans.map { it.meta }, filesAfter, selectedDirs, window))

        dao.deleteEventsBefore(now() - 30L * 24 * 60 * 60 * 1000)

        val msg = "↑$exported ↓$imported ✕device $deletedDevice ✕file $deletedFolder" +
            (if (conflictFiles.isNotEmpty()) " ⚠${conflictFiles.size}" else "") +
            (if (errors > 0) " (errors $errors)" else "")
        settings.recordSyncResult(now(), msg)

        return SyncResult(
            ok = errors == 0,
            exported = exported,
            imported = imported,
            deletedOnDevice = deletedDevice,
            deletedInFolder = deletedFolder,
            conflicts = conflictFiles.size,
            errors = errors,
            message = msg,
        )
    }

    /**
     * Resolve one Syncthing conflict file. When [useFile] is true the file's event is imported into
     * its calendar (overwriting the device copy). The conflict file is deleted only after a
     * successful import, so a failed parse/write can never destroy the only remaining copy.
     * Returns false if nothing was resolved (the conflict file stays put).
     */
    suspend fun resolveConflict(conflict: ConflictEntry, useFile: Boolean): Boolean = mutex.withLock {
        val cfg = settings.snapshot()
        val treeUri = cfg.folderUri?.let { runCatching { Uri.parse(it) }.getOrNull() }
            ?: return@withLock false
        if (!folder.isAccessible(treeUri)) return@withLock false
        if (useFile) {
            val uid = conflict.uid ?: return@withLock false
            val text = folder.read(treeUri, conflict.docId) ?: return@withLock false
            val record = ICalCodec.decode(text, uid)?.copy(uid = uid) ?: return@withLock false
            val existing = dao.getMappingByUid(uid)
            // The conflicted event already lives on the device (both sides edited it): its calendar
            // is the mapping's, or a device calendar matching the conflict's directory.
            val targetCalId = existing?.localCalendarId
                ?: calendar.listCalendars().firstOrNull {
                    it.isWritable && !it.isExchange &&
                        FolderRepository.sanitizeDirName(it.displayName) == conflict.calendarDir
                }?.id
                ?: return@withLock false
            val existingEventId = existing?.localEventId?.takeIf { calendar.eventExists(it) }
                ?: calendar.findEventIdByUid(targetCalId, uid)
                ?: calendar.findEventIdByContent(targetCalId, record, uid)
            // On an Exchange calendar, only personal events (no attendees) may be written.
            if (calendar.listCalendars().firstOrNull { it.id == targetCalId }?.isExchange == true) {
                val isMeeting = record.attendees.isNotEmpty() || record.organizer != null
                val existingHasAttendees = existingEventId != null && calendar.eventHasAttendees(existingEventId)
                if (isMeeting || existingHasAttendees) return@withLock false
            }
            val eventId = calendar.upsert(record, targetCalId, existingEventId)
                ?: return@withLock false
            // Force the base <uid>.ics to be re-exported from the (now-updated) device copy.
            existing?.let {
                dao.upsertMapping(
                    it.copy(localEventId = eventId, lastContentHash = null, lastPhoneSignature = null),
                )
            }
        }
        folder.delete(treeUri, conflict.docId)
        dao.deleteConflict(conflict.docId)
        true
    }

    // ---- helpers ----

    /** Assign each selected calendar a directory name, disambiguating display-name collisions. */
    private fun assignDirNames(selected: List<CalendarInfo>): Map<Long, String> {
        val used = HashSet<String>()
        val out = LinkedHashMap<Long, String>()
        // Deterministic order so two devices disambiguate identically.
        selected.sortedWith(compareBy({ it.displayName.lowercase() }, { it.key })).forEach { cal ->
            val base = FolderRepository.sanitizeDirName(cal.displayName)
            var name = base
            var n = 2
            while (name in used) {
                name = "$base ($n)"
                n++
            }
            used += name
            out[cal.id] = name
        }
        return out
    }

    private fun scan(
        selected: List<CalendarInfo>,
        dirNames: Map<Long, String>,
        window: SyncWindow?,
    ): List<ScanEntry> =
        selected.flatMap { cal ->
            calendar.listEventScans(cal.id, window)
                .map { ScanEntry(cal, dirNames.getValue(cal.id), it) }
        }

    private suspend fun collectDeviceUids(selected: List<CalendarInfo>, window: SyncWindow?): Set<String> {
        val out = HashSet<String>()
        for (cal in selected) {
            calendar.listEventScans(cal.id, window).forEach { meta ->
                val uid = meta.uid ?: dao.getMappingByLocalEvent(cal.id, meta.eventId)?.uid
                if (uid != null) out += uid
            }
        }
        return out
    }

    /**
     * Mark mapped events that fell out of the window as parked and return their uids.
     *
     * The window scan cannot see them, so their absence must be verified against the provider
     * before Phase C is allowed to treat it as a deletion.
     */
    private suspend fun parkOutOfWindow(window: SyncWindow?, windowedUids: Set<String>): Set<String> {
        if (window == null) return emptySet()
        val candidates = dao.getAllMappings().filter {
            it.localCalendarId != null && it.localEventId != null && it.uid !in windowedUids
        }
        if (candidates.isEmpty()) return emptySet()

        val parked = HashSet<String>()
        candidates.groupBy { it.localCalendarId!! }.forEach { (calId, rows) ->
            val alive = calendar.existingEventIds(calId, rows.mapNotNull { it.localEventId })
            rows.forEach { m ->
                val eventId = m.localEventId ?: return@forEach
                if (eventId in alive) {
                    parked += m.uid
                    if (!m.outOfWindow) {
                        dao.upsertMapping(m.copy(outOfWindow = true, lastPhoneSignature = null))
                    }
                }
            }
        }
        return parked
    }

    /**
     * Reuse the uid from the backstop mapping for this local event, adopt it from an existing
     * folder file with identical content, or generate (and, where safe, stamp) a new one.
     */
    private suspend fun resolveOrCreateUid(
        cal: CalendarInfo,
        eventId: Long,
        dirName: String,
        folderUidByContent: Map<String, String>,
    ): String {
        dao.getMappingByLocalEvent(cal.id, eventId)?.let { return it.uid }
        val record = calendar.readEvents(cal.id, mapOf(eventId to ""), null)[eventId]
        if (record != null) {
            folderUidByContent[contentKey(dirName, record.title, record.start.utcMillis, record.allDay)]
                ?.let { return it }
        }
        val uid = calendar.newUid()
        // Stamping UID_2445 is an event update. On Exchange calendars that makes the server send a
        // meeting update to every attendee, so only local/legacy providers get the write; Room's
        // mapping remains the identity backstop everywhere.
        if (!cal.isExchange) calendar.writeUid(eventId, uid)
        return uid
    }

    private fun contentKey(dirName: String, title: String?, startMillis: Long, allDay: Boolean): String =
        "$dirName|$title|$startMillis|$allDay"

    private suspend fun ensureCalendarMapping(dirName: String, cal: CalendarInfo) {
        val existing = dao.getCalendarMapping(dirName)
        if (existing?.localCalendarId == cal.id) return
        dao.upsertCalendarMapping(
            CalendarMapping(
                directoryName = dirName,
                localCalendarId = cal.id,
                accountType = cal.accountType,
                accountName = cal.accountName,
                displayName = cal.displayName,
                isAppOwnedLocal = cal.isLocal,
            ),
        )
    }

    /**
     * Calendar directories present in the sync folder that this device has no calendar for yet —
     * i.e. candidates the user can choose to import. A directory is offered only when no device
     * calendar's (sanitized) display name already matches it.
     */
    suspend fun importableFolderCalendars(): List<String> {
        val cfg = settings.snapshot()
        val treeUri = cfg.folderUri?.let { runCatching { Uri.parse(it) }.getOrNull() } ?: return emptyList()
        if (!folder.isAccessible(treeUri)) return emptyList()
        val localNames = calendar.listCalendars()
            .map { FolderRepository.sanitizeDirName(it.displayName) }
            .toSet()
        return folder.listCalendarDirs(treeUri).map { it.name }.filter { it !in localNames }.sorted()
    }

    /**
     * Act on the user's choice to import a folder calendar [dirName]: reuse a same-named writable
     * device calendar if one exists, otherwise create an offline (device-local) calendar named
     * [dirName] under the device's own calendars. Either way it is added to the selected set so the
     * next sync imports its events (and it becomes fully bidirectional). Returns false if creation
     * failed.
     */
    suspend fun importFolderCalendar(dirName: String): Boolean = mutex.withLock {
        val existing = calendar.listCalendars()
            .firstOrNull {
                it.isWritable && !it.isExchange &&
                    FolderRepository.sanitizeDirName(it.displayName) == dirName
            }
        val key = if (existing != null) {
            ensureCalendarMapping(dirName, existing)
            existing.key
        } else {
            val newId = calendar.ensureLocalCalendar(dirName) ?: return@withLock false
            // Re-read to get the created calendar's exact key (its account is the device's offline
            // account, not the directory name).
            val created = calendar.listCalendars().firstOrNull { it.id == newId } ?: return@withLock false
            dao.upsertCalendarMapping(
                CalendarMapping(
                    directoryName = dirName,
                    localCalendarId = newId,
                    accountType = created.accountType,
                    accountName = created.accountName,
                    displayName = created.displayName,
                    isAppOwnedLocal = true,
                ),
            )
            created.key
        }
        settings.setSelectedCalendars(settings.snapshot().selectedCalendars + key)
        true
    }

    private suspend fun fail(reason: String, retryable: Boolean = false): SyncResult {
        settings.recordSyncResult(now(), "Skipped: $reason")
        return SyncResult(ok = false, message = reason, retryable = retryable)
    }

    private suspend fun logEvent(type: SyncEventType, uid: String?, message: String) {
        dao.insertEvent(SyncEvent(timestamp = now(), type = type.name, uid = uid, message = message))
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        /** Below this many deletions we don't apply the "over half the set" bulk guard. */
        private const val DELETE_SAFETY_MIN = 5

        /** True while a cycle is running; the content observer uses it to avoid self-triggering. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Order-independent fingerprint of the device + folder state for the *selected* calendars.
         *
         * Uses a hash over the sorted per-event / per-file records rather than a sum: with a sum, two
         * events swapping their contents (or two files swapping their mtime/size) leave the total
         * unchanged, and the early-out would silently skip a real change. The window bounds are part
         * of the fingerprint so changing the range always forces one full cycle.
         */
        fun signature(
            events: List<EventMeta>,
            files: List<RemoteFile>,
            selectedDirs: Set<String>,
            window: SyncWindow? = null,
        ): String {
            val eventPart = events
                .map { "${it.uid ?: it.eventId}|${it.signature}" }
                .sorted()
                .joinToString("\n")
            val normal = files.filter { !it.isConflict && it.calendarDir in selectedDirs }
            val filePart = normal
                .map { "${it.calendarDir}/${it.uid}|${it.modified}|${it.size}" }
                .sorted()
                .joinToString("\n")
            val dirPart = selectedDirs.sorted().joinToString("\n")
            return ICalCodec.sha256(
                "$eventPart\n--\n$filePart\n--\n${files.count { it.isConflict}}\n--\n$dirPart" +
                    "\n--\n${window?.startMillis},${window?.endMillis}",
            )
        }
    }
}
