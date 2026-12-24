package com.cocoon.dptcreator.zip

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.cocoon.dptcreator.data.GameEntry
import com.cocoon.dptcreator.generator.DptGenerator
import kotlinx.coroutines.CancellationException
import java.io.BufferedOutputStream
import java.net.URLDecoder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class FolderCandidate(
    val name: String,
    val uri: Uri,
    val documentId: String?
)

data class MatchedFolderGroup(
    val key: String,
    val folderName: String?,
    val folderUri: Uri?,
    val candidates: List<GameEntry>,
    val selectedScummvmId: String
) {
    val hasConflict: Boolean get() = candidates.size > 1
    val selectedGame: GameEntry
        get() = candidates.firstOrNull { it.scummvmId == selectedScummvmId } ?: candidates.first()
}

data class SourceFileItem(
    val relativePath: String,
    val uri: Uri,
    val sizeBytes: Long
)

data class ZipPackProgress(
    val gameTitle: String,
    val gameIndex: Int,
    val totalGames: Int,
    val currentFile: String,
    val fileBytesWritten: Long,
    val gameTotalBytes: Long,
    val phaseLabel: String
)

data class ZipPackReport(
    val created: Int,
    val skipped: Int,
    val cancelled: Boolean,
    val errors: List<String>
)

class StoredZipPacker(private val context: Context) {
    companion object {
        const val META_ENTRY_NAME = ".scummvm-meta.ini"
        private const val BUFFER_SIZE = 128 * 1024
        private const val FREE_SPACE_OVERHEAD_BYTES = 16L * 1024L * 1024L
        private val JUNK_FILE_NAMES = setOf(".ds_store", "thumbs.db", "desktop.ini")

        fun zipFilename(game: GameEntry): String {
            val dptName = DptGenerator.filename(game)
            return dptName.removeSuffix(".dpt") + ".zip"
        }

        fun metaIniBytes(game: GameEntry): ByteArray {
            val cleanTitle = DptGenerator.cleanTitle(game.title)
            val content = buildString {
                appendLine("[scummvm_zip]")
                appendLine("format=1")
                appendLine("scummvm_id=${game.scummvmId}")
                if (!game.gameId.isNullOrBlank()) {
                    appendLine("gameid=${game.gameId.trim()}")
                }
                appendLine("title=$cleanTitle")
            }
            return content.toByteArray(Charsets.UTF_8)
        }

        /**
         * Extracts the trailing folder name from ScummVM `path=` values, including POSIX paths,
         * Windows paths, and Android SAF URIs such as `saf://.../primary%3AGames%2FMonkey`.
         */
        fun extractFolderName(rawPath: String?): String? {
            if (rawPath.isNullOrBlank()) return null
            val decoded = runCatching { URLDecoder.decode(rawPath.trim(), Charsets.UTF_8.name()) }
                .getOrDefault(rawPath.trim())
            val normalized = decoded
                .replace('\\', '/')
                .trimEnd('/')
            val afterSlash = normalized.substringAfterLast('/')
            val afterColon = afterSlash.substringAfterLast(':')
            return afterColon.trim().takeIf { it.isNotEmpty() }
        }

        private fun isJunkRelativePath(relativePath: String): Boolean {
            val parts = relativePath.split('/')
            if (parts.any { it.equals("__MACOSX", ignoreCase = true) }) return true
            val fileName = parts.last().lowercase()
            return fileName in JUNK_FILE_NAMES || fileName.startsWith("._")
        }
    }

    /**
     * Lists direct child subfolders of [rootTreeUri] using both `DocumentsContract` and
     * `DocumentFile.listFiles()` fallback for SAF provider reliability.
     */
    fun listSubfolders(rootTreeUri: Uri): List<FolderCandidate> {
        val byLowerName = linkedMapOf<String, FolderCandidate>()

        try {
            val treeDocId = DocumentsContract.getTreeDocumentId(rootTreeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(rootTreeUri, treeDocId)
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    if (docId != null && name != null && mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(rootTreeUri, docId)
                        byLowerName.putIfAbsent(name.lowercase(), FolderCandidate(name, uri, docId))
                    }
                }
            }
        } catch (_: Exception) {
            // Fall through to DocumentFile listing.
        }

        try {
            val rootDir = DocumentFile.fromTreeUri(context, rootTreeUri)
            rootDir?.listFiles()?.forEach { file ->
                val name = file.name ?: return@forEach
                if (file.isDirectory) {
                    val docId = runCatching { DocumentsContract.getDocumentId(file.uri) }.getOrNull()
                    byLowerName.putIfAbsent(name.lowercase(), FolderCandidate(name, file.uri, docId))
                }
            }
        } catch (_: Exception) {
            // Keep SAF query results.
        }

        return byLowerName.values.sortedBy { it.name.lowercase() }
    }

    /**
     * Matches imported `scummvm.ini` games against subfolders in [rootTreeUri] and groups
     * entries that share the same source folder (or `sourcePath`) so conflicts can be resolved.
     */
    fun matchGamesToFolders(
        games: List<GameEntry>,
        rootTreeUri: Uri,
        manualOverrides: Map<String, Uri> = emptyMap()
    ): List<MatchedFolderGroup> {
        val subfolders = listSubfolders(rootTreeUri).associateBy { it.name.lowercase() }

        val grouped = linkedMapOf<String, Triple<FolderCandidate?, String?, MutableList<GameEntry>>>()
        games.forEach { game ->
            val manualUri = manualOverrides[game.scummvmId]
            val folder: FolderCandidate?
            val key: String
            if (manualUri != null) {
                val docName = runCatching {
                    DocumentFile.fromTreeUri(context, manualUri)?.name
                        ?: DocumentFile.fromSingleUri(context, manualUri)?.name
                }.getOrNull() ?: extractFolderName(manualUri.toString()) ?: manualUri.lastPathSegment
                val docId = runCatching { DocumentsContract.getDocumentId(manualUri) }.getOrNull()
                folder = FolderCandidate(docName ?: "Selected folder", manualUri, docId)
                key = "uri:${manualUri}"
            } else {
                val pathFolderName = extractFolderName(game.sourcePath)
                folder = pathFolderName?.let { subfolders[it.lowercase()] }
                    ?: subfolders[game.scummvmId.lowercase()]
                key = when {
                    folder != null -> "uri:${folder.uri}"
                    !game.sourcePath.isNullOrBlank() -> "path:${game.sourcePath.trim().lowercase()}"
                    else -> "id:${game.scummvmId.lowercase()}"
                }
            }

            val existing = grouped[key]
            if (existing == null) {
                grouped[key] = Triple(folder, extractFolderName(game.sourcePath), mutableListOf(game))
            } else {
                existing.third += game
            }
        }

        return grouped.entries.map { (key, triple) ->
            val (folder, hintName, candidates) = triple
            MatchedFolderGroup(
                key = key,
                folderName = folder?.name ?: hintName,
                folderUri = folder?.uri,
                candidates = candidates.sortedBy { it.title.lowercase() },
                selectedScummvmId = candidates.first().scummvmId
            )
        }.sortedWith(
            compareBy<MatchedFolderGroup> { it.folderUri == null }
                .thenBy { !it.hasConflict }
                .thenBy { it.selectedGame.title.lowercase() }
        )
    }

    /** Recursively lists all files inside [folderUri] with POSIX relative paths at the ZIP root. */
    fun listSourceFiles(folderUri: Uri, skipJunk: Boolean): List<SourceFileItem> {
        val result = mutableListOf<SourceFileItem>()
        val isTree = runCatching { DocumentsContract.isTreeUri(folderUri) }.getOrDefault(false)
        val treeUri = if (isTree) folderUri else null
        val rootDocId = if (isTree) {
            DocumentsContract.getTreeDocumentId(folderUri)
        } else {
            runCatching { DocumentsContract.getDocumentId(folderUri) }.getOrNull()
        }

        fun walkViaContract(parentTreeUri: Uri, parentDocId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(parentTreeUri, parentDocId)
            val children = mutableListOf<Triple<String, String, Pair<String?, Long>>>()
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val docId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    if (docId != null && name != null) {
                        children += Triple(docId, name, mime to size)
                    }
                }
            }

            children.forEach { (docId, name, meta) ->
                val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
                if (skipJunk && isJunkRelativePath(relPath)) return@forEach
                if (meta.first == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walkViaContract(parentTreeUri, docId, relPath)
                } else if (!relPath.equals(META_ENTRY_NAME, ignoreCase = true)) {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(parentTreeUri, docId)
                    result += SourceFileItem(relPath, docUri, meta.second.coerceAtLeast(0L))
                }
            }
        }

        fun walkViaDocFile(dir: DocumentFile, prefix: String) {
            dir.listFiles().forEach { file ->
                val name = file.name ?: return@forEach
                val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
                if (skipJunk && isJunkRelativePath(relPath)) return@forEach
                if (file.isDirectory) {
                    walkViaDocFile(file, relPath)
                } else if (!relPath.equals(META_ENTRY_NAME, ignoreCase = true)) {
                    result += SourceFileItem(relPath, file.uri, file.length().coerceAtLeast(0L))
                }
            }
        }

        val walkedContract = if (treeUri != null && rootDocId != null) {
            runCatching { walkViaContract(treeUri, rootDocId, "") }.isSuccess
        } else if (rootDocId != null) {
            // Try deriving a tree URI from a child document URI obtained via listSubfolders.
            val authority = folderUri.authority
            if (authority != null) {
                val derivedTree = runCatching {
                    DocumentsContract.buildTreeDocumentUri(authority, rootDocId)
                }.getOrNull()
                if (derivedTree != null) {
                    runCatching { walkViaContract(derivedTree, rootDocId, "") }.isSuccess
                } else false
            } else false
        } else false

        if (!walkedContract || result.isEmpty()) {
            val existingPaths = result.mapTo(mutableSetOf()) { it.relativePath }
            val dir = if (isTree) {
                DocumentFile.fromTreeUri(context, folderUri)
            } else {
                DocumentFile.fromSingleUri(context, folderUri)
            }
            if (dir != null && dir.isDirectory) {
                val beforeSize = result.size
                walkViaDocFile(dir, "")
                if (beforeSize > 0) {
                    // Deduplicate if both ran.
                    val merged = linkedMapOf<String, SourceFileItem>()
                    result.forEach { merged.putIfAbsent(it.relativePath, it) }
                    result.clear()
                    result.addAll(merged.values)
                }
            } else if (existingPaths.isEmpty() && folderUri.authority != null && rootDocId != null) {
                // Single-URI document cannot list children unless treeUri is provided.
                error("Could not enumerate files in selected folder.")
            }
        }

        return result.sortedBy { it.relativePath.lowercase() }
    }

    /**
     * Lists files inside a subfolder belonging to [gamesRootTreeUri] using the root tree's
     * persistent SAF permission.
     */
    fun listSourceFilesInTree(gamesRootTreeUri: Uri, folderUri: Uri, skipJunk: Boolean): List<SourceFileItem> {
        val result = mutableListOf<SourceFileItem>()
        val targetDocId = runCatching { DocumentsContract.getDocumentId(folderUri) }.getOrNull()
            ?: return listSourceFiles(folderUri, skipJunk)

        fun walk(docId: String, prefix: String) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(gamesRootTreeUri, docId)
            val children = mutableListOf<Triple<String, String, Pair<String?, Long>>>()
            context.contentResolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE
                ),
                null,
                null,
                null
            )?.use { cursor ->
                val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                while (cursor.moveToNext()) {
                    val childId = if (idCol >= 0) cursor.getString(idCol) else null
                    val name = if (nameCol >= 0) cursor.getString(nameCol) else null
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) else null
                    val size = if (sizeCol >= 0 && !cursor.isNull(sizeCol)) cursor.getLong(sizeCol) else -1L
                    if (childId != null && name != null) {
                        children += Triple(childId, name, mime to size)
                    }
                }
            }

            children.forEach { (childId, name, meta) ->
                val relPath = if (prefix.isEmpty()) name else "$prefix/$name"
                if (skipJunk && isJunkRelativePath(relPath)) return@forEach
                if (meta.first == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(childId, relPath)
                } else if (!relPath.equals(META_ENTRY_NAME, ignoreCase = true)) {
                    val docUri = DocumentsContract.buildDocumentUriUsingTree(gamesRootTreeUri, childId)
                    result += SourceFileItem(relPath, docUri, meta.second.coerceAtLeast(0L))
                }
            }
        }

        val ok = runCatching { walk(targetDocId, "") }.isSuccess
        if (!ok || result.isEmpty()) {
            val fallback = runCatching { listSourceFiles(folderUri, skipJunk) }.getOrNull()
            if (!fallback.isNullOrEmpty()) return fallback
        }
        return result.sortedBy { it.relativePath.lowercase() }
    }

    private fun existingZipNames(outputTreeUri: Uri, directory: DocumentFile): Set<String> {
        val names = linkedSetOf<String>()
        try {
            val treeDocId = DocumentsContract.getTreeDocumentId(outputTreeUri)
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(outputTreeUri, treeDocId)
            context.contentResolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (nameCol >= 0) {
                    while (cursor.moveToNext()) {
                        cursor.getString(nameCol)?.let(names::add)
                    }
                }
            }
        } catch (_: Exception) {
            // Continue with DocumentFile fallback.
        }
        try {
            directory.listFiles().mapNotNullTo(names) { it.name }
        } catch (_: Exception) {
            // Keep SAF query results.
        }
        return names.filter { it.endsWith(".zip", ignoreCase = true) }
            .mapTo(mutableSetOf()) { it.lowercase() }
    }

    private fun computeSizeAndCrc(uri: Uri, isCancelled: () -> Boolean): Pair<Long, Long> {
        val crc = CRC32()
        val buffer = ByteArray(BUFFER_SIZE)
        var size = 0L
        val stream = context.contentResolver.openInputStream(uri)
            ?: error("Could not read file for CRC calculation.")
        stream.use { input ->
            while (true) {
                if (isCancelled()) throw CancellationException("Packing cancelled.")
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
                size += read
            }
        }
        return size to crc.value
    }

    private fun availableBytesForDocument(uri: Uri): Long? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val stat = Os.fstatvfs(pfd.fileDescriptor)
            if (stat.f_blocks > 0L) stat.f_bavail * stat.f_bsize else null
        }
    }.getOrNull()

    /**
     * Packs selected [groups] into true `STORED` (method 0) `.zip` archives with
     * `.scummvm-meta.ini` and game files placed directly at the ZIP root.
     */
    fun packAll(
        gamesRootTreeUri: Uri,
        outputTreeUri: Uri,
        groups: List<MatchedFolderGroup>,
        skipExisting: Boolean,
        skipJunk: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (ZipPackProgress) -> Unit
    ): ZipPackReport {
        val outputDir = DocumentFile.fromTreeUri(context, outputTreeUri)
            ?: return ZipPackReport(0, 0, false, listOf("Could not open output ZIP folder."))
        if (!outputDir.isDirectory) {
            return ZipPackReport(0, 0, false, listOf("Output location is not a directory."))
        }

        var created = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val existingZips = existingZipNames(outputTreeUri, outputDir).toMutableSet()

        try {
            groups.forEachIndexed { index, group ->
                if (isCancelled()) throw CancellationException("Packing cancelled.")
                val game = group.selectedGame
                val folderUri = group.folderUri
                if (folderUri == null) {
                    errors += "${game.title}: No source folder matched."
                    return@forEachIndexed
                }

                val targetName = zipFilename(game)
                val targetKey = targetName.lowercase()
                if (skipExisting && targetKey in existingZips) {
                    skipped++
                    return@forEachIndexed
                }

                val sourceFiles = try {
                    val isManualTree = runCatching { DocumentsContract.isTreeUri(folderUri) }.getOrDefault(false)
                    if (isManualTree && folderUri != gamesRootTreeUri) {
                        listSourceFiles(folderUri, skipJunk)
                    } else {
                        listSourceFilesInTree(gamesRootTreeUri, folderUri, skipJunk)
                    }
                } catch (e: Exception) {
                    errors += "${game.title}: ${e.message ?: "Could not scan source folder."}"
                    return@forEachIndexed
                }

                if (sourceFiles.isEmpty()) {
                    errors += "${game.title}: Source folder has no files to pack."
                    return@forEachIndexed
                }

                val metaBytes = metaIniBytes(game)
                val gameTotalBytes = metaBytes.size.toLong() + sourceFiles.sumOf { it.sizeBytes }

                var outputFile: DocumentFile? = null
                try {
                    // Replace existing if skipExisting is false.
                    if (!skipExisting && targetKey in existingZips) {
                        outputDir.listFiles()
                            .firstOrNull { it.name.equals(targetName, ignoreCase = true) }
                            ?.delete()
                    }

                    outputFile = outputDir.createFile("application/zip", targetName)
                        ?: error("Could not create $targetName")

                    val actualName = outputFile.name
                    if (actualName == null || !actualName.equals(targetName, ignoreCase = true)) {
                        outputFile.delete()
                        error("Storage provider renamed '$targetName' to '${actualName ?: "<unknown>"}'. Removed to prevent duplicates.")
                    }

                    val available = availableBytesForDocument(outputFile.uri)
                    if (available != null && available < gameTotalBytes + FREE_SPACE_OVERHEAD_BYTES) {
                        outputFile.delete()
                        error("Not enough free space for $targetName.")
                    }

                    val outStream = context.contentResolver.openOutputStream(outputFile.uri, "wt")
                        ?: error("Could not open output stream for $targetName")

                    var writtenSoFar = 0L
                    val buffer = ByteArray(BUFFER_SIZE)

                    ZipOutputStream(BufferedOutputStream(outStream, BUFFER_SIZE)).use { zos ->
                        zos.setMethod(ZipOutputStream.STORED)

                        // Write .scummvm-meta.ini at ZIP root first.
                        val metaCrc = CRC32().apply { update(metaBytes) }.value
                        val metaEntry = ZipEntry(META_ENTRY_NAME).apply {
                            method = ZipEntry.STORED
                            size = metaBytes.size.toLong()
                            compressedSize = metaBytes.size.toLong()
                            crc = metaCrc
                        }
                        zos.putNextEntry(metaEntry)
                        zos.write(metaBytes)
                        zos.closeEntry()
                        writtenSoFar += metaBytes.size

                        // Write every game file with true STORED (method 0).
                        sourceFiles.forEach { fileItem ->
                            if (isCancelled()) throw CancellationException("Packing cancelled.")

                            onProgress(
                                ZipPackProgress(
                                    gameTitle = game.title,
                                    gameIndex = index + 1,
                                    totalGames = groups.size,
                                    currentFile = fileItem.relativePath,
                                    fileBytesWritten = writtenSoFar,
                                    gameTotalBytes = gameTotalBytes,
                                    phaseLabel = "Checksumming"
                                )
                            )
                            val (exactSize, crcValue) = computeSizeAndCrc(fileItem.uri, isCancelled)

                            val entry = ZipEntry(fileItem.relativePath).apply {
                                method = ZipEntry.STORED
                                size = exactSize
                                compressedSize = exactSize
                                crc = crcValue
                            }
                            zos.putNextEntry(entry)

                            val inStream = context.contentResolver.openInputStream(fileItem.uri)
                                ?: error("Could not read ${fileItem.relativePath}")
                            var copied = 0L
                            var lastProgressMs = 0L
                            inStream.use { input ->
                                while (true) {
                                    if (isCancelled()) throw CancellationException("Packing cancelled.")
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    zos.write(buffer, 0, read)
                                    copied += read
                                    writtenSoFar += read
                                    val now = android.os.SystemClock.uptimeMillis()
                                    if (now - lastProgressMs >= 100L) {
                                        lastProgressMs = now
                                        onProgress(
                                            ZipPackProgress(
                                                gameTitle = game.title,
                                                gameIndex = index + 1,
                                                totalGames = groups.size,
                                                currentFile = fileItem.relativePath,
                                                fileBytesWritten = writtenSoFar,
                                                gameTotalBytes = gameTotalBytes,
                                                phaseLabel = "Packing"
                                            )
                                        )
                                    }
                                }
                            }
                            if (copied != exactSize) {
                                error("File size changed while reading ${fileItem.relativePath}")
                            }
                            zos.closeEntry()
                        }
                    }

                    existingZips += targetKey
                    created++
                } catch (e: CancellationException) {
                    runCatching { outputFile?.delete() }
                    throw e
                } catch (e: Exception) {
                    runCatching { outputFile?.delete() }
                    errors += "${game.title}: ${e.message ?: "Pack failed"}"
                }
            }
        } catch (_: CancellationException) {
            return ZipPackReport(created, skipped, cancelled = true, errors = errors)
        }

        return ZipPackReport(created, skipped, cancelled = false, errors = errors)
    }
}
