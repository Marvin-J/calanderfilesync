package org.jw.calendarfilesync.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Turns "an event was created/edited/deleted on this phone" into a sync within a couple of seconds,
 * instead of waiting for the next periodic run.
 *
 * Limits worth knowing: a ContentObserver only lives as long as this process. When the user creates
 * an event in the system calendar app while this app has been killed, no callback arrives and the
 * periodic worker (15 min floor) picks it up instead. A truly always-on trigger would need a
 * foreground service, which this app deliberately avoids.
 */
class CalendarChangeObserver(private val context: Context) :
    ContentObserver(Handler(Looper.getMainLooper())) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pending: Job? = null

    fun register() {
        val cr = context.contentResolver
        runCatching {
            cr.registerContentObserver(CalendarContract.Events.CONTENT_URI, true, this)
            cr.registerContentObserver(CalendarContract.Reminders.CONTENT_URI, true, this)
            cr.registerContentObserver(CalendarContract.Attendees.CONTENT_URI, true, this)
        }
    }

    fun unregister() {
        runCatching { context.contentResolver.unregisterContentObserver(this) }
        pending?.cancel()
    }

    override fun onChange(selfChange: Boolean, uri: Uri?) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        // One edit notifies several URIs in a row; debounce them into a single cycle.
        pending?.cancel()
        pending = scope.launch {
            delay(DEBOUNCE_MS)
            // Importing a file writes to the provider, which notifies us again. Without this guard
            // the app would keep scheduling syncs after its own writes.
            if (!SyncEngine.isRunning) SyncScheduler.syncSoon(context)
        }
    }

    private companion object {
        const val DEBOUNCE_MS = 1500L
    }
}
