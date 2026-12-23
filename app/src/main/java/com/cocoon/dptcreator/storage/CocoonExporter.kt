package com.cocoon.dptcreator.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.cocoon.dptcreator.data.GameEntry
import com.cocoon.dptcreator.generator.DptGenerator

data class ExistingDptReport(
    val totalDptFiles: Int,
    val matchingFiles: List<String>,
    val missingFiles: List<String>
)

data class ExportReport(val created: Int, val skipped: Int, val errors: List<String>)
data class OrphanDptFile(val name: String, val targetId: String, val uri: Uri)
data class DptCleanupReport(val deleted: Int, val errors: List<String>)

class CocoonExporter(private val context: Context) {
    /**
     * Read the directory through BOTH SAF query and DocumentFile.listFiles().
     * Some document providers return a valid but incomplete/empty cursor, so an
     * empty query result must not suppress the DocumentFile fallback.
     */
    private fun childNames(treeUri: Uri, directory: DocumentFile): Set<String> {
        val names = linkedSetOf<String>()

        try {
            val treeDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                treeDocumentId
            )
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (nameColumn >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(nameColumn)?.let(names::add)
                    }
                }
            }
        } catch (_: Exception) {
            // Continue with DocumentFile listing below.
        }

        try {
            directory.listFiles().mapNotNullTo(names) { it.name }
        } catch (_: Exception) {
            // Keep any names obtained from the SAF query.
        }
        return names
    }

    private fun existingDptNames(treeUri: Uri, directory: DocumentFile): Set<String> =
        childNames(treeUri, directory)
            .filter { it.endsWith(".dpt", ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.lowercase() }

    /** Scans the selected directory's top level and compares expected filenames for enabled games. */
    fun inspect(treeUri: Uri, games: List<GameEntry>): ExistingDptReport {
        val directory = DocumentFile.fromTreeUri(context, treeUri)
            ?: error("Could not open the selected directory.")
        require(directory.isDirectory) { "The selected location is not a directory." }

        val existingNames = existingDptNames(treeUri, directory)
        val expected = games.filter { it.enabled }.map { DptGenerator.filename(it) }
        return ExistingDptReport(
            totalDptFiles = existingNames.size,
            matchingFiles = expected.filter { it.lowercase() in existingNames },
            missingFiles = expected.filter { it.lowercase() !in existingNames }
        )
    }


    /** Finds app-style DPT files whose embedded ScummVM target is absent from the new INI. */
    fun findOrphanedDptFiles(treeUri: Uri, validTargetIds: Set<String>): List<OrphanDptFile> {
        val directory = DocumentFile.fromTreeUri(context, treeUri)
            ?: error("Could not open the selected directory.")
        require(directory.isDirectory) { "The selected location is not a directory." }
        val valid = validTargetIds.map { it.lowercase() }.toSet()
        return directory.listFiles().mapNotNull { file ->
            val name = file.name ?: return@mapNotNull null
            if (!file.isFile || !name.endsWith(".dpt", ignoreCase = true)) return@mapNotNull null
            try {
                val content = context.contentResolver.openInputStream(file.uri)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: return@mapNotNull null
                val target = Regex("(?m)^\\[scummvm_id]\\s+([A-Za-z0-9_-]+)\\s*$")
                    .find(content)?.groupValues?.getOrNull(1)
                    ?: return@mapNotNull null
                if (target.lowercase() !in valid) OrphanDptFile(name, target, file.uri) else null
            } catch (_: Exception) {
                // Unknown/unreadable DPT files are deliberately preserved.
                null
            }
        }
    }

    fun deleteOrphanedDptFiles(files: List<OrphanDptFile>): DptCleanupReport {
        var deleted = 0
        val errors = mutableListOf<String>()
        files.forEach { orphan ->
            try {
                val document = DocumentFile.fromSingleUri(context, orphan.uri)
                if (document?.delete() == true) deleted++
                else errors += "Could not delete ${orphan.name}"
            } catch (e: Exception) {
                errors += "${orphan.name}: ${e.message ?: "Delete failed"}"
            }
        }
        return DptCleanupReport(deleted, errors)
    }

    fun export(treeUri: Uri, games: List<GameEntry>): ExportReport {
        val directory = DocumentFile.fromTreeUri(context, treeUri)
            ?: return ExportReport(0, 0, listOf("Could not open the selected directory."))
        if (!directory.isDirectory) {
            return ExportReport(0, 0, listOf("The selected location is not a directory."))
        }

        var created = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val existingNames = existingDptNames(treeUri, directory).toMutableSet()

        games.filter { it.enabled }.forEach { game ->
            try {
                // Refresh immediately before every create. SAF providers may cache or
                // incompletely report directory contents in the initial listing.
                existingNames += existingDptNames(treeUri, directory)
                val name = DptGenerator.filename(game)
                val key = name.lowercase()
                if (key in existingNames) {
                    skipped++
                    return@forEach
                }

                val file = directory.createFile("application/x-cocoon-dpt", name)
                    ?: throw IllegalStateException("Could not create $name")

                val actualName = file.name
                if (actualName == null || !actualName.equals(name, ignoreCase = true)) {
                    file.delete()
                    throw IllegalStateException(
                        "The storage provider tried to create '$name' as '${actualName ?: "<unknown>"}'. " +
                            "The unexpected file was removed to prevent numbered duplicates. " +
                            "Please check the destination folder's permissions and refresh its contents."
                    )
                }

                context.contentResolver.openOutputStream(file.uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use {
                    it.write(DptGenerator.content(game))
                } ?: throw IllegalStateException("Could not write $name")
                existingNames += key
                created++
            } catch (e: Exception) {
                errors += "${game.title}: ${e.message ?: "Unknown error"}"
            }
        }
        return ExportReport(created, skipped, errors)
    }
}
