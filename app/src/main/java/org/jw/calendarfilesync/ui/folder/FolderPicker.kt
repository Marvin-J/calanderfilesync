package org.jw.calendarfilesync.ui.folder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** True when the app holds Android's "All files access" (MANAGE_EXTERNAL_STORAGE) permission. */
fun hasAllFilesAccess(): Boolean = Environment.isExternalStorageManager()

/** Opens the system screen where the user can grant "All files access" to this app. */
fun openAllFilesAccessSettings(context: Context) {
    val appIntent = Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:${context.packageName}"),
    )
    val opened = runCatching { context.startActivity(appIntent) }.isSuccess
    if (!opened) {
        runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
    }
}

/** Plain filesystem path of a folder URI previously selected with the in-app picker, else null. */
fun folderPathFromUri(uriString: String?): String? {
    if (uriString == null) return null
    val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return null
    return if (uri.scheme == "file") uri.path else null
}

/** URI stored in settings for a folder selected by filesystem path. */
fun folderUriForPath(path: String): String = Uri.fromFile(File(path)).toString()

/** Human-readable folder for display: the raw path for file URIs, else the decoded URI. */
fun folderDisplayName(uriString: String): String =
    folderPathFromUri(uriString) ?: Uri.decode(uriString)

/**
 * In-app directory picker backed by direct filesystem access (requires "All files access").
 * Used instead of the system DocumentsUI tree picker, which on some ROMs closes immediately.
 */
@Composable
fun FolderPickerDialog(
    initialPath: String? = null,
    onDismiss: () -> Unit,
    onSelected: (String) -> Unit,
) {
    val root = remember { Environment.getExternalStorageDirectory() }
    var current by remember {
        val start = initialPath?.let { File(it) }?.takeIf { it.isDirectory && it.canRead() }
        mutableStateOf(start ?: root)
    }
    val dirs by produceState<List<File>?>(null, current) {
        value = withContext(Dispatchers.IO) {
            current.listFiles()
                ?.filter { it.isDirectory && it.canRead() && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
        }
    }
    val parent = current.parentFile?.takeIf { it.absolutePath.startsWith(root.absolutePath) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose sync folder") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    current.absolutePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                ) {
                    LazyColumn {
                        if (parent != null) {
                            item {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { current = parent }
                                        .padding(vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(Icons.Filled.ArrowUpward, contentDescription = null, modifier = Modifier.size(20.dp))
                                    Spacer(Modifier.width(10.dp))
                                    Text("..")
                                }
                            }
                        }
                        val list = dirs
                        if (list != null && list.isEmpty()) {
                            item {
                                Text(
                                    "No subfolders",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        items(list ?: emptyList()) { dir ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable { current = dir }
                                    .padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Text(dir.name)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSelected(current.absolutePath) }) { Text("Select this folder") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
