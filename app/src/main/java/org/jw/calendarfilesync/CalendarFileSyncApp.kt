package org.jw.calendarfilesync

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import org.jw.calendarfilesync.sync.CalendarChangeObserver
import org.jw.calendarfilesync.sync.SyncNotifications
import java.io.PrintWriter
import java.io.StringWriter

class CalendarFileSyncApp : Application() {

    lateinit var container: AppContainer
        private set

    /** Watches the calendar provider so edits made on this phone reach the folder quickly. */
    private lateinit var calendarObserver: CalendarChangeObserver

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        container = AppContainer(this)
        createNotificationChannel()
        calendarObserver = CalendarChangeObserver(this).also { it.register() }
    }

    /** Record the last uncaught crash so it survives a process kill and can be inspected. */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                Log.e("CalendarFileSync", "Uncaught crash on ${thread.name}:\n$sw")
                filesDir.resolve("last_crash.txt").writeText(sw.toString())
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            SyncNotifications.CHANNEL_ID,
            getString(R.string.sync_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.sync_channel_description) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        fun from(app: Application) = (app as CalendarFileSyncApp).container
    }
}
