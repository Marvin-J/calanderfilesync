package org.jw.calendarfilesync.data.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/** One calendar subdirectory in the synced folder. */
data class RemoteDir(
    val docId: String,
    val name: String,
)

/**
 * Metadata of one `<uid>.ics` file inside a calendar subdirectory, obtained WITHOUT opening it.
 * [modified] + [size] are the change signal used to decide whether the file must be read.
 */
data class RemoteFile(
    val docId: String,
    val fileName: String,
    val calendarDir: String,
    val uid: String,
    val modified: Long,
    val size: Long,
    val isConflict: Boolean,
)

/**
 * All folder I/O against the user-picked folder. Two access modes are supported:
 * - a `file://` path (preferred; picked with the in-app folder browser) read/written directly via
 *   [File], which requires Android's "All files access" permission;
 * - a SAF `content://` tree URI, kept for backward compatibility with folders chosen earlier.
 * The folder is two levels deep: one subdirectory per calendar, one `<uid>.ics` file per event.
 * Filenames are stable so two devices editing the same event write to the same path, letting
 * Syncthing produce `<uid>.sync-conflict-*.ics` for conflicts.
 */
class FolderRepository(private val context: Context) {

    private val resolver get() = context.contentResolver

    private fun isFileUri(uri: Uri): Boolean = uri.scheme == "file"

    private fun rootFile(uri: Uri): File? = uri.path?.takeIf { it.isNotBlank() }?.let { File(it) }

    fun persistPermission(treeUri: Uri) {
        if (isFileUri(treeUri)) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { resolver.takePersistableUriPermission(treeUri, flags) }
    }

    /** True if we still hold read/write access to [treeUri] and it resolves. */
    fun isAccessible(treeUri: Uri): Boolean {
        if (isFileUri(treeUri)) {
            val dir = rootFile(treeUri) ?: return false
            return Environment.isExternalStorageManager() && dir.exists() && dir.isDirectory && dir.canWrite()
        }
        val held = resolver.persistedUriPermissions.any {
            it.uri == treeUri && it.isReadPermission && it.isWritePermission
        }
        if (!held) return false
        return runCatching {
            resolver.query(rootChildrenUri(treeUri), arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { true } ?: false
        }.getOrDefault(false)
    }

    /** List the calendar subdirectories (one cheap cursor over the root). */
    fun listCalendarDirs(treeUri: Uri): List<RemoteDir> {
        if (isFileUri(treeUri)) {
            val root = rootFile(treeUri) ?: return emptyList()
            return root.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                ?.map { RemoteDir(docId = it.absolutePath, name = it.name) }
                ?: emptyList()
        }
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val out = ArrayList<RemoteDir>()
        resolver.query(rootChildrenUri(treeUri), projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(2) != DocumentsContract.Document.MIME_TYPE_DIR) continue
                val name = c.getString(1) ?: continue
                out += RemoteDir(docId = c.getString(0), name = name)
            }
        }
        return out
    }

    /** Return the subdirectory's document id for [name], creating it if absent. */
    fun ensureCalendarDir(treeUri: Uri, name: String): String? {
        if (isFileUri(treeUri)) {
            val root = rootFile(treeUri) ?: return null
            val dir = File(root, name)
            if (!dir.exists() && !dir.mkdirs()) return null
            return if (dir.isDirectory) dir.absolutePath else null
        }
        listCalendarDirs(treeUri).firstOrNull { it.name == name }?.let { return it.docId }
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
        val created = runCatching {
            DocumentsContract.createDocument(resolver, rootUri, DocumentsContract.Document.MIME_TYPE_DIR, name)
        }.getOrNull() ?: return null
        return DocumentsContract.getDocumentId(created)
    }

    fun deleteDir(treeUri: Uri, dirDocId: String): Boolean {
        if (isFileUri(treeUri)) return runCatching { File(dirDocId).deleteRecursively() }.getOrDefault(false)
        return runCatching {
            DocumentsContract.deleteDocument(resolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, dirDocId))
        }.getOrDefault(false)
    }

    /** One cheap cursor over a calendar subdirectory; opens no files. */
    fun listEvents(treeUri: Uri, dirDocId: String, dirName: String): List<RemoteFile> {
        if (isFileUri(treeUri)) {
            val dir = File(dirDocId)
            return dir.listFiles()
                ?.filter { it.isFile }
                ?.mapNotNull { f ->
                    val parsed = parseIcsName(f.name) ?: return@mapNotNull null
                    RemoteFile(
                        docId = f.absolutePath,
                        fileName = f.name,
                        calendarDir = dirName,
                        uid = parsed.first,
                        modified = f.lastModified(),
                        size = f.length(),
                        isConflict = parsed.second,
                    )
                }
                ?: emptyList()
        }
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        val out = ArrayList<RemoteFile>()
        resolver.query(childrenUri, projection, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue
                val parsed = parseIcsName(name) ?: continue
                out += RemoteFile(
                    docId = c.getString(0),
                    fileName = name,
                    calendarDir = dirName,
                    uid = parsed.first,
                    modified = if (c.isNull(2)) 0 else c.getLong(2),
                    size = if (c.isNull(3)) 0 else c.getLong(3),
                    isConflict = parsed.second,
                )
            }
        }
        return out
    }

    /** List every `<uid>.ics` across all calendar subdirectories. */
    fun listAll(treeUri: Uri): List<RemoteFile> =
        listCalendarDirs(treeUri).flatMap { listEvents(treeUri, it.docId, it.name) }

    fun read(treeUri: Uri, docId: String): String? {
        if (isFileUri(treeUri)) {
            return runCatching { File(docId).readBytes().toString(Charsets.UTF_8) }.getOrNull()
        }
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return runCatching {
            resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull()
    }

    /**
     * Create or overwrite `<uid>.ics` inside [dirDocId] with [content]. Returns its document id.
     *
     * [existingDocId] is only a hint: if that document is gone (folder re-created, provider
     * re-indexed) the write falls back to a lookup and then to creating a fresh file, instead of
     * failing forever on a stale id.
     */
    fun write(treeUri: Uri, dirDocId: String, uid: String, content: String, existingDocId: String?): String? {
        if (isFileUri(treeUri)) {
            val dir = File(dirDocId)
            val existing = existingDocId?.let { File(it) }
                ?.takeIf { it.isFile && it.parentFile?.absolutePath == dir.absolutePath }
            val target = existing ?: File(dir, "$uid.ics")
            val ok = runCatching {
                target.writeBytes(content.toByteArray(Charsets.UTF_8)); true
            }.getOrDefault(false)
            return if (ok) target.absolutePath else null
        }
        val existing = existingDocId ?: findDocId(treeUri, dirDocId, "$uid.ics")
        if (existing != null) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, existing)
            if (overwrite(uri, content)) return existing
        }
        // The hinted id may be stale — retry with a fresh lookup before creating a new file.
        val lookup = if (existingDocId != null) findDocId(treeUri, dirDocId, "$uid.ics") else null
        if (lookup != null && lookup != existing) {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, lookup)
            if (overwrite(uri, content)) return lookup
        }
        val created = createIcs(treeUri, dirDocId, uid) ?: return null
        return if (overwrite(created, content)) DocumentsContract.getDocumentId(created) else null
    }

    private fun overwrite(uri: Uri, content: String): Boolean = runCatching {
        resolver.openOutputStream(uri, "wt")?.use {
            it.write(content.toByteArray(Charsets.UTF_8))
            true
        } ?: false
    }.getOrDefault(false)

    fun delete(treeUri: Uri, docId: String): Boolean {
        if (isFileUri(treeUri)) return runCatching { File(docId).delete() }.getOrDefault(false)
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        return runCatching { DocumentsContract.deleteDocument(resolver, uri) }.getOrDefault(false)
    }

    /** Freshly read metadata for one file (used after a write to record mtime/size). */
    fun stat(treeUri: Uri, dirName: String, docId: String): RemoteFile? {
        if (isFileUri(treeUri)) {
            val f = File(docId)
            if (!f.exists() || !f.isFile) return null
            val parsed = parseIcsName(f.name) ?: return null
            return RemoteFile(
                docId = f.absolutePath,
                fileName = f.name,
                calendarDir = dirName,
                uid = parsed.first,
                modified = f.lastModified(),
                size = f.length(),
                isConflict = parsed.second,
            )
        }
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        return resolver.query(uri, projection, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return null
            val name = c.getString(0) ?: return null
            val parsed = parseIcsName(name) ?: return null
            RemoteFile(
                docId = docId,
                fileName = name,
                calendarDir = dirName,
                uid = parsed.first,
                modified = if (c.isNull(1)) 0 else c.getLong(1),
                size = if (c.isNull(2)) 0 else c.getLong(2),
                isConflict = parsed.second,
            )
        }
    }

    // ---- internals ----

    private fun rootChildrenUri(treeUri: Uri): Uri {
        val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
        return DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocId)
    }

    private fun findDocId(treeUri: Uri, dirDocId: String, fileName: String): String? =
        listEvents(treeUri, dirDocId, "").firstOrNull { it.fileName == fileName }?.docId

    private fun createIcs(treeUri: Uri, dirDocId: String, uid: String): Uri? {
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, dirDocId)
        val created = runCatching {
            DocumentsContract.createDocument(resolver, parentUri, "text/calendar", uid)
        }.getOrNull() ?: return null
        // Guarantee the on-disk name is exactly "<uid>.ics" (providers vary on extensions).
        val desired = "$uid.ics"
        val currentName = displayName(created)
        if (currentName != null && currentName != desired) {
            runCatching { DocumentsContract.renameDocument(resolver, created, desired) }.getOrNull()?.let { return it }
        }
        return created
    }

    private fun displayName(uri: Uri): String? = runCatching {
        resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    companion object {
        private const val CONFLICT_MARKER = ".sync-conflict-"

        /** Returns (uid, isConflict) for a `.ics` file, or null if not one of ours. */
        fun parseIcsName(name: String): Pair<String, Boolean>? {
            if (!name.endsWith(".ics", ignoreCase = true)) return null
            val base = name.dropLast(4)
            val idx = base.indexOf(CONFLICT_MARKER)
            return if (idx >= 0) base.substring(0, idx) to true
            else base to false
        }

        /** Sanitize a calendar display name into a safe directory name. */
        fun sanitizeDirName(displayName: String): String {
            val cleaned = displayName
                .map { if (it.isLetterOrDigit() || it == ' ' || it == '-' || it == '_' || it == '.') it else '_' }
                .joinToString("")
                .trim()
                .trim('.')
            return cleaned.take(120).ifBlank { "calendar" }
        }
    }
}
