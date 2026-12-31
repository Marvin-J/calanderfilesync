package org.jw.calendarfilesync.data.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import java.io.File

/**
 * Helpers for choosing the sync folder.
 *
 * The primary path is the Storage Access Framework (a persistable tree URI). Some ROMs ship without
 * a working DocumentsUI, or the picker returns immediately without letting the user browse, which
 * makes the folder impossible to choose. For those devices the app offers a second path: grant
 * "All files access" and use a real directory on shared storage — the same directory Syncthing
 * watches, since Syncthing works on real paths anyway.
 */
object StorageAccess {

    const val DEFAULT_DIR_NAME = "CalendarFileSync"

    fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()

    fun allFilesAccessIntent(context: Context): Intent {
        val perApp = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
            data = Uri.parse("package:${context.packageName}")
        }
        val fallback = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
        return if (perApp.resolveActivity(context.packageManager) != null) perApp else fallback
    }

    /** Default on-disk location for the "no picker" path, created on demand by the engine. */
    fun defaultFolderPath(): String {
        val root = Environment.getExternalStorageDirectory()?.absolutePath ?: "/storage/emulated/0"
        return "$root/$DEFAULT_DIR_NAME"
    }

    /** Build the SAF picker intent with persistable read/write grants. */
    fun pickerIntent(initial: Uri? = null): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            if (initial != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial)
        }

    /** False when the device has no activity that can handle the tree picker. */
    fun hasPicker(context: Context): Boolean =
        runCatching { pickerIntent().resolveActivity(context.packageManager) != null }.getOrDefault(false)

    /** Turn a user-entered path into the `file://` folder URI stored in settings. */
    fun folderUriForPath(path: String): Uri = Uri.fromFile(File(path.trim()))

    /** Human-readable form of a stored folder URI. */
    fun displayName(folderUri: String?): String? = folderUri?.let {
        runCatching {
            val uri = Uri.parse(it)
            if (uri.scheme == "file") uri.path ?: it else Uri.decode(it)
        }.getOrNull()
    }
}
