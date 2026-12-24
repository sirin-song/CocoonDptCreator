package com.cocoon.dptcreator

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Gamepad
import androidx.compose.material.icons.filled.LocalCafe
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import androidx.room.Room
import androidx.room.withTransaction
import com.cocoon.dptcreator.data.AppDatabase
import com.cocoon.dptcreator.data.GameEntry
import com.cocoon.dptcreator.importer.GameListImporter
import com.cocoon.dptcreator.importer.ScummVmServerClient
import com.cocoon.dptcreator.importer.ServerEntry
import com.cocoon.dptcreator.importer.ServerFetchOutcome
import com.cocoon.dptcreator.storage.CocoonExporter
import com.cocoon.dptcreator.storage.ExistingDptReport
import com.cocoon.dptcreator.storage.OrphanDptFile
import com.cocoon.dptcreator.ui.ZipCreatorTab
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val db = Room.databaseBuilder(applicationContext, AppDatabase::class.java, "cocoon-games.db")
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .build()
        setContent { CocoonApp(db) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CocoonApp(db: AppDatabase) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val games by db.gameDao().observeAll().collectAsState(initial = emptyList())
    val prefs = remember(context) { context.getSharedPreferences("cocoon_prefs", Context.MODE_PRIVATE) }
    var selectedTree by remember { mutableStateOf(loadSavedTreeUri(context, prefs)) }
    val selectedFolderName = remember(selectedTree) {
        selectedTree?.let { DocumentFile.fromTreeUri(context, it)?.name }
    }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var showHelpDialog by remember { mutableStateOf(false) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var experimentalZipEnabled by remember {
        mutableStateOf(prefs.getBoolean(PREF_EXPERIMENTAL_ZIP, false))
    }
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    var importPreview by remember { mutableStateOf<List<GameEntry>>(emptyList()) }
    var selectedImportIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var syncMode by remember { mutableStateOf(false) }
    var orphanDptFiles by remember { mutableStateOf<List<OrphanDptFile>>(emptyList()) }
    var syncAddCount by remember { mutableIntStateOf(0) }
    var syncUpdateCount by remember { mutableIntStateOf(0) }
    var syncRemoveCount by remember { mutableIntStateOf(0) }
    var existingReport by remember { mutableStateOf<ExistingDptReport?>(null) }
    var showCleanupConfirm by remember { mutableStateOf(false) }

    var showServerDialog by remember { mutableStateOf(false) }
    var serverAddress by remember {
        mutableStateOf(prefs.getString("scummvm_server_url", ScummVmServerClient.DEFAULT_ADDRESS) ?: ScummVmServerClient.DEFAULT_ADDRESS)
    }
    var serverBusy by remember { mutableStateOf(false) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var serverBrowsePath by remember { mutableStateOf<String?>(null) }
    var serverEntries by remember { mutableStateOf<List<ServerEntry>>(emptyList()) }

    suspend fun prepareImportPreview(imported: List<GameEntry>, isIni: Boolean, readyMessage: String) {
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
        }
        message = readyMessage
        existingReport = null
    }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            prefs.edit { putString(PREF_FOLDER_URI, uri.toString()) }
            selectedTree = uri
            existingReport = null
            val folderLabel = DocumentFile.fromTreeUri(context, uri)?.name
            message = folderLabel?.let { "Cocoon ScummVM folder selected: $it" }
                ?: "Cocoon ScummVM folder selected."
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
                    prepareImportPreview(
                        imported = imported,
                        isIni = isIni,
                        readyMessage = if (isIni) "ScummVM INI loaded. Review the synchronization plan."
                        else "Review the ${imported.size} entries found in the selected file."
                    )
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
                Column {
                    TopAppBar(
                        title = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Gamepad, contentDescription = null, modifier = Modifier.size(22.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "Cocoon DPT Creator",
                                    fontWeight = FontWeight.Bold,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        },
                        actions = {
                            IconButton(
                                onClick = {
                                    runCatching { uriHandler.openUri(KOFI_URL) }
                                        .onFailure { message = "Open $KOFI_URL in a browser to support." }
                                }
                            ) {
                                Icon(
                                    Icons.Default.LocalCafe,
                                    contentDescription = "Support on Ko-fi",
                                    modifier = Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.secondary
                                )
                            }
                            IconButton(onClick = { showHelpDialog = true }) {
                                Icon(
                                    Icons.AutoMirrored.Filled.HelpOutline,
                                    contentDescription = "Help",
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                            IconButton(onClick = { showSettingsDialog = true }) {
                                Icon(
                                    Icons.Default.Settings,
                                    contentDescription = "Settings",
                                    modifier = Modifier.size(21.dp)
                                )
                            }
                        }
                    )
                    if (experimentalZipEnabled) {
                        PrimaryTabRow(selectedTabIndex = selectedTabIndex) {
                            Tab(
                                selected = selectedTabIndex == 0,
                                onClick = { selectedTabIndex = 0 },
                                text = { Text("DPT Tags") }
                            )
                            Tab(
                                selected = selectedTabIndex == 1,
                                onClick = { selectedTabIndex = 1 },
                                text = { Text("ZIP Creator") }
                            )
                        }
                    }
                }
            },
        ) { padding ->
            if (!experimentalZipEnabled || selectedTabIndex == 0) {
                Column(Modifier.fillMaxSize().padding(padding).padding(16.dp)) {
                Text("${games.size} games in library", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { importPicker.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        enabled = selectedTree != null && !busy
                    ) {
                        Icon(Icons.Default.FileUpload, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text("Import list")
                    }
                    OutlinedButton(
                        onClick = { folderPicker.launch(selectedTree) },
                        modifier = Modifier.weight(1.3f).fillMaxHeight(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        enabled = !busy
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = null)
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Cocoon ScummVM folder",
                            maxLines = 2,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        serverError = null
                        serverBrowsePath = null
                        serverEntries = emptyList()
                        showServerDialog = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = selectedTree != null && !busy
                ) {
                    Icon(Icons.Default.CloudDownload, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Fetch scummvm.ini from ScummVM server")
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    if (selectedTree != null) {
                        "Selected folder: ${selectedFolderName ?: "Cocoon ScummVM folder"}"
                    } else {
                        "Select Cocoon's ScummVM folder first to unlock import, sync, and export."
                    },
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
                                    "${report.matchingFiles.size} match this library, ${report.missingFiles.size} missing, " +
                                    "and ${report.obsoleteFiles.size} obsolete."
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
                        "Found ${report.totalDptFiles} DPT files · ${report.matchingFiles.size} present · ${report.missingFiles.size} missing · ${report.obsoleteFiles.size} obsolete",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (report.matchingFiles.isNotEmpty()) {
                        Text("Already present: ${report.matchingFiles.take(5).joinToString()}", style = MaterialTheme.typography.bodySmall)
                    }
                    if (report.obsoleteFiles.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = { showCleanupConfirm = true },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy
                        ) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Remove ${report.obsoleteFiles.size} obsolete DPT files")
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (games.isEmpty()) {
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(
                            if (selectedTree == null) {
                                "Select Cocoon ScummVM folder first, then import or fetch scummvm.ini."
                            } else {
                                "No games yet. Import or fetch your ScummVM scummvm.ini to synchronize the library."
                            },
                            textAlign = TextAlign.Center
                        )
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
            } else {
                ZipCreatorTab(
                    games = games,
                    modifier = Modifier.padding(padding)
                )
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
                            if (orphanDptFiles.isNotEmpty()) {
                                Text(
                                    "To delete: ${orphanDptFiles.take(5).joinToString { it.name }}" +
                                        if (orphanDptFiles.size > 5) " (+${orphanDptFiles.size - 5} more)" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Text("DPT cleanup only removes readable .dpt files containing a [scummvm_id] target that is absent from this INI. Unrecognized or unreadable files are preserved.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (selectedTree == null) {
                                Text("No Cocoon ScummVM folder selected: database will sync, but DPT files cannot be cleaned up.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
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
                                    val validIds = importPreview.map { it.scummvmId }.toSet()
                                    db.withTransaction {
                                        db.gameDao().clearAll()
                                        db.gameDao().replaceAll(importPreview)
                                    }
                                    val toDelete = selectedTree?.let { tree ->
                                        withContext(Dispatchers.IO) {
                                            CocoonExporter(context).findOrphanedDptFiles(tree, validIds)
                                        }
                                    } ?: orphanDptFiles
                                    val cleanup = withContext(Dispatchers.IO) {
                                        CocoonExporter(context).deleteOrphanedDptFiles(toDelete)
                                    }
                                    existingReport = null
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

        if (showServerDialog) {
            fun openServerPath(targetPath: String) {
                scope.launch {
                    serverBusy = true
                    serverError = null
                    try {
                        val baseUrl = ScummVmServerClient.normalizeBaseUrl(serverAddress)
                        prefs.edit { putString("scummvm_server_url", baseUrl) }
                        serverAddress = baseUrl
                        val entries = withContext(Dispatchers.IO) {
                            ScummVmServerClient.listDirectory(baseUrl, targetPath)
                        }
                        serverBrowsePath = targetPath
                        serverEntries = entries
                    } catch (e: Exception) {
                        serverError = e.message ?: "Failed to list directory."
                    } finally {
                        serverBusy = false
                    }
                }
            }

            fun downloadServerIni(remotePath: String) {
                scope.launch {
                    serverBusy = true
                    serverError = null
                    try {
                        val baseUrl = ScummVmServerClient.normalizeBaseUrl(serverAddress)
                        prefs.edit { putString("scummvm_server_url", baseUrl) }
                        serverAddress = baseUrl
                        val bytes = withContext(Dispatchers.IO) {
                            ScummVmServerClient.downloadFile(baseUrl, remotePath)
                        }
                        val imported = withContext(Dispatchers.IO) {
                            GameListImporter.readIniBytes(bytes)
                        }
                        showServerDialog = false
                        prepareImportPreview(
                            imported = imported,
                            isIni = true,
                            readyMessage = "ScummVM INI fetched from $remotePath. Review the synchronization plan."
                        )
                    } catch (e: Exception) {
                        serverError = e.message ?: "Failed to download scummvm.ini."
                    } finally {
                        serverBusy = false
                    }
                }
            }

            AlertDialog(
                onDismissRequest = { if (!serverBusy) showServerDialog = false },
                title = { Text("Fetch scummvm.ini from server") },
                text = {
                    Column {
                        Text(
                            "In ScummVM go to Options → LAN → Run server (port 12345).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = serverAddress,
                            onValueChange = { serverAddress = it },
                            label = { Text("Server address") },
                            placeholder = { Text(ScummVmServerClient.DEFAULT_ADDRESS) },
                            singleLine = true,
                            enabled = !serverBusy,
                            modifier = Modifier.fillMaxWidth()
                        )
                        serverError?.let { err ->
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "$err\nIf ScummVM is on this device, keep it open in split-screen or check the LAN IP.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        serverBrowsePath?.let { path ->
                            Spacer(Modifier.height(10.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    "Folder: $path",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                if (path != "/") {
                                    TextButton(
                                        onClick = { openServerPath(ScummVmServerClient.parentPath(path)) },
                                        enabled = !serverBusy
                                    ) {
                                        Icon(Icons.Default.ArrowUpward, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Up")
                                    }
                                }
                            }
                            LazyColumn(Modifier.heightIn(max = 220.dp)) {
                                items(serverEntries, key = { it.path }) { entry ->
                                    val selectable = entry.isDirectory || entry.name.endsWith(".ini", ignoreCase = true)
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable(enabled = !serverBusy && selectable) {
                                                if (entry.isDirectory) openServerPath(entry.path)
                                                else downloadServerIni(entry.path)
                                            }
                                            .padding(vertical = 8.dp, horizontal = 4.dp)
                                    ) {
                                        Icon(
                                            if (entry.isDirectory) Icons.Default.Folder else Icons.Default.Description,
                                            contentDescription = null,
                                            tint = if (entry.name.equals("scummvm.ini", ignoreCase = true))
                                                MaterialTheme.colorScheme.secondary
                                            else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            entry.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = if (selectable) MaterialTheme.colorScheme.onSurface
                                            else MaterialTheme.colorScheme.onSurfaceVariant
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
                            scope.launch {
                                serverBusy = true
                                serverError = null
                                try {
                                    val baseUrl = ScummVmServerClient.normalizeBaseUrl(serverAddress)
                                    prefs.edit { putString("scummvm_server_url", baseUrl) }
                                    serverAddress = baseUrl
                                    when (val outcome = withContext(Dispatchers.IO) {
                                        ScummVmServerClient.fetchScummVmIniAuto(baseUrl)
                                    }) {
                                        is ServerFetchOutcome.Found -> {
                                            val imported = withContext(Dispatchers.IO) {
                                                GameListImporter.readIniBytes(outcome.bytes)
                                            }
                                            showServerDialog = false
                                            prepareImportPreview(
                                                imported = imported,
                                                isIni = true,
                                                readyMessage = "ScummVM INI fetched from ${outcome.remotePath}. Review the synchronization plan."
                                            )
                                        }
                                        is ServerFetchOutcome.Browse -> {
                                            serverBrowsePath = outcome.currentPath
                                            serverEntries = outcome.entries
                                            serverError = "scummvm.ini was not directly in ${outcome.currentPath}. Browse to it below."
                                        }
                                    }
                                } catch (e: Exception) {
                                    serverError = e.message ?: "Could not connect to ScummVM server."
                                } finally {
                                    serverBusy = false
                                }
                            }
                        },
                        enabled = !serverBusy && serverAddress.isNotBlank()
                    ) {
                        if (serverBusy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(6.dp))
                        }
                        Text(if (serverBusy) "Connecting…" else "Fetch INI")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { showServerDialog = false },
                        enabled = !serverBusy
                    ) { Text("Cancel") }
                }
            )
        }

        if (showCleanupConfirm) {
            val obsolete = existingReport?.obsoleteFiles.orEmpty()
            AlertDialog(
                onDismissRequest = { if (!busy) showCleanupConfirm = false },
                title = { Text("Remove obsolete DPT files (${obsolete.size})") },
                text = {
                    Column {
                        Text(
                            "These app-generated .dpt files reference ScummVM IDs not in your current library:",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(8.dp))
                        LazyColumn(Modifier.heightIn(max = 220.dp)) {
                            items(obsolete, key = { it.uri.toString() }) { file ->
                                Text("${file.name} (${file.targetId})", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                try {
                                    val cleanup = withContext(Dispatchers.IO) {
                                        CocoonExporter(context).deleteOrphanedDptFiles(obsolete)
                                    }
                                    showCleanupConfirm = false
                                    existingReport = selectedTree?.let { tree ->
                                        withContext(Dispatchers.IO) {
                                            CocoonExporter(context).inspect(tree, games)
                                        }
                                    }
                                    message = "Deleted ${cleanup.deleted} obsolete DPT files." +
                                        if (cleanup.errors.isNotEmpty()) " Errors: ${cleanup.errors.joinToString()}" else ""
                                } catch (e: Exception) {
                                    message = "Cleanup failed: ${e.message}"
                                } finally { busy = false }
                            }
                        },
                        enabled = !busy && obsolete.isNotEmpty()
                    ) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = { showCleanupConfirm = false }, enabled = !busy) { Text("Cancel") }
                }
            )
        }

        if (showHelpDialog) {
            HelpDialog(
                onDismiss = { showHelpDialog = false },
                onOpenKofi = {
                    runCatching { uriHandler.openUri(KOFI_URL) }
                        .onFailure { message = "Open $KOFI_URL in a browser to support." }
                }
            )
        }

        if (showSettingsDialog) {
            SettingsDialog(
                experimentalZipEnabled = experimentalZipEnabled,
                onToggleExperimentalZip = { enabled ->
                    experimentalZipEnabled = enabled
                    prefs.edit { putBoolean(PREF_EXPERIMENTAL_ZIP, enabled) }
                    if (!enabled) selectedTabIndex = 0
                },
                serverAddress = serverAddress,
                onServerAddressChange = { newAddr ->
                    serverAddress = newAddr
                    prefs.edit { putString("scummvm_server_url", newAddr) }
                },
                onDismiss = { showSettingsDialog = false }
            )
        }
    }
}

private const val PREF_FOLDER_URI = "cocoon_folder_uri"
private const val PREF_EXPERIMENTAL_ZIP = "experimental_zip_creator"
private const val KOFI_URL = "https://ko-fi.com/funabuta"

@Composable
private fun SettingsDialog(
    experimentalZipEnabled: Boolean,
    onToggleExperimentalZip: (Boolean) -> Unit,
    serverAddress: String,
    onServerAddressChange: (String) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Settings") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Experimental features", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Show the ZIP Creator tab for uncompressed (STORED / v0) .zip archives with .scummvm-meta.ini.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = experimentalZipEnabled,
                        onCheckedChange = onToggleExperimentalZip
                    )
                }
                HorizontalDivider()
                OutlinedTextField(
                    value = serverAddress,
                    onValueChange = onServerAddressChange,
                    label = { Text("Default ScummVM server") },
                    placeholder = { Text(ScummVmServerClient.DEFAULT_ADDRESS) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )
}

@Composable
private fun HelpDialog(
    onDismiss: () -> Unit,
    onOpenKofi: () -> Unit
) {
    val context = LocalContext.current
    val helpLines = remember(context) {
        runCatching {
            context.resources.openRawResource(R.raw.help).bufferedReader(Charsets.UTF_8).use { it.readLines() }
        }.getOrElse { listOf("Help content could not be loaded.") }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Cocoon DPT Creator Help") },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                helpLines.forEach { rawLine ->
                    val line = rawLine.trimEnd()
                    when {
                        line.startsWith("## ") -> {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                line.removePrefix("## "),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        line.startsWith("- ") -> {
                            Row(modifier = Modifier.fillMaxWidth()) {
                                Text("• ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                                Text(
                                    line.removePrefix("- "),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        line.isEmpty() -> Spacer(Modifier.height(2.dp))
                        else -> {
                            Text(line, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
        dismissButton = {
            TextButton(onClick = onOpenKofi) {
                Icon(
                    Icons.Default.LocalCafe,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.secondary
                )
                Spacer(Modifier.width(6.dp))
                Text("Support on Ko-fi", color = MaterialTheme.colorScheme.secondary)
            }
        }
    )
}

private fun loadSavedTreeUri(context: Context, prefs: SharedPreferences): Uri? {
    val raw = prefs.getString(PREF_FOLDER_URI, null) ?: return null
    val uri = runCatching { raw.toUri() }.getOrNull() ?: return null
    val hasPermission = context.contentResolver.persistedUriPermissions.any {
        it.uri == uri && it.isReadPermission && it.isWritePermission
    }
    val exists = hasPermission && runCatching {
        DocumentFile.fromTreeUri(context, uri)?.isDirectory == true
    }.getOrDefault(false)
    if (!exists) {
        prefs.edit { remove(PREF_FOLDER_URI) }
        return null
    }
    return uri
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
