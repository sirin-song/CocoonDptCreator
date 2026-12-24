package com.cocoon.dptcreator.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import com.cocoon.dptcreator.data.GameEntry
import com.cocoon.dptcreator.zip.MatchedFolderGroup
import com.cocoon.dptcreator.zip.StoredZipPacker
import com.cocoon.dptcreator.zip.ZipPackProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private const val PREF_GAMES_ROOT_URI = "zip_games_root_uri"
private const val PREF_ZIP_OUTPUT_URI = "zip_output_uri"
private const val PREF_SKIP_EXISTING = "zip_skip_existing"
private const val PREF_SKIP_JUNK = "zip_skip_junk"

@Composable
fun ZipCreatorTab(
    games: List<GameEntry>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("cocoon_prefs", Context.MODE_PRIVATE) }

    var gamesRootTree by remember { mutableStateOf(loadSavedTree(context, prefs, PREF_GAMES_ROOT_URI)) }
    var outputZipTree by remember { mutableStateOf(loadSavedTree(context, prefs, PREF_ZIP_OUTPUT_URI)) }
    val gamesRootName = remember(gamesRootTree) {
        gamesRootTree?.let { DocumentFile.fromTreeUri(context, it)?.name }
    }
    val outputZipName = remember(outputZipTree) {
        outputZipTree?.let { DocumentFile.fromTreeUri(context, it)?.name }
    }

    var skipExisting by remember { mutableStateOf(prefs.getBoolean(PREF_SKIP_EXISTING, true)) }
    var skipJunk by remember { mutableStateOf(prefs.getBoolean(PREF_SKIP_JUNK, true)) }
    var manualOverrides by remember { mutableStateOf<Map<String, Uri>>(emptyMap()) }
    var pendingOverrideGameId by remember { mutableStateOf<String?>(null) }

    var groups by remember { mutableStateOf<List<MatchedFolderGroup>>(emptyList()) }
    var selectedGroupKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var conflictDialogGroup by remember { mutableStateOf<MatchedFolderGroup?>(null) }

    var scanning by remember { mutableStateOf(false) }
    var packing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<ZipPackProgress?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var packJob by remember { mutableStateOf<Job?>(null) }
    val cancelFlag = remember { AtomicBoolean(false) }

    // Keep the screen awake while actively packing large archives.
    DisposableEffect(packing) {
        val window = context.findActivity()?.window
        if (packing) {
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    suspend fun runScan(rootUri: Uri, overrides: Map<String, Uri>) {
        scanning = true
        try {
            val matched = withContext(Dispatchers.IO) {
                StoredZipPacker(context).matchGamesToFolders(games, rootUri, overrides)
            }
            val previousChoices = groups.associate { it.key to it.selectedScummvmId }
            val merged = matched.map { g ->
                val prev = previousChoices[g.key]
                if (prev != null && g.candidates.any { it.scummvmId == prev }) {
                    g.copy(selectedScummvmId = prev)
                } else g
            }
            groups = merged
            selectedGroupKeys = merged
                .filter { it.folderUri != null }
                .mapTo(mutableSetOf()) { it.key }
            val matchedCount = merged.count { it.folderUri != null }
            val conflictCount = merged.count { it.hasConflict }
            val unmatchedCount = merged.count { it.folderUri == null }
            statusMessage = "Matched $matchedCount folder(s)" +
                (if (conflictCount > 0) " · $conflictCount shared folder(s) need selection" else "") +
                (if (unmatchedCount > 0) " · $unmatchedCount unmatched" else "") + "."
        } catch (e: Exception) {
            statusMessage = "Scan failed: ${e.message}"
        } finally {
            scanning = false
        }
    }

    val gamesRootPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistTree(context, prefs, PREF_GAMES_ROOT_URI, uri)
            gamesRootTree = uri
            groups = emptyList()
            selectedGroupKeys = emptySet()
            manualOverrides = emptyMap()
            statusMessage = "Games root folder selected. Tap Scan & match games."
        }
    }

    val outputZipPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            persistTree(context, prefs, PREF_ZIP_OUTPUT_URI, uri)
            outputZipTree = uri
            statusMessage = "Output ZIP folder selected."
        }
    }

    val manualFolderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        val gameId = pendingOverrideGameId
        pendingOverrideGameId = null
        if (uri != null && gameId != null) {
            persistTree(context, prefs, null, uri)
            val updated = manualOverrides + (gameId to uri)
            manualOverrides = updated
            val root = gamesRootTree
            if (root != null) {
                scope.launch { runScan(root, updated) }
            }
        }
    }

    val readySelected = groups.filter { it.folderUri != null && it.key in selectedGroupKeys }
    val missingSourcePaths = games.isNotEmpty() && games.all { it.sourcePath.isNullOrBlank() }

    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        Text("STORED (.zip v0) Creator · Experimental", style = MaterialTheme.typography.titleMedium)
        Text(
            "Creates uncompressed method-0 archives with files and .scummvm-meta.ini at the ZIP root.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.height(IntrinsicSize.Min),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { gamesRootPicker.launch(gamesRootTree) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                enabled = !packing && !scanning
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Games root folder", maxLines = 2, textAlign = TextAlign.Center)
            }
            OutlinedButton(
                onClick = { outputZipPicker.launch(outputZipTree) },
                modifier = Modifier.weight(1f).fillMaxHeight(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                enabled = !packing && !scanning
            ) {
                Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Output ZIP folder", maxLines = 2, textAlign = TextAlign.Center)
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            "Games root: ${gamesRootName ?: "Not selected"}  ·  Output: ${outputZipName ?: "Not selected"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        if (missingSourcePaths) {
            Spacer(Modifier.height(6.dp))
            Text(
                "Tip: Re-fetch or re-import scummvm.ini once so game path= entries are saved for auto-matching.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.tertiary
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Switch(
                    checked = skipExisting,
                    onCheckedChange = {
                        skipExisting = it
                        prefs.edit { putBoolean(PREF_SKIP_EXISTING, it) }
                    },
                    enabled = !packing
                )
                Spacer(Modifier.width(6.dp))
                Text("Skip existing", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                Switch(
                    checked = skipJunk,
                    onCheckedChange = {
                        skipJunk = it
                        prefs.edit { putBoolean(PREF_SKIP_JUNK, it) }
                    },
                    enabled = !packing
                )
                Spacer(Modifier.width(6.dp))
                Text("Skip OS junk", style = MaterialTheme.typography.bodySmall)
            }
        }

        Spacer(Modifier.height(6.dp))
        OutlinedButton(
            onClick = {
                val root = gamesRootTree
                if (root != null) scope.launch { runScan(root, manualOverrides) }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = gamesRootTree != null && games.isNotEmpty() && !packing && !scanning
        ) {
            if (scanning) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            else Icon(Icons.Default.Search, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(if (scanning) "Scanning…" else "Scan & match games (${games.size})")
        }

        if (groups.isNotEmpty()) {
            val matchedKeys = groups.filter { it.folderUri != null }.map { it.key }.toSet()
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = { selectedGroupKeys = matchedKeys },
                    enabled = !packing && matchedKeys.isNotEmpty()
                ) { Text("Select all matched") }
                TextButton(
                    onClick = { selectedGroupKeys = emptySet() },
                    enabled = !packing && selectedGroupKeys.isNotEmpty()
                ) { Text("Select none") }
            }
        }

        Spacer(Modifier.height(4.dp))
        if (groups.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    when {
                        games.isEmpty() -> "Import or fetch scummvm.ini on the DPT Tags tab first."
                        gamesRootTree == null -> "Select your Games root folder and Output ZIP folder to match games."
                        else -> "Tap Scan & match games to map scummvm.ini entries to folders."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(groups, key = { it.key }) { group ->
                    val game = group.selectedGame
                    val matched = group.folderUri != null
                    Card {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = matched && !packing) {
                                    selectedGroupKeys = if (group.key in selectedGroupKeys) {
                                        selectedGroupKeys - group.key
                                    } else {
                                        selectedGroupKeys + group.key
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = matched && group.key in selectedGroupKeys,
                                onCheckedChange = { checked ->
                                    selectedGroupKeys = if (checked) selectedGroupKeys + group.key
                                    else selectedGroupKeys - group.key
                                },
                                enabled = matched && !packing
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    if (matched) StoredZipPacker.zipFilename(game) else game.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    if (matched) {
                                        "Folder: ${group.folderName ?: "?"} · ID: ${game.scummvmId}"
                                    } else {
                                        "Unmatched (${group.folderName ?: game.sourcePath ?: "no path"}) · ID: ${game.scummvmId}"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (matched) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
                                )
                                if (group.hasConflict) {
                                    Spacer(Modifier.height(4.dp))
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.clickable(enabled = !packing) {
                                            conflictDialogGroup = group
                                        }
                                    ) {
                                        Icon(
                                            Icons.Default.WarningAmber,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.tertiary
                                        )
                                        Spacer(Modifier.width(4.dp))
                                        Text(
                                            "${group.candidates.size} entries share this folder — tap to choose",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary
                                        )
                                    }
                                }
                            }
                            if (!matched) {
                                TextButton(
                                    onClick = {
                                        pendingOverrideGameId = game.scummvmId
                                        manualFolderPicker.launch(gamesRootTree)
                                    },
                                    enabled = !packing
                                ) { Text("Pick") }
                            }
                        }
                    }
                }
            }
        }

        progress?.let { p ->
            Spacer(Modifier.height(8.dp))
            val fraction = if (p.gameTotalBytes > 0L) {
                (p.fileBytesWritten.toFloat() / p.gameTotalBytes.toFloat()).coerceIn(0f, 1f)
            } else 0f
            Text(
                "${p.phaseLabel} (${p.gameIndex}/${p.totalGames}): ${p.gameTitle}",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${p.currentFile} · ${formatMb(p.fileBytesWritten)} / ${formatMb(p.gameTotalBytes)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(Modifier.height(8.dp))
        if (packing) {
            OutlinedButton(
                onClick = {
                    cancelFlag.set(true)
                    packJob?.cancel()
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.Close, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Cancel packing")
            }
        } else {
            Button(
                onClick = {
                    val root = gamesRootTree ?: return@Button
                    val out = outputZipTree ?: return@Button
                    cancelFlag.set(false)
                    packing = true
                    progress = null
                    statusMessage = null
                    packJob = scope.launch {
                        val report = withContext(Dispatchers.IO) {
                            StoredZipPacker(context).packAll(
                                gamesRootTreeUri = root,
                                outputTreeUri = out,
                                groups = readySelected,
                                skipExisting = skipExisting,
                                skipJunk = skipJunk,
                                isCancelled = { cancelFlag.get() },
                                onProgress = { p -> scope.launch { progress = p } }
                            )
                        }
                        packing = false
                        progress = null
                        packJob = null
                        statusMessage = buildString {
                            if (report.cancelled) append("Packing cancelled. ")
                            append("Created ${report.created}; skipped ${report.skipped} existing.")
                            if (report.errors.isNotEmpty()) {
                                append("\n")
                                append(report.errors.joinToString("\n"))
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = gamesRootTree != null && outputZipTree != null && readySelected.isNotEmpty() && !scanning
            ) {
                Icon(Icons.Default.Archive, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Pack ${readySelected.size} game(s) to STORED .zip")
            }
        }

        statusMessage?.let {
            Spacer(Modifier.height(8.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
    }

    conflictDialogGroup?.let { group ->
        var chosenId by remember(group.key) { mutableStateOf(group.selectedScummvmId) }
        AlertDialog(
            onDismissRequest = { conflictDialogGroup = null },
            title = { Text("Choose single entry for ${group.folderName ?: "folder"}") },
            text = {
                Column {
                    Text(
                        "Multiple scummvm.ini entries point to this folder. Pick which one to write into the .zip filename and .scummvm-meta.ini:",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Spacer(Modifier.height(8.dp))
                    LazyColumn(Modifier.heightIn(max = 280.dp)) {
                        items(group.candidates, key = { it.scummvmId }) { candidate ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { chosenId = candidate.scummvmId }
                                    .padding(vertical = 6.dp)
                            ) {
                                RadioButton(
                                    selected = chosenId == candidate.scummvmId,
                                    onClick = { chosenId = candidate.scummvmId }
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(candidate.title, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        candidate.scummvmId + (candidate.gameId?.let { " · gameid=$it" } ?: ""),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        groups = groups.map {
                            if (it.key == group.key) it.copy(selectedScummvmId = chosenId) else it
                        }
                        conflictDialogGroup = null
                    }
                ) { Text("Use selected") }
            },
            dismissButton = {
                TextButton(onClick = { conflictDialogGroup = null }) { Text("Cancel") }
            }
        )
    }
}

private fun formatMb(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}

private fun persistTree(
    context: Context,
    prefs: android.content.SharedPreferences,
    prefKey: String?,
    uri: Uri
) {
    runCatching {
        context.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
    }
    if (prefKey != null) {
        prefs.edit { putString(prefKey, uri.toString()) }
    }
}

private fun loadSavedTree(
    context: Context,
    prefs: android.content.SharedPreferences,
    prefKey: String
): Uri? {
    val raw = prefs.getString(prefKey, null) ?: return null
    val uri = runCatching { raw.toUri() }.getOrNull() ?: return null
    val hasPerm = context.contentResolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission && it.isWritePermission
    }
    val exists = hasPerm && runCatching {
        DocumentFile.fromTreeUri(context, uri)?.isDirectory == true
    }.getOrDefault(false)
    if (!exists) {
        prefs.edit { remove(prefKey) }
        return null
    }
    return uri
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
