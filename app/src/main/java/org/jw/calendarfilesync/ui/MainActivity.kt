package org.jw.calendarfilesync.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jw.calendarfilesync.CalendarFileSyncApp
import org.jw.calendarfilesync.sync.SyncScheduler
import org.jw.calendarfilesync.ui.theme.CalendarFileSyncTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            CalendarFileSyncTheme {
                App()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The content observer is not alive while the process is dead, so a calendar edit made in
        // another app may still be waiting. Catch up when the app comes to the foreground, but not
        // more than once a minute.
        lifecycleScope.launch {
            val container = (application as CalendarFileSyncApp).container
            val last = container.settings.lastSyncAt.first()
            if (System.currentTimeMillis() - last > CATCH_UP_MS) {
                SyncScheduler.syncNow(this@MainActivity)
            }
        }
    }

    private companion object {
        const val CATCH_UP_MS = 60_000L
    }
}
