package org.jw.calendarfilesync.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jw.calendarfilesync.AppContainer
import org.jw.calendarfilesync.data.calendar.CalendarInfo
import org.jw.calendarfilesync.data.prefs.SettingsRepository
import org.jw.calendarfilesync.sync.SyncScheduler

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(container: AppContainer, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val interval by container.settings.intervalMinutes.collectAsStateWithLifecycle(
        SettingsRepository.DEFAULT_INTERVAL_MINUTES,
    )
    val folderUri by container.settings.folderUri.collectAsStateWithLifecycle(null)
    val selectedKeys by container.settings.selectedCalendars.collectAsStateWithLifecycle(emptySet())

    // Load the device's calendars once (off the main thread).
    val calendars by produceState<List<CalendarInfo>?>(initialValue = null) {
        value = withContext(Dispatchers.IO) { container.calendarRepository.listCalendars() }
    }

    val folderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            container.folderRepository.persistPermission(uri)
            scope.launch { container.settings.setFolderUri(uri.toString()) }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            SectionHeader("Calendars to sync")
            when (val list = calendars) {
                null -> InfoText("Loading calendars…")
                else -> {
                    if (list.isEmpty()) InfoText("No calendars found on this device.")
                    list.forEach { cal ->
                        CalendarRow(
                            cal = cal,
                            checked = cal.key in selectedKeys,
                            onToggle = { on ->
                                val next = if (on) selectedKeys + cal.key else selectedKeys - cal.key
                                scope.launch { container.settings.setSelectedCalendars(next) }
                            },
                        )
                    }
                    InfoText("Each selected calendar becomes a folder; each event a file.")
                }
            }

            HorizontalDivider()
            SectionHeader("Sync frequency")
            SettingsRepository.INTERVAL_OPTIONS.forEach { minutes ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .selectable(
                            selected = interval == minutes,
                            onClick = {
                                scope.launch {
                                    container.settings.setIntervalMinutes(minutes)
                                    SyncScheduler.schedulePeriodic(context, minutes)
                                }
                            },
                        )
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = interval == minutes, onClick = null)
                    Text(intervalLabel(minutes), Modifier.padding(start = 12.dp))
                }
            }

            HorizontalDivider()
            SectionHeader("Sync folder")
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(
                    folderUri?.let { Uri.decode(it) } ?: "No folder selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = { folderLauncher.launch(null) }) {
                    Text(if (folderUri == null) "Choose folder" else "Change folder")
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun CalendarRow(cal: CalendarInfo, checked: Boolean, onToggle: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, onValueChange = onToggle)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Spacer(Modifier.padding(start = 12.dp))
        Box(
            Modifier
                .size(14.dp)
                .background(
                    color = cal.color?.let { Color(it) } ?: MaterialTheme.colorScheme.primary,
                    shape = CircleShape,
                ),
        )
        Spacer(Modifier.padding(start = 12.dp))
        Column(Modifier.weight(1f)) {
            Text(cal.displayName, style = MaterialTheme.typography.bodyLarge)
            Text(
                buildString {
                    append(cal.accountName ?: cal.accountType ?: "Local")
                    if (!cal.isWritable) append(" · read-only")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun InfoText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
    )
}

private fun intervalLabel(minutes: Long): String = when {
    minutes <= SettingsRepository.MANUAL_ONLY -> "Manual only"
    minutes < 60 -> "Every $minutes minutes"
    minutes == 60L -> "Every hour"
    minutes % 60L == 0L -> "Every ${minutes / 60} hours"
    else -> "Every $minutes minutes"
}
