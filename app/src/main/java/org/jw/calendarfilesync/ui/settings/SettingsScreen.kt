package org.jw.calendarfilesync.ui.settings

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
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jw.calendarfilesync.AppContainer
import org.jw.calendarfilesync.data.calendar.CalendarInfo
import org.jw.calendarfilesync.data.prefs.SettingsRepository
import org.jw.calendarfilesync.sync.SyncScheduler
import org.jw.calendarfilesync.ui.folder.FolderPickerDialog
import org.jw.calendarfilesync.ui.folder.folderDisplayName
import org.jw.calendarfilesync.ui.folder.folderPathFromUri
import org.jw.calendarfilesync.ui.folder.folderUriForPath
import org.jw.calendarfilesync.ui.folder.hasAllFilesAccess
import org.jw.calendarfilesync.ui.folder.openAllFilesAccessSettings

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(container: AppContainer, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
    }

    val interval by container.settings.intervalMinutes.collectAsStateWithLifecycle(
        SettingsRepository.DEFAULT_INTERVAL_MINUTES,
    )
    val folderUri by container.settings.folderUri.collectAsStateWithLifecycle(null)
    val selectedKeys by container.settings.selectedCalendars.collectAsStateWithLifecycle(emptySet())
    val pastDays by container.settings.windowPastDays.collectAsStateWithLifecycle(
        SettingsRepository.DEFAULT_PAST_DAYS,
    )
    val futureDays by container.settings.windowFutureDays.collectAsStateWithLifecycle(
        SettingsRepository.DEFAULT_FUTURE_DAYS,
    )

    // Bumped after importing a folder calendar to reload the lists below.
    var refresh by remember { mutableStateOf(0) }

    // Load the device's calendars (off the main thread).
    val calendars by produceState<List<CalendarInfo>?>(initialValue = null, refresh) {
        value = withContext(Dispatchers.IO) { container.calendarRepository.listCalendars() }
    }
    // Calendars found in the sync folder that this device doesn't have yet.
    val importable by produceState<List<String>?>(initialValue = null, refresh, folderUri) {
        value = withContext(Dispatchers.IO) { container.syncEngine.importableFolderCalendars() }
    }

    var allFilesGranted by remember { mutableStateOf(hasAllFilesAccess()) }
    var showFolderPicker by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                allFilesGranted = hasAllFilesAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showFolderPicker) {
        FolderPickerDialog(
            initialPath = folderPathFromUri(folderUri),
            onDismiss = { showFolderPicker = false },
            onSelected = { path ->
                val uri = folderUriForPath(path)
                showFolderPicker = false
                scope.launch { container.settings.setFolderUri(uri) }
            },
        )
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

            val imp = importable
            if (!imp.isNullOrEmpty()) {
                HorizontalDivider()
                SectionHeader("Available in the sync folder")
                InfoText("Found in the folder but not on this device yet. Import to create an offline calendar and sync it.")
                imp.forEach { dir ->
                    ImportRow(dir) {
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { container.syncEngine.importFolderCalendar(dir) }
                            if (ok) SyncScheduler.syncNow(context)
                            refresh++
                        }
                    }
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
            SectionHeader("Time range")
            InfoText(
                "Only events overlapping this window are exported/imported. Events outside it keep " +
                    "their files — they are never treated as deleted.",
            )
            RangeRows(
                label = "Past events",
                selected = pastDays,
                options = SettingsRepository.PAST_DAY_OPTIONS,
                onSelect = { days ->
                    scope.launch {
                        container.settings.setWindowPastDays(days)
                        SyncScheduler.syncNow(context)
                    }
                },
            )
            RangeRows(
                label = "Future events",
                selected = futureDays,
                options = SettingsRepository.FUTURE_DAY_OPTIONS,
                onSelect = { days ->
                    scope.launch {
                        container.settings.setWindowFutureDays(days)
                        SyncScheduler.syncNow(context)
                    }
                },
            )

            HorizontalDivider()
            SectionHeader("Sync folder")
            Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                Text(
                    folderUri?.let { folderDisplayName(it) } ?: "No folder selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (!allFilesGranted) {
                    Text(
                        "“All files access” is required to pick and use the sync folder.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { openAllFilesAccessSettings(context) }) {
                        Text("Grant all files access")
                    }
                    Spacer(Modifier.height(8.dp))
                }
                OutlinedButton(
                    onClick = {
                        if (hasAllFilesAccess()) showFolderPicker = true
                        else openAllFilesAccessSettings(context)
                    },
                ) {
                    Text(if (folderUri == null) "Choose folder" else "Change folder")
                }
            }

            HorizontalDivider()
            SectionHeader("About")
            Text(
                "Calendar File Sync · Version $versionName",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun RangeRows(
    label: String,
    selected: Int,
    options: List<Int>,
    onSelect: (Int) -> Unit,
) {
    Text(
        label,
        style = MaterialTheme.typography.bodyMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 4.dp),
    )
    options.forEach { days ->
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(selected = selected == days, onClick = { onSelect(days) })
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected == days, onClick = null)
            Text(daysLabel(days), Modifier.padding(start = 12.dp))
        }
    }
}

private fun daysLabel(days: Int): String = when {
    days < 0 -> "Unlimited"
    days == 1 -> "1 day"
    days % 365 == 0 && days >= 365 -> "${days / 365} year${if (days > 365) "s" else ""}"
    else -> "$days days"
}

@Composable
private fun ImportRow(dirName: String, onImport: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(dirName, style = MaterialTheme.typography.bodyLarge)
            Text(
                "In the sync folder",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        OutlinedButton(onClick = onImport) { Text("Import") }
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
                    if (cal.isExchange) append(" · personal events only (meetings read-only)")
                    else if (!cal.isWritable) append(" · read-only")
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
