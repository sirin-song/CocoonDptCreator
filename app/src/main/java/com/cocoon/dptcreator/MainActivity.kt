package com.cocoon.dptcreator

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.room.withTransaction
import com.cocoon.dptcreator.data.AppDatabase
import com.cocoon.dptcreator.data.GameEntry
import com.cocoon.dptcreator.importer.GameListImporter
import com.cocoon.dptcreator.storage.CocoonExporter
import com.cocoon.dptcreator.storage.ExistingDptReport
import com.cocoon.dptcreator.storage.OrphanDptFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = Room.databaseBuilder(applicationContext, AppDatabase::class.java, "cocoon-games.db").build()
        setContent { CocoonApp(db) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CocoonApp(db: AppDatabase) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val games by db.gameDao().observeAll().collectAsState(initial = emptyList())
    var selectedTree by remember { mutableStateOf<Uri?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var importPreview by remember { mutableStateOf<List<GameEntry>>(emptyList()) }
    var selectedImportIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var syncMode by remember { mutableStateOf(false) }
    var orphanDptFiles by remember { mutableStateOf<List<OrphanDptFile>>(emptyList()) }
    var syncAddCount by remember { mutableIntStateOf(0) }
    var syncUpdateCount by remember { mutableIntStateOf(0) }
    var syncRemoveCount by remember { mutableIntStateOf(0) }
    var existingReport by remember { mutableStateOf<ExistingDptReport?>(null) }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            selectedTree = uri
            existingReport = null
            message = "Cocoon folder selected."
        }
    }

    val importPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            scope.launch {
                busy = true
                try {
                    val isIni = withContext(Dispatchers.IO) {
                        GameListImporter.isScummVmIni(context.contentResolver, uri)
                    }
                    val imported = withContext(Dispatchers.IO) { GameListImporter.read(context.contentResolver, uri) }
                    importPreview = imported
                    syncMode = isIni
                    selectedImportIds = imported.filter { candidate ->
                        games.none { it.scummvmId.equals(candidate.scummvmId, ignoreCase = true) }
                    }.map { it.scummvmId }.toSet()
                    if (isIni) {
                        val incoming = imported.associateBy { it.scummvmId.lowercase() }
                        val current = games.associateBy { it.scummvmId.lowercase() }
                        syncAddCount = incoming.keys.count { it !in current }
                        syncUpdateCount = incoming.keys.count { key -> key in current && current[key]?.title != incoming[key]?.title }
                        syncRemoveCount = current.keys.count { it !in incoming }
                        orphanDptFiles = selectedTree?.let { tree ->
                            withContext(Dispatchers.IO) {
                                CocoonExporter(context).findOrphanedDptFiles(tree, imported.map { it.scummvmId }.toSet())
                            }
                        } ?: emptyList()
                        message = "ScummVM INI loaded. Review the synchronization plan."
                    } else {
                        message = "Review the ${imported.size} entries found in the selected file."
                    }
                    existingReport = null
                } catch (e: Exception) {
                    message = "Import failed: ${e.message}"
                } finally { busy = false }
            }
        }
    }

    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = androidx.compose.ui.graphics.Color(0xFFB9A2FF),
            secondary = androidx.compose.ui.graphics.Color(0xFF8DD8C0)
        )
    ) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Gamepad, contentDescription = null)
                            Spacer(Modifier.width(10.dp))
                            Text("Cocoon DPT Creator", fontWeight = FontWeight.Bold)
                        }
                    }
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                Text("${games.size} games in library", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { importPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f),
                        enabled = !busy
                    ) {
                        Icon(Icons.Default.FileUpload, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Import list")
                    }
                    OutlinedButton(
                        onClick = { folderPicker.launch(selectedTree) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Cocoon folder")
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    selectedTree?.let { "Export destination selected" } ?: "Select Cocoon's ScummVM directory to enable export.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = {
                        val tree = selectedTree
                        if (tree == null) message = "Select Cocoon's ScummVM directory first."
                        else scope.launch {
                            busy = true
                            try {
                                existingReport = withContext(Dispatchers.IO) {
                                    CocoonExporter(context).inspect(tree, games)
                                }
                                val report = existingReport!!
                                message = "Folder scan complete: ${report.totalDptFiles} .dpt files found; " +
                                    "${report.matchingFiles.size} match this library and ${report.missingFiles.size} are missing."
                            } catch (e: Exception) {
                                message = "Folder scan failed: ${e.message}"
                            } finally { busy = false }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = selectedTree != null && !busy
                ) {
                    Icon(Icons.Default.Search, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Check existing DPT files")
                }
                existingReport?.let { report ->
                    Text(
                        "Found ${report.totalDptFiles} DPT files · ${report.matchingFiles.size} already present · ${report.missingFiles.size} to create",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (report.matchingFiles.isNotEmpty()) {
                        Text("Already present: ${report.matchingFiles.take(5).joinToString()}", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (games.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text("No games yet. Import your ScummVM scummvm.ini to synchronize the library.")
                    }
                } else {
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(games, key = { it.scummvmId }) { game ->
                            GameRow(game = game)
                        }
                    }
                }
                Button(
                    onClick = {
                        val tree = selectedTree
                        if (tree == null) message = "Select Cocoon's ScummVM directory first."
                        else scope.launch {
                            busy = true
                            val report = withContext(Dispatchers.IO) {
                                CocoonExporter(context).export(tree, games)
                            }
                            message = "Created ${report.created}; skipped ${report.skipped} existing files." +
                                if (report.errors.isNotEmpty()) "\n" + report.errors.joinToString("\n") else ""
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = selectedTree != null && games.any { it.enabled } && !busy
                ) {
                    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Default.Save, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (busy) "Working…" else "Generate & export DPT files")
                }
                message?.let {
                    Spacer(Modifier.height(10.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (importPreview.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { importPreview = emptyList(); syncMode = false },
                title = { Text(if (syncMode) "Synchronize from ScummVM INI" else "Review imported games (${importPreview.size})") },
                text = {
                    Column {
                        if (syncMode) {
                            Text("The INI is the source of truth. The app library will become an exact mirror of its game entries.", style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(10.dp))
                            Text("Games in INI: ${importPreview.size}")
                            Text("New entries: $syncAddCount")
                            Text("Titles to update: $syncUpdateCount")
                            Text("Entries to remove: $syncRemoveCount")
                            Text("Obsolete DPT files to delete: ${orphanDptFiles.size}")
                            Spacer(Modifier.height(8.dp))
                            Text("DPT cleanup only removes readable .dpt files containing a [scummvm_id] target that is absent from this INI. Unrecognized or unreadable files are preserved.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (selectedTree == null) {
                                Text("No Cocoon folder selected: database will sync, but DPT files cannot be cleaned up.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        } else {
                            Text("The section name from scummvm.ini is used as the ScummVM target. Existing library entries are unchecked by default.", style = MaterialTheme.typography.bodySmall)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { selectedImportIds = importPreview.map { it.scummvmId }.toSet() }) { Text("Select all") }
                                TextButton(onClick = { selectedImportIds = emptySet() }) { Text("Select none") }
                            }
                            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                                items(importPreview, key = { it.scummvmId }) { item ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(
                                            checked = item.scummvmId in selectedImportIds,
                                            onCheckedChange = { checked ->
                                                selectedImportIds = if (checked) selectedImportIds + item.scummvmId
                                                else selectedImportIds - item.scummvmId
                                            }
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(item.title, style = MaterialTheme.typography.bodyMedium)
                                            Text(item.scummvmId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                            if (games.any { it.scummvmId.equals(item.scummvmId, ignoreCase = true) }) {
                                                Text("Already in library", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        scope.launch {
                            busy = true
                            try {
                                if (syncMode) {
                                    db.withTransaction {
                                        db.gameDao().clearAll()
                                        db.gameDao().replaceAll(importPreview)
                                    }
                                    val cleanup = withContext(Dispatchers.IO) {
                                        CocoonExporter(context).deleteOrphanedDptFiles(orphanDptFiles)
                                    }
                                    message = "Sync complete: ${importPreview.size} games in library; removed ${syncRemoveCount}; deleted ${cleanup.deleted} obsolete DPT files." +
                                        if (cleanup.errors.isNotEmpty()) " Cleanup errors: ${cleanup.errors.joinToString()}" else ""
                                } else {
                                    val selected = importPreview.filter { it.scummvmId in selectedImportIds }
                                    db.gameDao().insertIfAbsent(selected)
                                    message = "Added ${selected.count { candidate -> games.none { it.scummvmId.equals(candidate.scummvmId, true) } }} new entries. Existing IDs were kept."
                                }
                                importPreview = emptyList()
                                syncMode = false
                            } catch (e: Exception) {
                                message = "Import failed: ${e.message}"
                            } finally { busy = false }
                        }
                    }, enabled = !busy && (syncMode || selectedImportIds.isNotEmpty())) {
                        Text(if (syncMode) "Apply synchronization" else "Import selected (${selectedImportIds.size})")
                    }
                },
                dismissButton = { TextButton(onClick = { importPreview = emptyList(); syncMode = false }) { Text("Cancel") } }
            )
        }
    }
}

@Composable
private fun GameRow(game: GameEntry) {
    Card {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(game.title, fontWeight = FontWeight.SemiBold)
            Text(game.scummvmId, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
