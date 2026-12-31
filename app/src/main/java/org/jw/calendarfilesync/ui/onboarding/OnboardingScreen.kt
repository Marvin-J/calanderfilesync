package org.jw.calendarfilesync.ui.onboarding

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jw.calendarfilesync.AppContainer
import org.jw.calendarfilesync.sync.SyncScheduler
import org.jw.calendarfilesync.ui.folder.FolderPickerDialog
import org.jw.calendarfilesync.ui.folder.folderDisplayName
import org.jw.calendarfilesync.ui.folder.folderPathFromUri
import org.jw.calendarfilesync.ui.folder.folderUriForPath
import org.jw.calendarfilesync.ui.folder.hasAllFilesAccess
import org.jw.calendarfilesync.ui.folder.openAllFilesAccessSettings

@Composable
fun OnboardingScreen(container: AppContainer, onFinished: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var calendarGranted by remember { mutableStateOf(hasCalendar(context)) }
    var notificationsGranted by remember { mutableStateOf(hasNotifications(context)) }
    var allFilesGranted by remember { mutableStateOf(hasAllFilesAccess()) }
    var folderUri by remember { mutableStateOf<String?>(null) }
    var showFolderPicker by remember { mutableStateOf(false) }
    var batteryUnrestricted by remember { mutableStateOf(isBatteryUnrestricted(context)) }

    // Re-check every permission when we return to this screen (e.g. after the system battery
    // dialog closes), so the checkmarks update without needing a second tap.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                calendarGranted = hasCalendar(context)
                notificationsGranted = hasNotifications(context)
                allFilesGranted = hasAllFilesAccess()
                batteryUnrestricted = isBatteryUnrestricted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Load any previously chosen folder.
    LaunchedFolderLoader(container) { folderUri = it }

    val calendarLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { calendarGranted = hasCalendar(context) }

    val notificationsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> notificationsGranted = granted }

    if (showFolderPicker) {
        FolderPickerDialog(
            initialPath = folderPathFromUri(folderUri),
            onDismiss = { showFolderPicker = false },
            onSelected = { path ->
                val uri = folderUriForPath(path)
                folderUri = uri
                showFolderPicker = false
                scope.launch { container.settings.setFolderUri(uri) }
            },
        )
    }

    Scaffold { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            Text("Set up sync", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(
                "Grant a few permissions and pick the folder Syncthing will replicate.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))

            StepCard(
                icon = Icons.Filled.CalendarMonth,
                title = "Calendar access",
                subtitle = "Read and write your device calendars.",
                done = calendarGranted,
                actionLabel = if (calendarGranted) "Granted" else "Grant",
                onAction = {
                    calendarLauncher.launch(
                        arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
                    )
                },
            )
            Spacer(Modifier.height(12.dp))
            StepCard(
                icon = Icons.Filled.Notifications,
                title = "Notifications",
                subtitle = "Show a quiet notification while syncing runs in the background.",
                done = notificationsGranted,
                actionLabel = if (notificationsGranted) "Granted" else "Allow",
                onAction = { notificationsLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) },
            )
            Spacer(Modifier.height(12.dp))
            StepCard(
                icon = Icons.Filled.Folder,
                title = "All files access",
                subtitle = "Required so the app can read and write the sync folder.",
                done = allFilesGranted,
                actionLabel = if (allFilesGranted) "Granted" else "Grant",
                onAction = { openAllFilesAccessSettings(context) },
            )
            Spacer(Modifier.height(12.dp))
            StepCard(
                icon = Icons.Filled.Folder,
                title = "Sync folder",
                subtitle = folderUri?.let { folderDisplayName(it) }
                    ?: "Choose the folder Syncthing watches.",
                done = folderUri != null,
                actionLabel = if (folderUri != null) "Change" else "Choose",
                onAction = {
                    if (hasAllFilesAccess()) showFolderPicker = true
                    else openAllFilesAccessSettings(context)
                },
            )
            Spacer(Modifier.height(12.dp))
            StepCard(
                icon = Icons.Filled.CheckCircle,
                title = "Reliable background sync",
                subtitle = "Let the app ignore battery optimizations (recommended).",
                done = batteryUnrestricted,
                actionLabel = if (batteryUnrestricted) "Done" else "Allow",
                optional = true,
                onAction = {
                    // The list refreshes on ON_RESUME when the dialog closes.
                    requestBatteryExemption(context)
                },
            )

            Spacer(Modifier.height(28.dp))
            Button(
                onClick = {
                    scope.launch {
                        val cfg = container.settings.snapshot()
                        container.settings.setOnboardingComplete(true)
                        SyncScheduler.schedulePeriodic(context, cfg.intervalMinutes)
                        SyncScheduler.syncNow(context)
                        onFinished()
                    }
                },
                enabled = calendarGranted && folderUri != null,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Text("Finish setup")
            }
            if (!calendarGranted || folderUri == null) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Calendar access and a sync folder are required.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun LaunchedFolderLoader(container: AppContainer, onLoaded: (String?) -> Unit) {
    androidx.compose.runtime.LaunchedEffect(Unit) {
        onLoaded(container.settings.folderUri.first())
    }
}

@Composable
private fun StepCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    done: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    optional: Boolean = false,
) {
    Card {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = if (done) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                contentDescription = null,
                tint = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
            )
            Spacer(Modifier.width(12.dp))
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    subtitle + if (optional) " (optional)" else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = onAction, enabled = !done || actionLabel == "Change") {
                Text(actionLabel)
            }
        }
    }
}

private fun hasCalendar(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CALENDAR) ==
        PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_CALENDAR) ==
        PackageManager.PERMISSION_GRANTED

private fun hasNotifications(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

private fun isBatteryUnrestricted(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun requestBatteryExemption(context: Context) {
    runCatching {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        context.startActivity(intent)
    }
}
