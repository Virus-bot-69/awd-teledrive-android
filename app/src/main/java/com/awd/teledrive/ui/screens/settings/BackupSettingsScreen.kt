package com.awd.teledrive.ui.screens.settings

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.awd.teledrive.R
import com.awd.teledrive.data.worker.BackupFolderInfo
import com.awd.teledrive.data.worker.TeleDriveWorkerManager
import com.awd.teledrive.ui.theme.TeledriveTheme
import java.io.File
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupSettingsScreen(
    onBack: () -> Unit,
    viewModel: BackupViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val selectedFolders by viewModel.backupFolders.collectAsState()
    val availableFolders by viewModel.availableFolders.collectAsState()
    val isScanningFolders by viewModel.isScanningFolders.collectAsState()
    val directoriesScanned by viewModel.directoriesScanned.collectAsState()
    val scanLimitReached by viewModel.scanLimitReached.collectAsState()
    val scanFailed by viewModel.scanFailed.collectAsState()
    var hasStorageAccess by remember { mutableStateOf(viewModel.hasStorageAccess()) }
    val workInfoList by viewModel.backupWorkInfo.collectAsState(initial = emptyList())
    val latestManualWorkInfo = workInfoList
        .mapNotNull { info ->
            val requestedAt = info.tags.asSequence()
                .filter { it.startsWith(TeleDriveWorkerManager.MANUAL_BACKUP_TAG_PREFIX) }
                .mapNotNull { it.substringAfter(TeleDriveWorkerManager.MANUAL_BACKUP_TAG_PREFIX).toLongOrNull() }
                .maxOrNull()
            requestedAt?.let { it to info }
        }
        .maxByOrNull { it.first }
        ?.second
    val activeWorkInfo = workInfoList.firstOrNull { it.state == androidx.work.WorkInfo.State.RUNNING }
        ?: latestManualWorkInfo
        ?: workInfoList.firstOrNull {
            it.tags.contains("automatic_media_backup") && it.state == androidx.work.WorkInfo.State.ENQUEUED
        }

    val noFoldersMsg = stringResource(R.string.no_backup_folders)
    val accessRequiredMsg = stringResource(R.string.backup_storage_access_required)

    val settingsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        hasStorageAccess = viewModel.hasStorageAccess()
        viewModel.refreshBackupFolders()
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let { selectedUri ->
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    selectedUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val path = filePathForTreeUri(selectedUri)
            if (path != null) {
                viewModel.addCustomBackupFolder(path)
            } else {
                Toast.makeText(context, context.getString(R.string.err_folder_path), Toast.LENGTH_LONG).show()
            }
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refreshBackupFolders()
        viewModel.feedback.collect { feedback ->
            val message = when (feedback) {
                BackupFeedback.NoFolders -> noFoldersMsg
                BackupFeedback.StorageAccessRequired -> accessRequiredMsg
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    BackupSettingsContent(
        availableFolders = availableFolders,
        selectedFolders = selectedFolders,
        hasStorageAccess = hasStorageAccess,
        isScanningFolders = isScanningFolders,
        directoriesScanned = directoriesScanned,
        scanLimitReached = scanLimitReached,
        scanFailed = scanFailed,
        workInfo = activeWorkInfo,
        onBack = onBack,
        onRescan = viewModel::refreshBackupFolders,
        onToggleFolder = viewModel::toggleBackupFolder,
        onTriggerBackup = viewModel::triggerManualBackup,
        onPickCustomFolder = { folderPickerLauncher.launch(null) },
        onRequestStorageAccess = {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            }
            runCatching { settingsLauncher.launch(intent) }.onFailure {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    settingsLauncher.launch(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
        }
    )
}

private fun filePathForTreeUri(uri: Uri): String? = runCatching {
    val documentId = DocumentsContract.getTreeDocumentId(uri)
    val volume = documentId.substringBefore(':')
    val relativePath = documentId.substringAfter(':', "")
    val storageRoot = if (volume.equals("primary", ignoreCase = true)) {
        Environment.getExternalStorageDirectory()
    } else {
        File("/storage/$volume")
    }
    File(storageRoot, relativePath).canonicalPath
}.getOrNull()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackupSettingsContent(
    availableFolders: List<BackupFolderInfo>,
    selectedFolders: List<String>,
    hasStorageAccess: Boolean,
    isScanningFolders: Boolean,
    directoriesScanned: Int,
    scanLimitReached: Boolean,
    scanFailed: Boolean,
    workInfo: androidx.work.WorkInfo?,
    onBack: () -> Unit,
    onRescan: () -> Unit,
    onToggleFolder: (String) -> Unit,
    onTriggerBackup: () -> Unit,
    onPickCustomFolder: () -> Unit,
    onRequestStorageAccess: () -> Unit
) {
    var folderSearchQuery by remember { mutableStateOf("") }
    var inspectionRootPath by remember { mutableStateOf<String?>(null) }
    var inspectionCurrentPath by remember { mutableStateOf<String?>(null) }
    val filteredFolders = availableFolders.filter { folder ->
        val folderName = File(folder.path).name.ifBlank { folder.path }
        folderSearchQuery.isBlank() || folderName.contains(folderSearchQuery, ignoreCase = true)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.backup_folders)) },
                modifier = Modifier.statusBarsPadding(),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cancel))
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding)) {
            workInfo?.let { info -> BackupProgressCard(info) }

            HorizontalDivider()

            if (!hasStorageAccess) {
                OutlinedCard(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.backup_storage_access_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.backup_storage_access_description),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Button(onClick = onRequestStorageAccess) {
                            Text(stringResource(R.string.backup_storage_access_button))
                        }
                    }
                }
                if (selectedFolders.isNotEmpty()) {
                    Text(
                        text = stringResource(R.string.backup_selected_folder_count, selectedFolders.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
                Spacer(Modifier.weight(1f))
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.backup_folders_desc),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onRescan, enabled = !isScanningFolders) {
                        Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.backup_rescan))
                    }
                    OutlinedButton(
                        onClick = onPickCustomFolder,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                        modifier = Modifier.height(36.dp)
                    ) {
                        Icon(Icons.Default.Add, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.add_folder), style = MaterialTheme.typography.labelMedium)
                    }
                }

                OutlinedTextField(
                    value = folderSearchQuery,
                    onValueChange = { folderSearchQuery = it },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    singleLine = true,
                    label = { Text(stringResource(R.string.backup_folder_search)) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (folderSearchQuery.isNotEmpty()) {
                            IconButton(onClick = { folderSearchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.backup_clear_search))
                            }
                        }
                    }
                )

                if (isScanningFolders) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        text = stringResource(
                            R.string.backup_scanning_folders_progress,
                            directoriesScanned,
                            availableFolders.size
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                if (scanFailed) {
                    Text(
                        text = stringResource(R.string.backup_scan_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
                if (scanLimitReached) {
                    Text(
                        text = stringResource(R.string.backup_scan_limit_reached),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }

                val mediaFolders = filteredFolders.filter { it.containsMedia }
                val otherFolders = filteredFolders.filterNot { it.containsMedia }
                LazyColumn(modifier = Modifier.weight(1f)) {
                    if (mediaFolders.isNotEmpty()) {
                        item(key = "media_header") {
                            Text(
                                text = stringResource(R.string.backup_media_folders),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                            )
                        }
                        items(mediaFolders, key = { it.path }) { folder ->
                            BackupFolderRow(folder, selectedFolders, onToggleFolder) { path ->
                                inspectionRootPath = path
                                inspectionCurrentPath = path
                            }
                        }
                    }
                    if (otherFolders.isNotEmpty()) {
                        item(key = "other_header") {
                            Text(
                                text = stringResource(R.string.backup_other_folders),
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                            )
                        }
                        items(otherFolders, key = { it.path }) { folder ->
                            BackupFolderRow(folder, selectedFolders, onToggleFolder) { path ->
                                inspectionRootPath = path
                                inspectionCurrentPath = path
                            }
                        }
                    }
                    if (filteredFolders.isEmpty() && !isScanningFolders) {
                        item(key = "empty_folders") {
                            Text(
                                text = stringResource(
                                    if (availableFolders.isEmpty()) R.string.backup_no_folders_found
                                    else R.string.backup_no_search_results
                                ),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(20.dp)
                            )
                        }
                    }
                }
            }

            if (selectedFolders.isNotEmpty()) {
                Button(
                    onClick = onTriggerBackup,
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Text(stringResource(R.string.backup_now))
                }
            }
        }
    }

    val rootPath = inspectionRootPath
    val currentPath = inspectionCurrentPath
    if (rootPath != null && currentPath != null) {
        BackupFolderBrowserDialog(
            rootPath = rootPath,
            currentPath = currentPath,
            selectedFolders = selectedFolders,
            onDismiss = {
                inspectionRootPath = null
                inspectionCurrentPath = null
            },
            onNavigate = { path -> inspectionCurrentPath = path },
            onToggleFolder = onToggleFolder
        )
    }
}

@Composable
private fun BackupFolderRow(
    folder: BackupFolderInfo,
    selectedFolders: List<String>,
    onToggleFolder: (String) -> Unit,
    onBrowseFolder: (String) -> Unit
) {
    val isSelected = folder.path in selectedFolders
    val folderName = File(folder.path).name.ifBlank { folder.path }
    ListItem(
        headlineContent = { Text(folderName) },
        supportingContent = { Text(folder.path, maxLines = 1) },
        leadingContent = {
            Icon(
                Icons.Default.Folder,
                contentDescription = null,
                tint = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
            )
        },
        trailingContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { onBrowseFolder(folder.path) }) {
                    Icon(
                        Icons.Default.FolderOpen,
                        contentDescription = stringResource(R.string.backup_inspect_folder)
                    )
                }
                Checkbox(checked = isSelected, onCheckedChange = { onToggleFolder(folder.path) })
            }
        },
        modifier = Modifier.clickable { onBrowseFolder(folder.path) }
    )
    HorizontalDivider()
}

@Composable
private fun BackupProgressCard(info: androidx.work.WorkInfo) {
    val state = info.state
    val phase = info.progress.getString("phase") ?: ""
    val current = info.progress.getInt("current", 0)
    val total = info.progress.getInt("total", 0)
    val progress = if (state == androidx.work.WorkInfo.State.SUCCEEDED) 1f
        else info.progress.getFloat("progress", 0f).coerceIn(0f, 1f)
    val fileName = info.progress.getString("fileName").orEmpty()
    val isRunning = state == androidx.work.WorkInfo.State.RUNNING
    val isWaiting = state == androidx.work.WorkInfo.State.ENQUEUED || state == androidx.work.WorkInfo.State.BLOCKED

    val headline = when (state) {
        androidx.work.WorkInfo.State.RUNNING -> if (phase == "scanning" || total == 0) {
            stringResource(R.string.backup_progress_scanning)
        } else {
            stringResource(R.string.backing_up_files, current, total)
        }
        androidx.work.WorkInfo.State.ENQUEUED,
        androidx.work.WorkInfo.State.BLOCKED -> stringResource(R.string.backup_progress_waiting)
        androidx.work.WorkInfo.State.SUCCEEDED -> if (info.outputData.getBoolean("noNewMedia", false)) {
            stringResource(R.string.backup_no_new_media)
        } else {
            stringResource(R.string.backup_completed_count, info.outputData.getInt("uploadedCount", 0))
        }
        androidx.work.WorkInfo.State.FAILED -> info.outputData.getString("error")
            ?: stringResource(R.string.backup_generic_error)
        androidx.work.WorkInfo.State.CANCELLED -> stringResource(R.string.backup_cancelled)
    }
    val isError = state == androidx.work.WorkInfo.State.FAILED

    OutlinedCard(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(modifier = Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = headline,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f)
                )
                if (isRunning && total > 0) {
                    Text(
                        text = "${(progress * 100).toInt()}%",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
            if (isRunning || isWaiting || state == androidx.work.WorkInfo.State.SUCCEEDED) {
                if (isWaiting || (isRunning && (phase == "scanning" || total == 0))) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
                } else {
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
                    )
                }
            }
            if (isRunning && fileName.isNotBlank()) {
                Text(
                    text = fileName,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }
        }
    }
}

private val BACKUP_MEDIA_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "dng", "tif", "tiff", "raw", "cr2", "nef", "arw",
    "mp4", "m4v", "mov", "mkv", "avi", "webm", "3gp", "3gpp", "3g2", "ts", "mts", "m2ts", "m2v", "mpg", "mpeg", "wmv", "flv",
    "mp3", "m4a", "aac", "wav", "ogg", "oga", "opus", "flac", "amr", "aiff", "mid", "midi", "wma", "mka"
)
private val BACKUP_PREVIEW_EXTENSIONS = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif", "mp4", "m4v", "mov", "mkv", "avi", "webm", "3gp"
)
private val BACKUP_HIDDEN_DIRECTORY_NAMES = setOf(
    ".thumbnails", ".cache", ".trash", "lost.dir", "system volume information", "\$recycle.bin"
)

@Composable
private fun BackupFolderBrowserDialog(
    rootPath: String,
    currentPath: String,
    selectedFolders: List<String>,
    onDismiss: () -> Unit,
    onNavigate: (String) -> Unit,
    onToggleFolder: (String) -> Unit
) {
    var children by remember(currentPath) { mutableStateOf<List<File>?>(null) }
    var loadFailed by remember(currentPath) { mutableStateOf(false) }

    LaunchedEffect(currentPath) {
        val result = withContext(Dispatchers.IO) {
            val directory = File(currentPath)
            if (!directory.exists() || !directory.isDirectory || !directory.canRead()) {
                null
            } else {
                directory.listFiles()?.filter { child ->
                    if (child.isDirectory) {
                        child.name.lowercase(Locale.ROOT) !in BACKUP_HIDDEN_DIRECTORY_NAMES &&
                            !(child.parentFile?.name.equals("android", ignoreCase = true) &&
                                child.name.lowercase(Locale.ROOT) in setOf("data", "obb"))
                    } else {
                        child.isFile && child.extension.lowercase(Locale.ROOT) in BACKUP_MEDIA_EXTENSIONS
                    }
                }?.sortedWith(
                    compareBy<File> { !it.isDirectory }
                        .thenBy { it.name.lowercase(Locale.ROOT) }
                )
            }
        }
        if (result == null) loadFailed = true else children = result
    }

    val folder = File(currentPath)
    val subfolders = children.orEmpty().filter { it.isDirectory }
    val mediaFiles = children.orEmpty().filter { it.isFile }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.96f).fillMaxHeight(0.9f),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (currentPath != rootPath) {
                        IconButton(onClick = {
                            onNavigate(File(currentPath).parentFile?.absolutePath ?: rootPath)
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = folder.name.ifBlank { folder.absolutePath },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1
                        )
                        Text(
                            text = currentPath,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel))
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = currentPath in selectedFolders,
                        onCheckedChange = { onToggleFolder(currentPath) }
                    )
                    Text(
                        text = stringResource(R.string.backup_select_this_folder),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                Text(
                    text = stringResource(R.string.backup_inspection_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                HorizontalDivider()

                when {
                    children == null && !loadFailed -> Box(
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        contentAlignment = Alignment.Center
                    ) { CircularProgressIndicator() }
                    loadFailed -> Text(
                        text = stringResource(R.string.backup_inspection_failed),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(20.dp)
                    )
                    else -> LazyColumn(modifier = Modifier.weight(1f)) {
                        if (subfolders.isNotEmpty()) {
                            item(key = "inspect_subfolder_header") {
                                Text(
                                    text = stringResource(R.string.backup_subfolders),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
                                )
                            }
                            items(subfolders, key = { it.absolutePath }) { child ->
                                val selected = child.absolutePath in selectedFolders
                                ListItem(
                                    headlineContent = { Text(child.name, maxLines = 1) },
                                    supportingContent = { Text(child.absolutePath, maxLines = 1) },
                                    leadingContent = { Icon(Icons.Default.Folder, contentDescription = null) },
                                    trailingContent = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(onClick = { onNavigate(child.absolutePath) }) {
                                                Icon(
                                                    Icons.Default.FolderOpen,
                                                    contentDescription = stringResource(R.string.backup_inspect_folder)
                                                )
                                            }
                                            Checkbox(
                                                checked = selected,
                                                onCheckedChange = { onToggleFolder(child.absolutePath) }
                                            )
                                        }
                                    },
                                    modifier = Modifier.clickable { onNavigate(child.absolutePath) }
                                )
                                HorizontalDivider()
                            }
                        }
                        if (mediaFiles.isNotEmpty()) {
                            item(key = "inspect_media_header") {
                                Text(
                                    text = stringResource(R.string.backup_media_files),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 12.dp, bottom = 4.dp)
                                )
                            }
                            items(mediaFiles, key = { it.absolutePath }) { mediaFile ->
                                val canPreview = mediaFile.extension.lowercase(Locale.ROOT) in BACKUP_PREVIEW_EXTENSIONS
                                ListItem(
                                    headlineContent = { Text(mediaFile.name, maxLines = 1) },
                                    supportingContent = {
                                        Text(
                                            "${mediaFile.extension.uppercase(Locale.ROOT)} · ${formatBackupSize(mediaFile.length())}",
                                            maxLines = 1
                                        )
                                    },
                                    leadingContent = {
                                        if (canPreview) {
                                            AsyncImage(
                                                model = mediaFile,
                                                contentDescription = mediaFile.name,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.size(48.dp)
                                            )
                                        } else {
                                            Icon(Icons.Default.InsertDriveFile, contentDescription = null)
                                        }
                                    }
                                )
                                HorizontalDivider()
                            }
                        }
                        if (subfolders.isEmpty()) {
                            item(key = "inspect_no_subfolders") {
                                Text(
                                    stringResource(R.string.backup_no_subfolders),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                        }
                        if (mediaFiles.isEmpty()) {
                            item(key = "inspect_no_media") {
                                Text(
                                    stringResource(R.string.backup_no_media_files),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(vertical = 12.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatBackupSize(size: Long): String {
    if (size < 1024) return "$size B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = size.toDouble()
    var unit = -1
    do {
        value /= 1024.0
        unit++
    } while (value >= 1024.0 && unit < units.lastIndex)
    return String.format(Locale.getDefault(), "%.1f %s", value, units[unit])
}

@Preview(showBackground = true)
@Composable
fun BackupSettingsPreview() {
    TeledriveTheme {
        BackupSettingsContent(
            availableFolders = listOf(
                BackupFolderInfo("/storage/emulated/0/DCIM", containsMedia = true),
                BackupFolderInfo("/storage/emulated/0/Pictures", containsMedia = false)
            ),
            selectedFolders = listOf("/storage/emulated/0/DCIM"),
            hasStorageAccess = true,
            isScanningFolders = false,
            directoriesScanned = 0,
            scanLimitReached = false,
            scanFailed = false,
            workInfo = null,
            onBack = {},
            onRescan = {},
            onToggleFolder = {},
            onTriggerBackup = {},
            onPickCustomFolder = {},
            onRequestStorageAccess = {}
        )
    }
}
