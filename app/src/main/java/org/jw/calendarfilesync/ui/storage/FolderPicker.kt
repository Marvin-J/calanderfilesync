package org.jw.calendarfilesync.ui.storage

import android.app.Activity
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.jw.calendarfilesync.AppContainer
import org.jw.calendarfilesync.data.files.StorageAccess
import java.io.File

/**
 * Folder chooser with two paths.
 *
 * 1. The system document picker (SAF) — the normal route, no storage permission required.
 * 2. "All files access" plus a plain path — for ROMs where the picker closes immediately without
 *    letting the user browse, which otherwise makes it impossible to choose (or re-choose) a folder.
 *
 * Launch failures are caught and shown instead of crashing the activity, which is what makes the
 * picker "flash by" and the app restart.
 */
@Composable
fun FolderPickerDialog(
    container: AppContainer,
    current: String?,
    onPicked: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var error by remember { mutableStateOf<String?>(null) }
    var allFilesAccess by remember { mutableStateOf(StorageAccess.hasAllFilesAccess()) }
    var customPath by remember { mutableStateOf(StorageAccess.defaultFolderPath()) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                allFilesAccess = StorageAccess.hasAllFilesAccess()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val pickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val uri = result.data?.data
        if (result.resultCode == Activity.RESULT_OK && uri != null) {
            container.folderRepository.persistPermission(uri)
            onPicked(uri.toString())
        } else if (result.resultCode != Activity.RESULT_CANCELED) {
            error = "系统文件选择器没有返回目录（resultCode=${result.resultCode}）。" +
                "请改用下方的「本机目录」方式。"
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        allFilesAccess = StorageAccess.hasAllFilesAccess()
        if (!allFilesAccess) error = "还没有获得「所有文件访问权限」，请在上一步页面里打开开关。"
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("同步文件夹") },
        text = {
            Column(Modifier.fillMaxWidth()) {
                Text(
                    StorageAccess.displayName(current) ?: "尚未选择",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))

                OutlinedButton(
                    onClick = {
                        error = null
                        runCatching {
                            pickerLauncher.launch(StorageAccess.pickerIntent(context))
                        }.onFailure {
                            error = "无法打开系统文件选择器（${it.javaClass.simpleName}）。" +
                                "请改用下方的「本机目录」方式。"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("系统文件选择器（推荐）")
                }

                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Spacer(Modifier.height(12.dp))

                Text(
                    "本机目录：需要「所有文件访问权限」。选中的就是真实路径，Syncthing 可以直接共享这个目录。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))

                if (!allFilesAccess) {
                    OutlinedButton(
                        onClick = {
                            error = null
                            runCatching {
                                permissionLauncher.launch(StorageAccess.allFilesAccessIntent(context))
                            }.onFailure {
                                error = "打不开权限页面，请到系统设置手动授予「所有文件访问权限」。"
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("授予所有文件访问权限")
                    }
                } else {
                    OutlinedTextField(
                        value = customPath,
                        onValueChange = { customPath = it },
                        label = { Text("文件夹路径") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            error = null
                            val dir = File(customPath.trim())
                            if (!dir.isDirectory && !runCatching { dir.mkdirs() }.getOrDefault(false)) {
                                error = "无法创建目录：${dir.absolutePath}"
                            } else {
                                onPicked(Uri.fromFile(dir).toString())
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("使用这个目录")
                    }
                }

                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
