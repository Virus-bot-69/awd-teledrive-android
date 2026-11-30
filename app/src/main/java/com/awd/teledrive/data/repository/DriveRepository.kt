package com.awd.teledrive.data.repository

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import android.widget.Toast
import com.awd.teledrive.R
import com.awd.teledrive.core.utils.FileUtils
import com.awd.teledrive.data.local.DriveDao
import com.awd.teledrive.data.local.DriveItemEntity
import com.awd.teledrive.data.remote.TelegramClient
import com.awd.teledrive.data.secure.EncryptionManager
import com.awd.teledrive.data.secure.SecureSessionManager
import com.awd.teledrive.domain.model.CloudBackup
import com.awd.teledrive.domain.model.DriveItem
import com.awd.teledrive.domain.model.FileMetadata
import com.awd.teledrive.domain.model.SplitFileMaster
import com.awd.teledrive.domain.model.TeleDriveManifest
import com.awd.teledrive.domain.model.TrashEntry
import com.awd.teledrive.domain.model.TrashRecord
import com.awd.teledrive.domain.model.VirtualFolder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import org.drinkless.tdlib.TdApi
import java.io.File
import kotlin.coroutines.resume
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DriveRepository @Inject constructor(
    private val telegramClient: TelegramClient,
    private val driveDao: DriveDao,
    private val encryptionManager: EncryptionManager,
    private val secureSessionManager: SecureSessionManager,
    private val transferRepository: TransferRepository,
    private val settingsRepository: SettingsRepository,
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var savedMessagesChatId: Long = 0
    private val _savedMessagesChatIdFlow = MutableStateFlow(0L)
    fun getSavedMessagesChatIdFlow(): Flow<Long> = _savedMessagesChatIdFlow.asStateFlow()

    init {
        scope.launch {
            telegramClient.fileUpdates.collect { update ->
                val file = update.file
                if (file.local.isDownloadingCompleted) {
                    driveDao.updateLocalPathByUniqueId(file.remote.uniqueId, file.local.path)
                    driveDao.updateThumbnailPathByUniqueId(file.remote.uniqueId, file.local.path)
                }
            }
        }
    }

    private val MANIFEST_PREFIX = "#TELEDRIVE_MANIFEST"
    private val MANIFEST_BACKUP_PREFIX = "#TELEDRIVE_MANIFEST_BACKUP_"
    private val VFOLDER_META_PREFIX = "#TELEDRIVE_VFOLDER_DATA"
    private val FILE_META_PREFIX = "#TELEDRIVE_FILE_DATA"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var currentManifest = TeleDriveManifest()
    private val _activeTrashRecords = MutableStateFlow<Map<String, TrashRecord>>(emptyMap())
    private var manifestMessageId: Long = 0
    private val manifestSaveLock = Any()
    private var manifestSaveInFlight = false
    private var manifestSavePending = false

    fun fetchCloudManifest(onComplete: () -> Unit = {}) {
        if (savedMessagesChatId == 0L) {
            onComplete()
            return
        }
        
        val allMessages = mutableListOf<TdApi.Message>()
        var searchDone = false
        var historyDone = false

        fun tryFinish() {
            if (searchDone && historyDone) {
                processManifestMessages(allMessages.distinctBy { it.id })
                onComplete()
            }
        }

        // 1. Search for manifests (indexed search)
        val searchRequest = TdApi.SearchChatMessages()
        searchRequest.chatId = savedMessagesChatId
        searchRequest.query = MANIFEST_PREFIX
        searchRequest.limit = 100
        
        telegramClient.send(searchRequest) { result ->
            if (result is TdApi.Messages) {
                synchronized(allMessages) { allMessages.addAll(result.messages.toList()) }
            }
            searchDone = true
            tryFinish()
        }

        // 2. Direct history scan (mirrors Desktop version but deeper)
        telegramClient.send(TdApi.GetChatHistory(savedMessagesChatId, 0, 0, 500, false)) { result ->
            if (result is TdApi.Messages) {
                synchronized(allMessages) { allMessages.addAll(result.messages.toList()) }
            }
            historyDone = true
            tryFinish()
        }
    }

    private fun processManifestMessages(messages: List<TdApi.Message>) {
        val possibleManifests = messages.filter { msg ->
            val content = msg.content
            if (content is TdApi.MessageText) {
                val text = content.text.text
                // Relaxed check: can contain keywords or start with prefixes
                text.contains(MANIFEST_PREFIX) || 
                text.contains(MANIFEST_BACKUP_PREFIX) || 
                text.contains("\"virtualFolders\"")
            } else false
        }
        
        if (possibleManifests.isEmpty()) return
        
        // Pick the newest prefix-based manifest as primary for ID tracking
        manifestMessageId = possibleManifests
            .filter { (it.content as? TdApi.MessageText)?.text?.text?.contains(MANIFEST_PREFIX) == true && !(it.content as TdApi.MessageText).text.text.contains(MANIFEST_BACKUP_PREFIX) }
            .maxByOrNull { it.date }?.id ?: 0L
        
        var mergedManifest = TeleDriveManifest()
        // Sort by date ASC to ensure newer data overwrites older data correctly
        possibleManifests.sortedBy { it.date }.forEach { msg ->
            val content = msg.content
            if (content is TdApi.MessageText) {
                val text = content.text.text
                val jsonStartIndex = text.indexOf('{')
                if (jsonStartIndex != -1) {
                    try {
                        val m = json.decodeFromString<TeleDriveManifest>(text.substring(jsonStartIndex).trim())
                        mergedManifest = mergeManifests(mergedManifest, m)
                    } catch (e: Exception) { 
                        Log.e("DriveRepo", "Error decoding manifest: ${e.message}")
                    }
                }
            }
        }
        
        currentManifest = mergedManifest
        refreshActiveTrashRecords()
        syncVirtualFoldersToDb()
        currentManifest.secureFolderChatIds.forEach { chatId -> loadAllDriveItems(chatId) }
    }

    private fun mergeManifests(base: TeleDriveManifest, other: TeleDriveManifest): TeleDriveManifest {
        val mergedDeletedIds = base.deletedFolderIds.toMutableMap()
        mergedDeletedIds.putAll(other.deletedFolderIds)

        val mergedFolders = base.virtualFolders.toMutableMap()
        other.virtualFolders.forEach { (id, vf) ->
            val deletedAt = mergedDeletedIds[id]
            if (deletedAt == null || vf.createdAt > deletedAt) {
                mergedFolders[id] = vf
            }
        }
        mergedFolders.keys.removeIf { id ->
            val deletedAt = mergedDeletedIds[id]
            deletedAt != null && (mergedFolders[id]?.createdAt ?: 0L) <= deletedAt
        }
        
        val mergedMappings = base.fileMappings.toMutableMap()
        mergedMappings.putAll(other.fileMappings)
        
        val mergedSecureIds = base.secureFolderChatIds.toMutableSet()
        mergedSecureIds.addAll(other.secureFolderChatIds)
        
        val mergedSplitMasters = base.splitFileMasters.toMutableMap()
        mergedSplitMasters.putAll(other.splitFileMasters)

        val mergedFolderMetaIds = base.folderMetadataIds.toMutableMap()
        mergedFolderMetaIds.putAll(other.folderMetadataIds)

        val mergedFileMetaIds = base.fileMetadataIds.toMutableMap()
        mergedFileMetaIds.putAll(other.fileMetadataIds)

        // Merge trash state by timestamp instead of blindly replacing it. This keeps a
        // restore/permanent-delete tombstone effective when older manifest backups are read.
        val mergedTrashRecords = base.trashRecords.toMutableMap()
        other.trashRecords.forEach { (key, incoming) ->
            val existing = mergedTrashRecords[key]
            mergedTrashRecords[key] = if (existing == null) incoming else TrashRecord(
                trashedAt = maxOf(existing.trashedAt, incoming.trashedAt),
                restoredAt = maxOf(existing.restoredAt, incoming.restoredAt),
                permanentlyDeletedAt = maxOf(existing.permanentlyDeletedAt, incoming.permanentlyDeletedAt)
            )
        }
        
        return base.copy(
            updatedAt = maxOf(base.updatedAt, other.updatedAt),
            virtualFolders = mergedFolders,
            fileMappings = mergedMappings,
            secureFolderChatIds = mergedSecureIds,
            splitFileMasters = mergedSplitMasters,
            folderMetadataIds = mergedFolderMetaIds,
            fileMetadataIds = mergedFileMetaIds,
            deletedFolderIds = mergedDeletedIds,
            trashRecords = mergedTrashRecords
        )
    }

    private fun refreshActiveTrashRecords() {
        _activeTrashRecords.value = currentManifest.trashRecords.filterValues { it.isTrashed }
    }

    fun exportManifestToJson(): String = json.encodeToString(currentManifest)

    fun importManifestFromJson(jsonStr: String): Boolean {
        return try {
            val imported = json.decodeFromString<TeleDriveManifest>(jsonStr)
            currentManifest = imported
            refreshActiveTrashRecords()
            saveCloudManifest()
            syncVirtualFoldersToDb()
            // Reset file parents and re-sync to apply imported mappings
            scope.launch {
                driveDao.resetAllFileVirtualParents()
                fetchFiles()
            }
            true
        } catch (e: Exception) { false }
    }

    fun fetchCloudBackups(onResult: (List<CloudBackup>) -> Unit) {
        if (savedMessagesChatId == 0L) {
            onResult(emptyList())
            return
        }
        val searchRequest = TdApi.SearchChatMessages()
        searchRequest.chatId = savedMessagesChatId
        searchRequest.query = MANIFEST_BACKUP_PREFIX
        searchRequest.limit = 50
        
        telegramClient.send(searchRequest) { result ->
            if (result is TdApi.Messages) {
                val backups = result.messages.mapNotNull { msg ->
                    val content = msg.content
                    if (content is TdApi.MessageText && content.text.text.startsWith(MANIFEST_BACKUP_PREFIX)) {
                        val text = content.text.text
                        val jsonStartIndex = text.indexOf('{')
                        if (jsonStartIndex != -1) {
                            try {
                                val manifest = json.decodeFromString<TeleDriveManifest>(text.substring(jsonStartIndex))
                                CloudBackup(msg.id, msg.date.toLong() * 1000, manifest.virtualFolders.size)
                            } catch (e: Exception) { null }
                        } else null
                    } else null
                }
                onResult(backups)
            } else {
                onResult(emptyList())
            }
        }
    }

    fun restoreManifestFromMessage(messageId: Long, onResult: (Boolean) -> Unit) {
        telegramClient.send(TdApi.GetMessage(savedMessagesChatId, messageId)) { result ->
            if (result is TdApi.Message) {
                val content = result.content
                if (content is TdApi.MessageText) {
                    val text = content.text.text
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        try {
                            val imported = json.decodeFromString<TeleDriveManifest>(text.substring(jsonStartIndex))
                            currentManifest = imported
                            refreshActiveTrashRecords()
                            saveCloudManifest()
                            syncVirtualFoldersToDb()
                            scope.launch {
                                driveDao.resetAllFileVirtualParents()
                                fetchFiles()
                            }
                            onResult(true)
                        } catch (e: Exception) { onResult(false) }
                    } else onResult(false)
                } else onResult(false)
            } else onResult(false)
        }
    }

    fun createManualCloudBackup() {
        if (savedMessagesChatId == 0L) return
        val manifestJson = json.encodeToString(currentManifest)
        val text = "$MANIFEST_BACKUP_PREFIX${System.currentTimeMillis()}\n\n$manifestJson"
        val formatted = TdApi.FormattedText(text, emptyArray())
        telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true)))
    }

    private fun syncVirtualFoldersToDb() {
        scope.launch {
            val vFolders = currentManifest.virtualFolders.values.toList()
            val entities = vFolders.map { vf ->
                val existing = driveDao.getVirtualFolderById(vf.id)
                var targetChat: Long = savedMessagesChatId
                var currentPid = vf.parentId
                var depth = 0
                while (currentPid != "0" && currentPid.isNotEmpty() && depth < 10) {
                    if (currentPid.startsWith("vf_")) {
                        currentPid = currentManifest.virtualFolders[currentPid]?.parentId ?: "0"
                    } else {
                        targetChat = currentPid.toLongOrNull() ?: savedMessagesChatId
                        break
                    }
                    depth++
                }
                
                val finalVirtualParentId = if (vf.parentId.startsWith("vf_")) vf.parentId else "0"
                val deterministicId = vf.id.replace("vf_", "").filter { it.isDigit() }.toLongOrNull() 
                    ?: (vf.id.hashCode().toLong() and 0x7FFFFFFFFFFFFFFFL)

                DriveItemEntity(existing?.id ?: deterministicId, vf.name, 0, "virtual_folder", 0, targetChat, true, isVirtual = true, virtualId = vf.id, virtualParentId = finalVirtualParentId, createdAt = vf.createdAt * 1000, isStarred = existing?.isStarred ?: false, isSecure = vf.isSecure)
            }
            driveDao.syncVirtualFolders(entities)
        }
    }

    fun createVirtualFolder(name: String, parentId: String = "0", isSecure: Boolean = false) {
        val id = "vf_${System.nanoTime()}"
        val folder = VirtualFolder(id, name, parentId, System.currentTimeMillis() / 1000, "virtual_folder", isSecure)
        val updatedFolders = currentManifest.virtualFolders.toMutableMap()
        updatedFolders[id] = folder
        currentManifest = currentManifest.copy(virtualFolders = updatedFolders)
        syncVirtualFoldersToDb()
        
        // Send distributed metadata message and track its ID
        if (savedMessagesChatId != 0L) {
            val metaJson = json.encodeToString(folder)
            val text = "$VFOLDER_META_PREFIX\n\n$metaJson"
            telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
                if (result is TdApi.Message) {
                    synchronized(currentManifest) {
                        val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                        updatedMetaIds[id] = result.id
                        currentManifest = currentManifest.copy(folderMetadataIds = updatedMetaIds)
                        saveCloudManifest() // Save manifest after we have the message ID
                    }
                }
            }
        } else {
            saveCloudManifest()
        }
    }

    private fun saveCloudManifest() {
        if (savedMessagesChatId == 0L) return
        synchronized(manifestSaveLock) {
            if (manifestSaveInFlight) {
                manifestSavePending = true
                return
            }
            manifestSaveInFlight = true
        }

        val manifestJson = json.encodeToString(currentManifest)
        val text = "$MANIFEST_PREFIX\n\n$manifestJson"
        val formatted = TdApi.FormattedText(text, emptyArray())
        fun finishSave(result: TdApi.Object) {
            if (result is TdApi.Message && manifestMessageId == 0L) manifestMessageId = result.id
            val saveAgain = synchronized(manifestSaveLock) {
                manifestSaveInFlight = false
                val pending = manifestSavePending
                manifestSavePending = false
                pending
            }
            if (saveAgain) saveCloudManifest()
        }

        if (manifestMessageId != 0L) {
            telegramClient.send(
                TdApi.EditMessageText(savedMessagesChatId, manifestMessageId, null, TdApi.InputMessageText(formatted, null, true))
            ) { result -> finishSave(result) }
        } else {
            telegramClient.send(
                TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(formatted, null, true))
            ) { result -> finishSave(result) }
        }
    }

    private fun fileTrashKey(chatId: Long, messageId: Long) = "file:$chatId:$messageId"
    private fun physicalFolderTrashKey(chatId: Long) = "physical:$chatId"
    private fun virtualFolderTrashKey(virtualId: String) = "virtual:$virtualId"

    private fun isVirtualPathTrashed(startId: String?, active: Map<String, TrashRecord>): Boolean {
        var id = startId?.takeIf { it.isNotBlank() && it != "0" } ?: return false
        val visited = mutableSetOf<String>()
        while (id != "0" && visited.add(id)) {
            if (active.containsKey(virtualFolderTrashKey(id))) return true
            id = currentManifest.virtualFolders[id]?.parentId ?: break
        }
        return false
    }

    private fun isHiddenByTrashedFolder(entity: DriveItemEntity, active: Map<String, TrashRecord>): Boolean {
        return if (entity.isFolder && entity.isVirtual) {
            isVirtualPathTrashed(entity.virtualParentId, active)
        } else if (entity.isFolder) {
            active.containsKey(physicalFolderTrashKey(entity.parentChatId))
        } else {
            active.containsKey(physicalFolderTrashKey(entity.parentChatId)) ||
                isVirtualPathTrashed(entity.virtualParentId, active)
        }
    }

    private fun isEntityTrashed(entity: DriveItemEntity, active: Map<String, TrashRecord>): Boolean {
        if (isHiddenByTrashedFolder(entity, active)) return true
        return if (entity.isFolder) {
            if (entity.isVirtual) {
                isVirtualPathTrashed(entity.virtualId, active)
            } else {
                active.containsKey(physicalFolderTrashKey(entity.id))
            }
        } else {
            active.containsKey(fileTrashKey(entity.parentChatId, entity.id))
        }
    }

    private fun toDriveItem(entity: DriveItemEntity): DriveItem = if (entity.isFolder) {
        DriveItem.Folder(
            entity.id, entity.parentChatId, entity.name, entity.id, entity.isStarred,
            entity.isVirtual, entity.virtualId, entity.virtualParentId, entity.isSecure
        )
    } else {
        DriveItem.File(
            entity.id, entity.parentChatId, entity.name, entity.size, entity.mimeType,
            entity.telegramFileId, entity.thumbnailPath, entity.localPath, entity.isStarred,
            entity.remoteUniqueId ?: "", entity.splitGroupId, entity.totalParts,
            entity.virtualParentId, entity.isEncrypted
        )
    }

    fun getAllFiles(): Flow<List<DriveItem.File>> = combine(
        driveDao.getAllFiles(), _activeTrashRecords
    ) { entities, active ->
        entities.filterNot { isEntityTrashed(it, active) }
            .map { toDriveItem(it) as DriveItem.File }
    }

    fun getStarredItems(): Flow<List<DriveItem>> = combine(
        driveDao.getStarredItems(), _activeTrashRecords
    ) { entities, active ->
        entities.filterNot { isEntityTrashed(it, active) }.map { toDriveItem(it) }
    }

    fun getTrashEntries(): Flow<List<TrashEntry>> = combine(
        driveDao.getAllDriveItems(), _activeTrashRecords
    ) { entities, active ->
        active.entries.mapNotNull { (key, record) ->
            val entity = when {
                key.startsWith("file:") -> {
                    val ids = key.removePrefix("file:").split(":", limit = 2)
                    if (ids.size != 2) null else {
                        val chatId = ids[0].toLongOrNull()
                        val messageId = ids[1].toLongOrNull()
                        entities.firstOrNull { it.parentChatId == chatId && it.id == messageId && !it.isFolder }
                    }
                }
                key.startsWith("physical:") -> {
                    val chatId = key.removePrefix("physical:").toLongOrNull()
                    entities.firstOrNull { it.isFolder && !it.isVirtual && it.id == chatId }
                }
                key.startsWith("virtual:") -> {
                    val virtualId = key.removePrefix("virtual:")
                    entities.firstOrNull { it.isFolder && it.isVirtual && it.virtualId == virtualId }
                }
                else -> null
            }
            if (entity == null || isHiddenByTrashedFolder(entity, active)) null
            else TrashEntry(key, toDriveItem(entity), record.trashedAt)
        }.sortedByDescending { it.deletedAt }
    }

    @OptIn(FlowPreview::class)
    fun getItems(chatId: Long?, virtualParentId: String = "0", searchQuery: String = ""): Flow<List<DriveItem>> {
        val targetChatId = chatId ?: savedMessagesChatId
        val flow = if (searchQuery.isNotEmpty()) driveDao.searchGlobal(searchQuery)
        else if (targetChatId != 0L) driveDao.getItemsFlow(targetChatId, virtualParentId)
        else kotlinx.coroutines.flow.flowOf(emptyList())

        return combine(flow, _activeTrashRecords) { entities, active ->
            entities.asSequence()
                .filterNot { isEntityTrashed(it, active) }
                .sortedByDescending { it.createdAt }
                .map { toDriveItem(it) }
                .toList()
        }.debounce(500)
    }

    private suspend fun itemForTrashKey(key: String): DriveItem? {
        return when {
            key.startsWith("file:") -> {
                val ids = key.removePrefix("file:").split(":", limit = 2)
                if (ids.size != 2) return null
                val chatId = ids[0].toLongOrNull() ?: return null
                val messageId = ids[1].toLongOrNull() ?: return null
                val entity = driveDao.getItemById(messageId, chatId)
                entity?.let { toDriveItem(it) } ?: DriveItem.File(
                    id = messageId,
                    parentChatId = chatId,
                    name = "Deleted item",
                    size = 0L,
                    mimeType = "application/octet-stream",
                    telegramFileId = 0
                )
            }
            key.startsWith("physical:") -> {
                val chatId = key.removePrefix("physical:").toLongOrNull() ?: return null
                val entity = driveDao.getItemById(chatId, savedMessagesChatId)
                entity?.let { toDriveItem(it) } ?: DriveItem.Folder(
                    id = chatId, parentChatId = savedMessagesChatId, name = "Folder",
                    telegramChatId = chatId
                )
            }
            key.startsWith("virtual:") -> {
                val virtualId = key.removePrefix("virtual:")
                val entity = driveDao.getVirtualFolderById(virtualId)
                if (entity != null) toDriveItem(entity) else {
                    val virtualFolder = currentManifest.virtualFolders[virtualId] ?: return null
                    DriveItem.Folder(
                        id = virtualId.hashCode().toLong(), parentChatId = savedMessagesChatId,
                        name = virtualFolder.name, telegramChatId = savedMessagesChatId,
                        isVirtual = true, virtualId = virtualId, virtualParentId = virtualFolder.parentId,
                        isSecure = virtualFolder.isSecure
                    )
                }
            }
            else -> null
        }
    }

    private fun purgeExpiredTrashFromCurrentManifest(onComplete: (Boolean) -> Unit = {}) {
        val retentionDays = settingsRepository.trashRetentionDays.value
        if (retentionDays <= 0) {
            onComplete(true)
            return
        }
        scope.launch {
            try {
                val now = System.currentTimeMillis() / 1000
                val expirySeconds = retentionDays.toLong() * 24L * 60L * 60L
                val expiredKeys = _activeTrashRecords.value.filterValues { record ->
                    record.trashedAt > 0L && now - record.trashedAt >= expirySeconds
                }.keys.toList()
                val items = expiredKeys.mapNotNull { itemForTrashKey(it) }
                    .distinctBy { item ->
                        when (item) {
                            is DriveItem.File -> "file:${item.parentChatId}:${item.id}"
                            is DriveItem.Folder -> if (item.isVirtual) "virtual:${item.virtualId}" else "physical:${item.telegramChatId}"
                        }
                    }
                if (items.isEmpty()) {
                    onComplete(true)
                } else {
                    permanentlyDeleteItems(items) { onComplete(true) }
                }
            } catch (e: Exception) {
                Log.e("DriveRepo", "Expired Trash cleanup failed", e)
                onComplete(false)
            }
        }
    }

    fun purgeExpiredTrash(onComplete: (Boolean) -> Unit = {}) {
        if (settingsRepository.trashRetentionDays.value <= 0) {
            onComplete(true)
            return
        }
        fun loadManifestAndPurge() {
            fetchCloudManifest { purgeExpiredTrashFromCurrentManifest(onComplete) }
        }
        if (savedMessagesChatId != 0L) {
            loadManifestAndPurge()
        } else {
            telegramClient.send(TdApi.GetMe()) { result ->
                if (result is TdApi.User) {
                    savedMessagesChatId = result.id
                    _savedMessagesChatIdFlow.value = result.id
                    loadManifestAndPurge()
                } else {
                    // No authenticated Telegram session: the next scheduled run will retry.
                    onComplete(true)
                }
            }
        }
    }

    private fun hydrateTrashedFiles() {
        _activeTrashRecords.value.keys.forEach { key ->
            if (!key.startsWith("file:")) return@forEach
            val ids = key.removePrefix("file:").split(":", limit = 2)
            if (ids.size != 2) return@forEach
            val chatId = ids[0].toLongOrNull() ?: return@forEach
            val messageId = ids[1].toLongOrNull() ?: return@forEach
            telegramClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
                if (result is TdApi.Message) {
                    val entity = mapMessageToEntity(chatId, result) ?: return@send
                    scope.launch { driveDao.insertItemsPreservingStarred(listOf(entity)) }
                }
            }
        }
    }

    fun fetchFiles(chatId: Long? = null) {
        val targetChatId = chatId ?: savedMessagesChatId
        if (targetChatId == 0L) {
            telegramClient.send(TdApi.GetMe()) { result ->
                if (result is TdApi.User) {
                    savedMessagesChatId = result.id
                    _savedMessagesChatIdFlow.value = result.id
                    fetchCloudManifest {
                        hydrateTrashedFiles()
                        purgeExpiredTrashFromCurrentManifest()
                        syncFolders { loadAllDriveItems(savedMessagesChatId) }
                    }
                }
            }
        } else {
            fetchCloudManifest {
                hydrateTrashedFiles()
                purgeExpiredTrashFromCurrentManifest()
                syncFolders { loadAllDriveItems(targetChatId) }
            }
        }
    }

    private fun syncFolders(onComplete: () -> Unit = {}) {
        val chatLists = listOf(TdApi.ChatListMain(), TdApi.ChatListArchive())
        var listsProcessed = 0
        chatLists.forEach { chatList ->
            telegramClient.send(TdApi.GetChats(chatList, 1000)) { result ->
                if (result is TdApi.Chats) {
                    if (result.chatIds.isEmpty()) {
                        listsProcessed++
                        if (listsProcessed == chatLists.size) onComplete()
                        return@send
                    }
                    var chatsProcessed = 0
                    result.chatIds.forEach { cid ->
                        telegramClient.send(TdApi.GetChat(cid)) { chatResult ->
                            if (chatResult is TdApi.Chat) processDiscoveredFolder(chatResult)
                            chatsProcessed++
                            if (chatsProcessed == result.chatIds.size) {
                                listsProcessed++
                                if (listsProcessed == chatLists.size) onComplete()
                            }
                        }
                    }
                } else {
                    listsProcessed++
                    if (listsProcessed == chatLists.size) onComplete()
                }
            }
        }
    }

    private fun loadAllDriveItems(chatId: Long) {
        fetchHistoryRecursively(chatId, 0, mutableListOf())
    }

    private fun fetchHistoryRecursively(chatId: Long, fromMessageId: Long, allFetchedIds: MutableList<Long>) {
        telegramClient.send(TdApi.GetChatHistory(chatId, fromMessageId, 0, 100, false)) { result ->
            if (result is TdApi.Messages) {
                if (result.messages.isEmpty()) {
                    // Selesai memuat history chat ini. Hapus item yang sudah tidak ada di Telegram.
                    scope.launch {
                        // Jangan hapus folder atau item virtual saat sinkronisasi file fisik
                        driveDao.deleteFilesByChatNotInList(chatId, allFetchedIds)
                    }
                    return@send
                }

                val entities = result.messages.mapNotNull { message ->
                    if (message.sendingState != null) return@mapNotNull null
                    mapMessageToEntity(chatId, message)
                }
                
                allFetchedIds.addAll(entities.map { it.id })

                scope.launch {
                    // Masukkan secara bertahap agar user bisa melihat file yang muncul
                    driveDao.insertItemsPreservingStarred(entities)
                }

                // Ambil batch berikutnya (limit 15000 item per chat untuk pemulihan mendalam)
                if (allFetchedIds.size < 15000) {
                    fetchHistoryRecursively(chatId, result.messages.last().id, allFetchedIds)
                } else {
                    scope.launch {
                        driveDao.deleteFilesByChatNotInList(chatId, allFetchedIds)
                    }
                }
            }
        }
    }

    private fun mapMessageToEntity(chatId: Long, message: TdApi.Message): DriveItemEntity? {
        val isSecureFolder = currentManifest.secureFolderChatIds.contains(chatId)
        val content = message.content
        
        // Handle Distributed Metadata Text Messages
        if (content is TdApi.MessageText && chatId == savedMessagesChatId) {
            val text = content.text.text
            if (text.startsWith(VFOLDER_META_PREFIX)) {
                try {
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        val vf = json.decodeFromString<VirtualFolder>(text.substring(jsonStartIndex))
                        
                        // Check if this folder was deleted
                        val deletedAt = currentManifest.deletedFolderIds[vf.id]
                        if (deletedAt != null && vf.createdAt <= deletedAt) {
                            // Skip re-adding deleted folder
                            return null
                        }

                        val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                        val updatedMetaIds = currentManifest.folderMetadataIds.toMutableMap()
                        
                        updatedFolders[vf.id] = vf
                        updatedMetaIds[vf.id] = message.id
                        
                        currentManifest = currentManifest.copy(
                            virtualFolders = updatedFolders,
                            folderMetadataIds = updatedMetaIds
                        )
                        syncVirtualFoldersToDb()
                    }
                } catch (e: Exception) { }
            } else if (text.startsWith(FILE_META_PREFIX)) {
                try {
                    val jsonStartIndex = text.indexOf('{')
                    if (jsonStartIndex != -1) {
                        val jsonStr = text.substring(jsonStartIndex)
                        if (jsonStr.contains("partMessageIds")) {
                            // It's a SplitFileMaster
                            val master = json.decodeFromString<SplitFileMaster>(jsonStr)
                            val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
                            updatedMasters[master.groupId] = master.copy(metadataMessageId = message.id)
                            currentManifest = currentManifest.copy(splitFileMasters = updatedMasters)
                        } else {
                            // It's a regular FileMetadata
                            val meta = json.decodeFromString<FileMetadata>(jsonStr)
                            val updatedMappings = currentManifest.fileMappings.toMutableMap()
                            val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
                            
                            updatedMappings[meta.messageId.toString()] = meta.virtualFolderId ?: "0"
                            updatedFileMetaIds[meta.messageId.toString()] = message.id
                            
                            currentManifest = currentManifest.copy(
                                fileMappings = updatedMappings,
                                fileMetadataIds = updatedFileMetaIds
                            )
                            scope.launch {
                                driveDao.updateVirtualParent(meta.messageId, meta.virtualFolderId ?: "0")
                            }
                        }
                    }
                } catch (e: Exception) { }
            }
        }

        return when (content) {
            is TdApi.MessageDocument -> {
                val caption = content.caption.text
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = if (isEncrypted) cleanEncryptedFileName(splitInfo?.originalName ?: content.document.fileName) else splitInfo?.originalName ?: content.document.fileName
                val mimeType = if (content.document.mimeType == "application/octet-stream") FileUtils.getMimeType(cleanName) else content.document.mimeType
                
                val thumb = content.document.thumbnail
                if (thumb != null && thumb.file.local.path.isEmpty() && thumb.file.local.canBeDownloaded) {
                    telegramClient.send(TdApi.DownloadFile(thumb.file.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, cleanName, content.document.document.expectedSize, mimeType, content.document.document.id, chatId, false,
                    thumbnailPath = thumb?.file?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = content.document.document.local.path.takeIf { it.isNotEmpty() },
                    createdAt = message.date.toLong() * 1000,
                    thumbnailFileId = thumb?.file?.id,
                    remoteUniqueId = content.document.document.remote.uniqueId,
                    thumbnailRemoteUniqueId = thumb?.file?.remote?.uniqueId,
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessagePhoto -> {
                val caption = content.caption.text
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val sizes = content.photo.sizes
                val thumb = sizes.firstOrNull()
                val full = sizes.lastOrNull()?.photo
                
                if (thumb != null && thumb.photo.local.path.isEmpty() && thumb.photo.local.canBeDownloaded) {
                    telegramClient.send(TdApi.DownloadFile(thumb.photo.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, "Photo_${message.id}.jpg", full?.expectedSize ?: 0L, "image/jpeg", full?.id ?: 0, chatId, false,
                    thumbnailPath = thumb?.photo?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = full?.local?.path?.takeIf { it.isNotEmpty() },
                    createdAt = message.date.toLong() * 1000,
                    thumbnailFileId = thumb?.photo?.id,
                    remoteUniqueId = full?.remote?.uniqueId,
                    thumbnailRemoteUniqueId = thumb?.photo?.remote?.uniqueId,
                    virtualParentId = getAndEnsureVirtualFolder(message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageVideo -> {
                val caption = content.caption.text
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = if (isEncrypted) cleanEncryptedFileName(splitInfo?.originalName ?: content.video.fileName) else splitInfo?.originalName ?: content.video.fileName
                val mimeType = if (content.video.mimeType == "application/octet-stream") FileUtils.getMimeType(cleanName) else content.video.mimeType
                
                val thumb = content.video.thumbnail
                if (thumb != null && thumb.file.local.path.isEmpty() && thumb.file.local.canBeDownloaded) {
                    telegramClient.send(TdApi.DownloadFile(thumb.file.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, cleanName, content.video.video.expectedSize, mimeType, content.video.video.id, chatId, false,
                    thumbnailPath = thumb?.file?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = content.video.video.local.path.takeIf { it.isNotEmpty() },
                    createdAt = message.date.toLong() * 1000,
                    thumbnailFileId = thumb?.file?.id,
                    remoteUniqueId = content.video.video.remote.uniqueId,
                    thumbnailRemoteUniqueId = thumb?.file?.remote?.uniqueId,
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageAudio -> {
                val caption = content.caption.text
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                val splitInfo = parseSplitMetadata(caption)
                val cleanName = if (isEncrypted) cleanEncryptedFileName(splitInfo?.originalName ?: content.audio.fileName) else splitInfo?.originalName ?: content.audio.fileName
                val mimeType = if (content.audio.mimeType == "application/octet-stream" || content.audio.mimeType.isEmpty()) FileUtils.getMimeType(cleanName) else content.audio.mimeType
                DriveItemEntity(
                    message.id, cleanName, content.audio.audio.expectedSize, mimeType, content.audio.audio.id, chatId, false,
                    localPath = content.audio.audio.local.path.takeIf { it.isNotEmpty() },
                    createdAt = message.date.toLong() * 1000,
                    splitGroupId = splitInfo?.groupId,
                    partIndex = splitInfo?.partIndex ?: 0,
                    totalParts = splitInfo?.totalParts ?: 1,
                    virtualParentId = getAndEnsureVirtualFolder(message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted,
                    remoteUniqueId = content.audio.audio.remote.uniqueId
                )
            }
            is TdApi.MessageAnimation -> {
                val caption = content.caption.text
                val isEncrypted = caption.contains("[ENC]") || isSecureFolder
                
                val thumb = content.animation.thumbnail
                if (thumb != null && thumb.file.local.path.isEmpty() && thumb.file.local.canBeDownloaded) {
                    telegramClient.send(TdApi.DownloadFile(thumb.file.id, 1, 0, 0, false))
                }

                DriveItemEntity(
                    message.id, cleanEncryptedFileName("Animation_${message.id}.mp4"), content.animation.animation.expectedSize, "video/mp4", content.animation.animation.id, chatId, false,
                    thumbnailPath = thumb?.file?.local?.path?.takeIf { it.isNotEmpty() },
                    localPath = content.animation.animation.local.path.takeIf { it.isNotEmpty() },
                    createdAt = message.date.toLong() * 1000,
                    thumbnailFileId = thumb?.file?.id,
                    remoteUniqueId = content.animation.animation.remote.uniqueId,
                    thumbnailRemoteUniqueId = thumb?.file?.remote?.uniqueId,
                    virtualParentId = getAndEnsureVirtualFolder(message.id, caption),
                    isSecure = isSecureFolder,
                    isEncrypted = isEncrypted
                )
            }
            is TdApi.MessageVoiceNote -> {
                DriveItemEntity(message.id, "Voice_${message.id}.ogg", content.voiceNote.voice.expectedSize, "audio/ogg", content.voiceNote.voice.id, chatId, false, localPath = content.voiceNote.voice.local.path.takeIf { it.isNotEmpty() }, createdAt = message.date.toLong() * 1000, virtualParentId = "0", isSecure = isSecureFolder, isEncrypted = isSecureFolder, remoteUniqueId = content.voiceNote.voice.remote.uniqueId)
            }
            is TdApi.MessageVideoNote -> {
                DriveItemEntity(message.id, "VideoNote_${message.id}.mp4", content.videoNote.video.expectedSize, "video/mp4", content.videoNote.video.id, chatId, false, localPath = content.videoNote.video.local.path.takeIf { it.isNotEmpty() }, createdAt = message.date.toLong() * 1000, virtualParentId = "0", isSecure = isSecureFolder, isEncrypted = isSecureFolder, remoteUniqueId = content.videoNote.video.remote.uniqueId)
            }
            else -> null
        }
    }

    private fun getAndEnsureVirtualFolder(messageId: Long, caption: String): String {
        val mappedId = currentManifest.fileMappings[messageId.toString()]
        val tagId = parseVirtualFolderTag(caption)
        val finalId = mappedId ?: tagId ?: "0"
        
        if (finalId != "0" && !currentManifest.virtualFolders.containsKey(finalId)) {
            // Check if this folder was explicitly deleted
            val deletedAt = currentManifest.deletedFolderIds[finalId]
            if (deletedAt != null) {
                return "0" // Don't recover deleted folders
            }

            // Recovered Folder Logic: Automatically create a placeholder if it's missing in manifest
            val recoveredName = "Recovered_${finalId.takeLast(6)}"
            val newFolder = VirtualFolder(
                id = finalId,
                name = recoveredName,
                parentId = "0", // Move to root for visibility
                createdAt = System.currentTimeMillis() / 1000
            )
            val updatedFolders = currentManifest.virtualFolders.toMutableMap()
            updatedFolders[finalId] = newFolder
            
            // Also update file mapping if it came from a tag
            val updatedMappings = currentManifest.fileMappings.toMutableMap()
            if (tagId != null) {
                updatedMappings[messageId.toString()] = tagId
            }
            
            currentManifest = currentManifest.copy(
                virtualFolders = updatedFolders,
                fileMappings = updatedMappings
            )
            syncVirtualFoldersToDb()
            
            // Save to cloud so other devices (Desktop) can see this recovered folder
            saveCloudManifest()
            
            Log.d("DriveRepo", "Recovered orphaned folder: $finalId ($recoveredName)")
        }
        
        return finalId
    }

    private fun processDiscoveredFolder(chat: TdApi.Chat) {
        val type = chat.type
        if (type is TdApi.ChatTypeSupergroup) {
            val isKnownSecure = currentManifest.secureFolderChatIds.contains(chat.id)
            val isPrivateGroup = !type.isChannel
            telegramClient.send(TdApi.GetSupergroup(type.supergroupId)) { sgResult ->
                if (sgResult is TdApi.Supergroup) {
                    val status = sgResult.status
                    val isCreator = status is TdApi.ChatMemberStatusCreator
                    val isSecure = isKnownSecure || (isPrivateGroup && isCreator && currentManifest.secureFolderChatIds.contains(chat.id))
                    
                    if (isCreator || status is TdApi.ChatMemberStatusAdministrator) {
                        scope.launch {
                            val existing = driveDao.getItemById(chat.id, savedMessagesChatId)
                            driveDao.insertItems(listOf(DriveItemEntity(chat.id, chat.title, 0, "folder", 0, savedMessagesChatId, true, isStarred = existing?.isStarred ?: false, createdAt = existing?.createdAt ?: System.currentTimeMillis(), isSecure = isSecure)))
                        }
                    }
                }
            }
        } else if (type is TdApi.ChatTypeBasicGroup) {
            val isKnownSecure = currentManifest.secureFolderChatIds.contains(chat.id)
            telegramClient.send(TdApi.GetBasicGroup(type.basicGroupId)) { bgResult ->
                if (bgResult is TdApi.BasicGroup) {
                    val status = bgResult.status
                    val isCreator = status is TdApi.ChatMemberStatusCreator
                    val isSecure = isKnownSecure || isCreator
                    if (isCreator || status is TdApi.ChatMemberStatusAdministrator) {
                        scope.launch {
                            val existing = driveDao.getItemById(chat.id, savedMessagesChatId)
                            driveDao.insertItems(listOf(DriveItemEntity(chat.id, chat.title, 0, "folder", 0, savedMessagesChatId, true, isStarred = existing?.isStarred ?: false, createdAt = existing?.createdAt ?: System.currentTimeMillis(), isSecure = isSecure)))
                        }
                    }
                }
            }
        }
    }

    fun createFolder(name: String) {
        telegramClient.send(TdApi.CreateNewSupergroupChat(name, false, true, "My Personal Drive Folder", null, 0, false)) { result ->
            if (result is TdApi.Chat) fetchFiles()
        }
    }

    fun createSecureFolder(name: String) {
        telegramClient.send(TdApi.CreateNewSupergroupChat(name, false, false, "My Personal Drive Secure Folder", null, 0, false)) { result ->
            if (result is TdApi.Chat) {
                val updatedSecureIds = currentManifest.secureFolderChatIds.toMutableSet()
                updatedSecureIds.add(result.id)
                currentManifest = currentManifest.copy(secureFolderChatIds = updatedSecureIds, updatedAt = System.currentTimeMillis() / 1000)
                saveCloudManifest()
                fetchFiles()
            }
        }
    }

    fun uploadFile(filePath: String, originalFileName: String, chatId: Long? = null, virtualFolderId: String? = null) {
        uploadFileInternal(filePath, originalFileName, chatId, virtualFolderId)
    }

    /** Uploads media and returns only after Telegram reports a terminal transfer state. */
    suspend fun uploadFileAndAwait(
        filePath: String,
        originalFileName: String,
        chatId: Long? = null,
        virtualFolderId: String? = null,
        onProgress: suspend (Float) -> Unit = {}
    ): String? {
        val completion = CompletableDeferred<String?>()
        uploadFileInternal(filePath, originalFileName, chatId, virtualFolderId, onProgress) { error ->
            if (!completion.isCompleted) completion.complete(error)
        }
        return completion.await()
    }

    private fun uploadFileInternal(
        filePath: String,
        originalFileName: String,
        chatId: Long? = null,
        virtualFolderId: String? = null,
        onProgress: suspend (Float) -> Unit = {},
        onComplete: ((String?) -> Unit)? = null
    ) {
        val targetChatId = chatId ?: savedMessagesChatId
        if (targetChatId == 0L) {
            onComplete?.invoke("Telegram Saved Messages is not ready.")
            return
        }
        val vfTag = if (virtualFolderId != null && virtualFolderId != "0") "[VF:$virtualFolderId]" else ""
        val sourceFile = File(filePath)
        if (!sourceFile.exists() || !sourceFile.isFile) {
            onComplete?.invoke("The selected media file is no longer available.")
            return
        }

        if (sourceFile.length() > FileUtils.MAX_FILE_SIZE) {
            if (!FileUtils.hasEnoughSpace(context, sourceFile.length())) {
                onComplete?.invoke("Not enough free space to prepare this media file.")
                return
            }
            startTransferService()
            scope.launch {
                val placeholderId = "prep_${System.currentTimeMillis()}"
                transferRepository.addTransfer(
                    0,
                    placeholderId,
                    originalFileName,
                    false,
                    sourceFile.length(),
                    status = context.getString(R.string.splitting_file, "")
                )
                try {
                    val parts = FileUtils.splitFile(context, sourceFile) { progress ->
                        transferRepository.updateTransferManual(
                            placeholderId,
                            progress,
                            context.getString(R.string.splitting_file_perc, (progress * 100).toInt())
                        )
                    }
                    transferRepository.removeTransfer(placeholderId)
                    if (parts.isEmpty()) {
                        onComplete?.invoke("No upload parts were created.")
                        return@launch
                    }

                    val remainingParts = java.util.concurrent.atomic.AtomicInteger(parts.size)
                    val firstError = java.util.concurrent.atomic.AtomicReference<String?>(null)
                    val groupId = FileUtils.generateSplitGroupId()
                    val partMessageIds = mutableListOf<Long>()

                    parts.forEachIndexed { index, part ->
                        val caption = "[TD_SPLIT|ID:$groupId|PART:$index/${parts.size}|NAME:$originalFileName]$vfTag"
                        uploadSinglePart(
                            filePath = part.absolutePath,
                            originalFileName = originalFileName,
                            targetChatId = targetChatId,
                            caption = caption,
                            virtualFolderId = virtualFolderId,
                            deleteSourceAfter = true,
                            onProgress = onProgress,
                            onComplete = { error ->
                                if (error != null) firstError.compareAndSet(null, error)
                                if (remainingParts.decrementAndGet() == 0) {
                                    onComplete?.invoke(firstError.get())
                                }
                            },
                            onMessageSent = { messageId ->
                                if (messageId != 0L) partMessageIds.add(messageId)
                                if (index == parts.lastIndex) {
                                    sendSplitMasterMetadata(
                                        groupId,
                                        originalFileName,
                                        sourceFile.length(),
                                        FileUtils.getMimeType(originalFileName),
                                        parts.size,
                                        virtualFolderId,
                                        isChatSecure(targetChatId),
                                        partMessageIds
                                    )
                                }
                            }
                        )
                    }
                } catch (e: Exception) {
                    transferRepository.updateTransferManual(placeholderId, 0f, context.getString(R.string.split_fail))
                    onComplete?.invoke(e.message ?: "Could not prepare the selected media file.")
                }
            }
        } else {
            val caption = if (vfTag.isNotEmpty()) "$originalFileName $vfTag" else null
            uploadSinglePart(
                filePath = filePath,
                originalFileName = originalFileName,
                targetChatId = targetChatId,
                caption = caption,
                virtualFolderId = virtualFolderId,
                onProgress = onProgress,
                onComplete = onComplete
            )
        }
    }

    private fun uploadSinglePart(
        filePath: String,
        originalFileName: String,
        targetChatId: Long,
        caption: String? = null,
        virtualFolderId: String? = null,
        deleteSourceAfter: Boolean = false,
        onProgress: suspend (Float) -> Unit = {},
        onComplete: ((String?) -> Unit)? = null,
        onMessageSent: (Long) -> Unit = {}
    ) {
        val completionReported = java.util.concurrent.atomic.AtomicBoolean(false)
        fun reportCompletion(error: String?) {
            if (completionReported.compareAndSet(false, true)) onComplete?.invoke(error)
        }

        startTransferService()
        val isSecure = isChatSecure(targetChatId) || (virtualFolderId != null && isVirtualFolderSecure(virtualFolderId))
        val password = secureSessionManager.decryptedPassword.value
        if (isSecure && password == null) {
            scope.launch(Dispatchers.Main) { Toast.makeText(context, context.getString(R.string.unlock_to_upload), Toast.LENGTH_LONG).show() }
            reportCompletion(context.getString(R.string.unlock_to_upload))
            return
        }

        val tempId = "up_${System.nanoTime()}"
        transferRepository.enqueueTransfer(
            fileId = 0,
            remoteUniqueId = tempId,
            fileName = originalFileName,
            isDownload = false,
            totalSize = File(filePath).length(),
            localPath = if (isSecure) null else filePath
        ) {
            var finalPath = filePath
            var finalCaption = caption ?: originalFileName
            var tempEncFile: java.io.File? = null

            try {
                transferRepository.updateTransferManual(tempId, 0f, context.getString(R.string.status_waiting))

                if (isSecure && password != null) {
                    val originalFile = java.io.File(filePath)
                    tempEncFile = java.io.File(context.cacheDir, "enc_${System.nanoTime()}_${originalFile.name}")
                    encryptionManager.encryptFile(originalFile, tempEncFile, password) { progress ->
                        transferRepository.updateTransferManual(
                            tempId,
                            progress,
                            context.getString(R.string.encrypting_perc, (progress * 100).toInt()),
                            throttled = true
                        )
                    }
                    finalPath = tempEncFile.absolutePath
                    finalCaption = if (caption != null) "$caption [ENC]" else "$originalFileName [ENC]"
                    transferRepository.updateRemoteUniqueId(tempId, tempId, 0, finalPath)
                }

                telegramClient.send(
                    TdApi.SendMessage(
                        targetChatId,
                        null,
                        null,
                        null,
                        null,
                        TdApi.InputMessageDocument(
                            TdApi.InputFileLocal(finalPath),
                            null,
                            false,
                            TdApi.FormattedText(finalCaption, emptyArray())
                        )
                    )
                ) { result ->
                    if (result is TdApi.Message) {
                        onMessageSent(result.id)
                        val file = when (val content = result.content) {
                            is TdApi.MessageDocument -> content.document.document
                            is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo
                            is TdApi.MessageVideo -> content.video.video
                            is TdApi.MessageAudio -> content.audio.audio
                            else -> null
                        }

                        if (file != null) {
                            val transferUniqueId = file.remote.uniqueId.ifBlank { tempId }
                            transferRepository.updateRemoteUniqueId(tempId, transferUniqueId, file.id, finalPath) {
                                if (file.remote.isUploadingCompleted) {
                                    transferRepository.markUploadCompleted(transferUniqueId)
                                }
                            }
                            if (savedMessagesChatId != 0L && !finalCaption.contains("[TD_SPLIT|")) {
                                sendFileMetadata(result.id, originalFileName, virtualFolderId, isSecure)
                            }
                        } else {
                            transferRepository.updateTransferManual(tempId, 1.0f, TransferRepository.Status.COMPLETED)
                        }
                    } else {
                        val error = (result as? TdApi.Error)?.message ?: "Telegram rejected the upload."
                        transferRepository.updateTransferManual(
                            tempId,
                            0f,
                            context.getString(R.string.failed_with_error, error)
                        )
                    }
                }

                val terminalStatus = transferRepository.waitForCompletion(tempId, onProgress)

                try {
                    tempEncFile?.let {
                        if (it.exists()) {
                            it.delete()
                            Log.d("DriveRepo", "Cleaned up temp encrypted file: ${it.absolutePath}")
                        }
                    }
                    if (deleteSourceAfter) {
                        val partFile = java.io.File(filePath)
                        if (partFile.exists()) {
                            partFile.delete()
                            Log.d("DriveRepo", "Cleaned up source part: $filePath")
                        }
                    }
                } catch (e: Exception) {
                    Log.e("DriveRepo", "Failed to cleanup temp files", e)
                }

                fetchFiles(targetChatId)
                reportCompletion(terminalStatus.takeUnless { it == TransferRepository.Status.COMPLETED })
            } catch (e: Exception) {
                val error = e.message ?: "The Telegram upload did not complete."
                transferRepository.updateTransferManual(
                    tempId,
                    0f,
                    context.getString(R.string.failed_with_error, error)
                )
                reportCompletion(error)
                throw e
            }
        }
    }

    private fun sendFileMetadata(messageId: Long, fileName: String, virtualFolderId: String?, isEncrypted: Boolean) {
        val meta = FileMetadata(messageId, fileName, virtualFolderId, isEncrypted)
        val text = "$FILE_META_PREFIX\n\n${json.encodeToString(meta)}"
        telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
            if (result is TdApi.Message) {
                synchronized(currentManifest) {
                    val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
                    updatedFileMetaIds[messageId.toString()] = result.id
                    val updatedMappings = currentManifest.fileMappings.toMutableMap()
                    updatedMappings[messageId.toString()] = virtualFolderId ?: "0"
                    currentManifest = currentManifest.copy(
                        fileMetadataIds = updatedFileMetaIds,
                        fileMappings = updatedMappings,
                        updatedAt = System.currentTimeMillis() / 1000
                    )
                }
                saveCloudManifest()
            }
        }
    }

    private fun sendSplitMasterMetadata(groupId: String, name: String, size: Long, mime: String, parts: Int, vfId: String?, enc: Boolean, ids: List<Long>) {
        val master = SplitFileMaster(groupId, name, size, mime, parts, vfId, enc, ids)
        val text = "$FILE_META_PREFIX\n\n${json.encodeToString(master)}"
        telegramClient.send(TdApi.SendMessage(savedMessagesChatId, null, null, null, null, TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true))) { result ->
            val finalMaster = if (result is TdApi.Message) master.copy(metadataMessageId = result.id) else master
            val updatedMasters = currentManifest.splitFileMasters.toMutableMap()
            updatedMasters[groupId] = finalMaster
            currentManifest = currentManifest.copy(splitFileMasters = updatedMasters)
            saveCloudManifest()
        }
    }

    fun downloadFile(messageId: Long, chatId: Long, fileName: String) {
        startTransferService()
        telegramClient.send(TdApi.GetMessage(chatId, messageId)) { result ->
            if (result is TdApi.Message) {
                val fileId = when (val content = result.content) {
                    is TdApi.MessageDocument -> content.document.document.id
                    is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo?.id ?: 0
                    is TdApi.MessageVideo -> content.video.video.id
                    is TdApi.MessageAudio -> content.audio.audio.id
                    else -> 0
                }
                
                val remoteUniqueId = when (val content = result.content) {
                    is TdApi.MessageDocument -> content.document.document.remote.uniqueId
                    is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo?.remote?.uniqueId ?: ""
                    is TdApi.MessageVideo -> content.video.video.remote.uniqueId
                    is TdApi.MessageAudio -> content.audio.audio.remote.uniqueId
                    else -> ""
                }

                val expectedSize = when (val content = result.content) {
                    is TdApi.MessageDocument -> content.document.document.expectedSize
                    is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo?.expectedSize ?: 0L
                    is TdApi.MessageVideo -> content.video.video.expectedSize
                    is TdApi.MessageAudio -> content.audio.audio.expectedSize
                    else -> 0L
                }

                if (fileId != 0) {
                    val isEncrypted = when (val content = result.content) {
                        is TdApi.MessageDocument -> content.caption.text.contains("[ENC]")
                        is TdApi.MessagePhoto -> content.caption.text.contains("[ENC]")
                        is TdApi.MessageVideo -> content.caption.text.contains("[ENC]")
                        is TdApi.MessageAudio -> content.caption.text.contains("[ENC]")
                        else -> false
                    } || isChatSecure(chatId)
                    
                    if (isEncrypted && secureSessionManager.decryptedPassword.value == null) {
                        scope.launch(Dispatchers.Main) { Toast.makeText(context, context.getString(R.string.unlock_to_download), Toast.LENGTH_LONG).show() }
                        return@send
                    }
                    
                    transferRepository.enqueueTransfer(
                        fileId,
                        remoteUniqueId,
                        fileName,
                        true,
                        expectedSize,
                        localPath = null // Downloads don't have a reliable local path until they finish
                    ) {
                        telegramClient.send(TdApi.DownloadFile(fileId, 1, 0, 0, false))
                    }
                }
            }
        }
    }

    fun downloadForPreview(messageId: Long, chatId: Long, fileName: String) {
        downloadFile(messageId, chatId, fileName)
    }

    fun saveToPublicStorage(file: DriveItem.File) {
        val source = file.localPath?.let { java.io.File(it) } ?: return
        if (!source.exists()) return
        scope.launch(Dispatchers.IO) {
            try {
                val downloadDir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                val dest = java.io.File(downloadDir, file.name)
                if (file.isEncrypted) {
                    val password = secureSessionManager.decryptedPassword.value
                    if (password != null) {
                        encryptionManager.decryptFile(source, dest, password) { progress ->
                            // Optional: Could track this via transferRepository if it's a large file
                            // For now, let's just do it
                        }
                    }
                } else {
                    source.copyTo(dest, overwrite = true)
                }
                scope.launch(Dispatchers.Main) { Toast.makeText(context, context.getString(R.string.save_success), Toast.LENGTH_SHORT).show() }
            } catch (e: Exception) { }
        }
    }

    fun toggleStarred(item: DriveItem) {
        scope.launch { driveDao.updateStarred(item.id, item.parentChatId, !item.isStarred) }
    }

    fun renameItem(item: DriveItem, newName: String) {
        scope.launch {
            if (item is DriveItem.Folder) {
                if (item.isVirtual) {
                    val virtualId = item.virtualId ?: return@launch
                    val updatedFolders = currentManifest.virtualFolders.toMutableMap()
                    val folder = updatedFolders[virtualId] ?: return@launch
                    updatedFolders[virtualId] = folder.copy(name = newName)
                    currentManifest = currentManifest.copy(virtualFolders = updatedFolders)
                    saveCloudManifest()
                } else {
                    telegramClient.send(TdApi.SetChatTitle(item.telegramChatId, newName)) {}
                }
            } else if (item is DriveItem.File) {
                telegramClient.send(TdApi.GetMessage(item.parentChatId, item.id)) { result ->
                    if (result is TdApi.Message) {
                        val currentCaption = when (val content = result.content) {
                            is TdApi.MessageDocument -> content.caption.text
                            is TdApi.MessagePhoto -> content.caption.text
                            is TdApi.MessageVideo -> content.caption.text
                            is TdApi.MessageAudio -> content.caption.text
                            else -> ""
                        }
                        val tagRegex = Regex("\\[(ENC|TD_SPLIT|VF:|ID:|PART:|NAME:).*?\\]")
                        val tags = tagRegex.findAll(currentCaption).map { it.value }.toList()
                        val updatedTags = tags.map { tag ->
                            if (tag.startsWith("[TD_SPLIT|") && tag.contains("NAME:")) tag.replace(Regex("NAME:.*?(?=\\]|\\|)"), "NAME:$newName")
                            else tag
                        }
                        val newCaptionText = if (updatedTags.isNotEmpty()) {
                            if (updatedTags.any { it.startsWith("[TD_SPLIT") }) updatedTags.joinToString("")
                            else "$newName ${updatedTags.joinToString("")}"
                        } else newName
                        telegramClient.send(TdApi.EditMessageCaption(item.parentChatId, item.id, null, TdApi.FormattedText(newCaptionText, emptyArray()), false)) { editResult ->
                            if (editResult is TdApi.Message) scope.launch { driveDao.renameItem(item.id, item.parentChatId, newName) }
                        }
                    }
                }
            }
            driveDao.renameItem(item.id, item.parentChatId, newName)
        }
    }

    fun moveItemsToTrash(items: List<DriveItem>) {
        val keyedItems = items.mapNotNull { item ->
            val key = when (item) {
                is DriveItem.File -> fileTrashKey(item.parentChatId, item.id)
                is DriveItem.Folder -> if (item.isVirtual) {
                    item.virtualId?.let(::virtualFolderTrashKey)
                } else {
                    physicalFolderTrashKey(item.telegramChatId)
                }
            }
            key?.let { it to item }
        }
        if (keyedItems.isEmpty()) return

        scope.launch {
            val now = System.currentTimeMillis() / 1000
            synchronized(currentManifest) {
                val records = currentManifest.trashRecords.toMutableMap()
                keyedItems.forEach { (key, _) ->
                    val old = records[key] ?: TrashRecord()
                    if (old.permanentlyDeletedAt <= old.trashedAt) {
                        records[key] = old.copy(trashedAt = now, restoredAt = 0L)
                    }
                }
                currentManifest = currentManifest.copy(
                    trashRecords = records,
                    updatedAt = now
                )
                refreshActiveTrashRecords()
            }
            saveCloudManifest()
            scope.launch(Dispatchers.Main) {
                Toast.makeText(context, context.getString(R.string.moved_to_trash), Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun restoreTrashEntry(key: String) {
        scope.launch {
            val now = System.currentTimeMillis() / 1000
            synchronized(currentManifest) {
                val records = currentManifest.trashRecords.toMutableMap()
                val record = records[key] ?: return@synchronized
                if (!record.isTrashed || record.permanentlyDeletedAt >= record.trashedAt) return@synchronized
                records[key] = record.copy(restoredAt = now)
                currentManifest = currentManifest.copy(trashRecords = records, updatedAt = now)
                refreshActiveTrashRecords()
            }
            saveCloudManifest()
        }
    }

    fun permanentlyDeleteTrashEntry(entry: TrashEntry) {
        permanentlyDeleteItems(listOf(entry.item))
    }

    private fun splitPartMessageIds(file: DriveItem.File): List<Long> {
        val master = currentManifest.splitFileMasters.values.firstOrNull { master ->
            master.groupId == file.splitGroupId || file.id in master.partMessageIds
        }
        return master?.partMessageIds?.takeIf { it.isNotEmpty() }?.distinct() ?: listOf(file.id)
    }

    /**
     * Finds the per-file bookkeeping messages in Saved Messages. Older builds did not always
     * persist fileMetadataIds in the manifest, so the text-message search is a recovery path.
     * The global #TELEDRIVE_MANIFEST message is deliberately not matched here.
     */
    private suspend fun searchSavedMessages(query: String, limit: Int = 100): List<TdApi.Message> {
        if (savedMessagesChatId == 0L) return emptyList()
        return suspendCancellableCoroutine { continuation ->
            val request = TdApi.SearchChatMessages()
            request.chatId = savedMessagesChatId
            request.query = query
            request.limit = limit
            telegramClient.send(request) { result ->
                if (continuation.isActive) {
                    continuation.resume((result as? TdApi.Messages)?.messages?.toList().orEmpty())
                }
            }
        }
    }

    private suspend fun findFileMetadataMessageIds(
        targetMessageIds: Set<Long>,
        targetGroupIds: Set<String>
    ): Set<Long> {
        val foundIds = mutableSetOf<Long>()
        val matchedFileIds = mutableSetOf<Long>()
        val matchedGroupIds = mutableSetOf<String>()
        val knownFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
        targetMessageIds.forEach { id -> knownFileMetaIds[id.toString()]?.let(foundIds::add) }
        currentManifest.splitFileMasters.values
            .filter { it.groupId in targetGroupIds || it.partMessageIds.any { id -> id in targetMessageIds } }
            .forEach { master ->
                master.metadataMessageId.takeIf { it > 0L }?.let { metadataId ->
                    foundIds.add(metadataId)
                    matchedGroupIds.add(master.groupId)
                }
                matchedFileIds.addAll(master.partMessageIds.filter { it in targetMessageIds })
            }

        if (savedMessagesChatId == 0L || (targetMessageIds.isEmpty() && targetGroupIds.isEmpty())) return foundIds

        fun collectMatches(messages: List<TdApi.Message>) {
            messages.forEach { message ->
                val text = (message.content as? TdApi.MessageText)?.text?.text ?: return@forEach
                if (!text.startsWith(FILE_META_PREFIX)) return@forEach
                val jsonStart = text.indexOf('{')
                if (jsonStart < 0) return@forEach
                val payload = text.substring(jsonStart)
                val fileMeta = runCatching { json.decodeFromString<FileMetadata>(payload) }.getOrNull()
                val splitMeta = runCatching { json.decodeFromString<SplitFileMaster>(payload) }.getOrNull()
                val matchingFileId = fileMeta?.messageId?.takeIf { it in targetMessageIds }
                val matchingSplit = splitMeta?.takeIf { master ->
                    master.groupId in targetGroupIds || master.partMessageIds.any { it in targetMessageIds }
                }
                if (matchingFileId != null) {
                    foundIds.add(message.id)
                    matchedFileIds.add(matchingFileId)
                }
                if (matchingSplit != null) {
                    foundIds.add(message.id)
                    matchedGroupIds.add(matchingSplit.groupId)
                    matchedFileIds.addAll(matchingSplit.partMessageIds.filter { it in targetMessageIds })
                }
            }
        }

        // First search the metadata tag, then issue targeted searches for legacy entries that
        // were outside Telegram's first 100 indexed results and have no ID recorded in the manifest.
        collectMatches(searchSavedMessages(FILE_META_PREFIX))
        val unresolvedFileIds = targetMessageIds.filter { id ->
            id !in matchedFileIds && knownFileMetaIds[id.toString()] == null
        }
        val unresolvedGroups = targetGroupIds.filter { it !in matchedGroupIds }
        val targetedQueries = unresolvedFileIds.map { "$FILE_META_PREFIX $it" } +
            unresolvedGroups.map { "$FILE_META_PREFIX $it" }
        if (targetedQueries.isNotEmpty()) {
            val limiter = Semaphore(8)
            val results = coroutineScope {
                targetedQueries.map { query ->
                    async {
                        limiter.withPermit { searchSavedMessages(query, 20) }
                    }
                }.awaitAll()
            }
            results.forEach(::collectMatches)
        }
        return foundIds
    }

    private fun markFilesPermanentlyDeleted(files: List<DriveItem.File>, now: Long): List<Long> {
        if (files.isEmpty()) return emptyList()
        val metadataIdsToDelete = mutableSetOf<Long>()
        synchronized(currentManifest) {
            val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
            val updatedFileMappings = currentManifest.fileMappings.toMutableMap()
            val updatedSplitMasters = currentManifest.splitFileMasters.toMutableMap()
            val updatedTrashRecords = currentManifest.trashRecords.toMutableMap()

            files.forEach { file ->
                val partIds = splitPartMessageIds(file)
                partIds.forEach { messageId ->
                    updatedFileMetaIds.remove(messageId.toString())?.let(metadataIdsToDelete::add)
                    updatedFileMappings.remove(messageId.toString())
                    val key = fileTrashKey(file.parentChatId, messageId)
                    val old = updatedTrashRecords[key] ?: TrashRecord()
                    updatedTrashRecords[key] = old.copy(permanentlyDeletedAt = now)
                }
                val relatedMasters = currentManifest.splitFileMasters.values.filter { master ->
                    master.groupId == file.splitGroupId || partIds.any { it in master.partMessageIds }
                }
                relatedMasters.forEach { master ->
                    updatedSplitMasters.remove(master.groupId)?.metadataMessageId?.let(metadataIdsToDelete::add)
                }
            }

            currentManifest = currentManifest.copy(
                fileMetadataIds = updatedFileMetaIds,
                fileMappings = updatedFileMappings,
                splitFileMasters = updatedSplitMasters,
                trashRecords = updatedTrashRecords,
                updatedAt = now
            )
            refreshActiveTrashRecords()
        }
        return metadataIdsToDelete.toList()
    }

    private fun markTrashRecordPermanentlyDeleted(key: String, now: Long) {
        synchronized(currentManifest) {
            val records = currentManifest.trashRecords.toMutableMap()
            val old = records[key] ?: TrashRecord()
            records[key] = old.copy(permanentlyDeletedAt = now)
            currentManifest = currentManifest.copy(trashRecords = records, updatedAt = now)
            refreshActiveTrashRecords()
        }
    }

    fun permanentlyDeleteItems(items: List<DriveItem>, onScheduled: (() -> Unit)? = null) {
        if (items.isEmpty()) {
            onScheduled?.invoke()
            return
        }
        scope.launch {
            val now = System.currentTimeMillis() / 1000
            val physicalFolders = items.filterIsInstance<DriveItem.Folder>().filter { !it.isVirtual }
            val virtualFolders = items.filterIsInstance<DriveItem.Folder>().filter { it.isVirtual }
            val filesToDelete = items.filterIsInstance<DriveItem.File>().toMutableList()

            // A permanent physical-folder deletion also removes each file message and its manifest metadata.
            physicalFolders.forEach { folder ->
                driveDao.getItemsSync(folder.telegramChatId)
                    .filter { !it.isFolder && (it.splitGroupId == null || it.partIndex == 0) }
                    .mapNotNull { toDriveItem(it) as? DriveItem.File }
                    .forEach { filesToDelete.add(it) }
            }

            val uniqueFiles = filesToDelete.distinctBy { "${it.parentChatId}:${it.id}" }
            val messageIdsByChat = uniqueFiles.flatMap { file ->
                splitPartMessageIds(file).map { file.parentChatId to it }
            }.groupBy({ it.first }, { it.second })

            messageIdsByChat.forEach { (chatId, ids) ->
                val uniqueIds = ids.distinct().toLongArray()
                telegramClient.send(TdApi.DeleteMessages(chatId, uniqueIds, true)) {
                    scope.launch { uniqueIds.forEach { id -> driveDao.deleteItemCompletely(id, chatId) } }
                }
            }

            val targetFileMessageIds = uniqueFiles.flatMap { splitPartMessageIds(it) }.toSet()
            val targetSplitGroupIds = uniqueFiles.mapNotNull { it.splitGroupId }.toMutableSet()
            currentManifest.splitFileMasters.values
                .filter { master -> master.partMessageIds.any { it in targetFileMessageIds } }
                .forEach { targetSplitGroupIds.add(it.groupId) }
            val searchedMetadataIds = findFileMetadataMessageIds(targetFileMessageIds, targetSplitGroupIds)
            val manifestMetadataIds = markFilesPermanentlyDeleted(uniqueFiles, now)
            val metadataIdsToDelete = (searchedMetadataIds + manifestMetadataIds).distinct()
            if (metadataIdsToDelete.isNotEmpty() && savedMessagesChatId != 0L) {
                telegramClient.send(TdApi.DeleteMessages(savedMessagesChatId, metadataIdsToDelete.toLongArray(), true)) {}
            }

            physicalFolders.forEach { folder ->
                markTrashRecordPermanentlyDeleted(physicalFolderTrashKey(folder.telegramChatId), now)
                telegramClient.send(TdApi.DeleteChat(folder.telegramChatId)) {
                    scope.launch {
                        driveDao.deleteItemsByChat(folder.telegramChatId)
                        driveDao.deleteItemCompletely(folder.telegramChatId, folder.parentChatId)
                    }
                }
            }

            virtualFolders.forEach { folder ->
                folder.virtualId?.let { virtualId -> deleteVirtualFolderRecursive(virtualId) }
            }
            saveCloudManifest()
            onScheduled?.invoke()
        }
    }

    private suspend fun deleteVirtualFolderRecursive(virtualId: String) {
        val children = driveDao.getItemsByVirtualParentSync(virtualId)
        val subtreeIds = linkedSetOf<String>()
        fun collectSubtree(id: String) {
            if (!subtreeIds.add(id)) return
            currentManifest.virtualFolders.values
                .filter { it.parentId == id }
                .forEach { collectSubtree(it.id) }
        }
        collectSubtree(virtualId)
        val directChildVirtualIds = currentManifest.virtualFolders.values
            .filter { it.parentId == virtualId }
            .map { it.id }
        val mappedFileIds = currentManifest.fileMappings
            .filterValues { it in subtreeIds }
            .keys.mapNotNull { it.toLongOrNull() }
        val subtreeSplitMasters = currentManifest.splitFileMasters.values.filter { master ->
            master.virtualFolderId in subtreeIds || master.partMessageIds.any { it in mappedFileIds }
        }

        // Build the physical message list from both local Room rows and the cloud manifest.
        // Manifest mappings let cleanup still work after a reinstall before local history finishes syncing.
        val messagesByChat = mutableMapOf<Long, MutableSet<Long>>()
        children.filter { !it.isFolder }.forEach { entity ->
            messagesByChat.getOrPut(entity.parentChatId) { mutableSetOf() }.add(entity.id)
        }
        if (savedMessagesChatId != 0L) {
            val savedMessageIds = messagesByChat.getOrPut(savedMessagesChatId) { mutableSetOf() }
            savedMessageIds.addAll(mappedFileIds)
            subtreeSplitMasters.flatMap { it.partMessageIds }.forEach(savedMessageIds::add)
        }
        messagesByChat.forEach { (chatId, ids) ->
            if (ids.isNotEmpty()) telegramClient.send(TdApi.DeleteMessages(chatId, ids.toLongArray(), true)) {}
        }

        val allFileMessageIds = (mappedFileIds + children.filter { !it.isFolder }.map { it.id } +
            subtreeSplitMasters.flatMap { it.partMessageIds }).toSet()
        val metadataIdsToDelete = mutableSetOf<Long>()
        subtreeIds.forEach { id -> currentManifest.folderMetadataIds[id]?.let(metadataIdsToDelete::add) }
        allFileMessageIds.forEach { id -> currentManifest.fileMetadataIds[id.toString()]?.let(metadataIdsToDelete::add) }
        subtreeSplitMasters.mapNotNullTo(metadataIdsToDelete) { it.metadataMessageId.takeIf { id -> id != 0L } }
        metadataIdsToDelete.addAll(
            findFileMetadataMessageIds(allFileMessageIds, subtreeSplitMasters.map { it.groupId }.toSet())
        )
        if (metadataIdsToDelete.isNotEmpty() && savedMessagesChatId != 0L) {
            telegramClient.send(TdApi.DeleteMessages(savedMessagesChatId, metadataIdsToDelete.toLongArray(), true)) {}
        }

        val deletedAt = System.currentTimeMillis() / 1000
        synchronized(currentManifest) {
            val updatedFolders = currentManifest.virtualFolders.toMutableMap().apply { remove(virtualId) }
            val updatedFolderMetaIds = currentManifest.folderMetadataIds.toMutableMap().apply { remove(virtualId) }
            val updatedFileMetaIds = currentManifest.fileMetadataIds.toMutableMap()
            val updatedFileMappings = currentManifest.fileMappings.toMutableMap()
            val updatedSplitMasters = currentManifest.splitFileMasters.toMutableMap()
            val updatedTrashRecords = currentManifest.trashRecords.toMutableMap()
            val updatedDeletedIds = currentManifest.deletedFolderIds.toMutableMap().apply { put(virtualId, deletedAt) }

            allFileMessageIds.forEach { messageId ->
                updatedFileMetaIds.remove(messageId.toString())
                updatedFileMappings.remove(messageId.toString())
                val chatsForId = children.filter { !it.isFolder && it.id == messageId }.map { it.parentChatId }
                    .ifEmpty { listOf(savedMessagesChatId) }
                chatsForId.forEach { chatId ->
                    val key = fileTrashKey(chatId, messageId)
                    val old = updatedTrashRecords[key] ?: TrashRecord()
                    updatedTrashRecords[key] = old.copy(permanentlyDeletedAt = deletedAt)
                }
            }
            subtreeSplitMasters.forEach { updatedSplitMasters.remove(it.groupId) }
            subtreeIds.forEach { id ->
                val key = virtualFolderTrashKey(id)
                val old = updatedTrashRecords[key] ?: TrashRecord()
                updatedTrashRecords[key] = old.copy(permanentlyDeletedAt = deletedAt)
            }

            currentManifest = currentManifest.copy(
                virtualFolders = updatedFolders,
                folderMetadataIds = updatedFolderMetaIds,
                fileMetadataIds = updatedFileMetaIds,
                fileMappings = updatedFileMappings,
                splitFileMasters = updatedSplitMasters,
                deletedFolderIds = updatedDeletedIds,
                trashRecords = updatedTrashRecords,
                updatedAt = deletedAt
            )
            refreshActiveTrashRecords()
        }

        // Recursively remove descendants, including folders that have not yet been cached in Room.
        directChildVirtualIds.forEach { childId -> deleteVirtualFolderRecursive(childId) }

        val entity = driveDao.getVirtualFolderById(virtualId)
        if (entity != null) driveDao.deleteItemCompletely(entity.id, entity.parentChatId)
        children.forEach { child -> driveDao.deleteItemCompletely(child.id, child.parentChatId) }
    }

    fun downloadFolderContents(folder: DriveItem.Folder) {
        if (folder.isVirtual) {
            folder.virtualId?.let { downloadVirtualFolderRecursive(it) }
        } else {
            telegramClient.send(TdApi.GetChatHistory(folder.telegramChatId, 0, 0, 1000, false)) { result ->
                if (result is TdApi.Messages) {
                    result.messages.forEach { message ->
                        val fileId = when (val content = message.content) {
                            is TdApi.MessageDocument -> content.document.document.id
                            is TdApi.MessagePhoto -> content.photo.sizes.lastOrNull()?.photo?.id ?: 0
                            is TdApi.MessageVideo -> content.video.video.id
                            is TdApi.MessageAudio -> content.audio.audio.id
                            else -> 0
                        }
                        if (fileId != 0) telegramClient.send(TdApi.DownloadFile(fileId, 1, 0, 0, false))
                    }
                }
            }
        }
    }

    private fun downloadVirtualFolderRecursive(virtualId: String) {
        scope.launch {
            val children = driveDao.getItemsByVirtualParentSync(virtualId)
            children.forEach { child ->
                if (child.isFolder && child.isVirtual) {
                    child.virtualId?.let { downloadVirtualFolderRecursive(it) }
                } else if (!child.isFolder) {
                    // It's a file, initiate download
                    downloadFile(child.id, child.parentChatId, child.name)
                }
            }
        }
    }

    fun moveItems(fromChatId: Long, toChatId: Long, messageIds: List<Long>) {
        val options = TdApi.MessageSendOptions(null, false, false, false, false, 0L, false, null, 0L, 0, false)
        telegramClient.send(TdApi.ForwardMessages(toChatId, null, fromChatId, messageIds.toLongArray(), options, false, false)) { result ->
            if (result is TdApi.Messages) {
                telegramClient.send(TdApi.DeleteMessages(fromChatId, messageIds.toLongArray(), true)) {
                    scope.launch { messageIds.forEach { id -> driveDao.deleteItemCompletely(id, fromChatId) } }
                    fetchFiles(toChatId)
                }
            }
        }
    }

    fun moveFolderContentsAndDelete(fromFolderChatId: Long, toChatId: Long) {
        val options = TdApi.MessageSendOptions(null, false, false, false, false, 0L, false, null, 0L, 0, false)
        telegramClient.send(TdApi.GetChatHistory(fromFolderChatId, 0, 0, 100, false)) { result ->
            if (result is TdApi.Messages) {
                val messageIds = result.messages.map { it.id }.toLongArray()
                if (messageIds.isNotEmpty()) {
                    telegramClient.send(TdApi.ForwardMessages(toChatId, null, fromFolderChatId, messageIds, options, false, false)) { forwardResult ->
                        if (forwardResult is TdApi.Messages) {
                            telegramClient.send(TdApi.DeleteChat(fromFolderChatId)) {
                                scope.launch {
                                    driveDao.deleteItemsByChat(fromFolderChatId)
                                    driveDao.deleteItemCompletely(fromFolderChatId, savedMessagesChatId)
                                    fetchFiles(toChatId)
                                }
                            }
                        }
                    }
                } else {
                    telegramClient.send(TdApi.DeleteChat(fromFolderChatId)) {
                        scope.launch {
                            driveDao.deleteItemCompletely(fromFolderChatId, savedMessagesChatId)
                            fetchFiles(toChatId)
                        }
                    }
                }
            }
        }
    }

    fun getInternalCacheSize(): Flow<Long> = kotlinx.coroutines.flow.flow {
        // Initial emit
        emit(calculateTotalStorage())
        while (true) {
            kotlinx.coroutines.delay(10000)
            emit(calculateTotalStorage())
        }
    }

    private fun calculateTotalStorage(): Long {
        return calculateDirectorySize(context.cacheDir) + 
               calculateDirectorySize(context.filesDir) +
               (context.externalCacheDir?.let { calculateDirectorySize(it) } ?: 0L) +
               (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                   calculateDirectorySize(context.noBackupFilesDir) + calculateDirectorySize(context.codeCacheDir)
               } else 0L)
    }

    private fun calculateDirectorySize(directory: File?): Long {
        if (directory == null || !directory.exists()) return 0L
        var size: Long = 0
        try {
            val files = directory.listFiles() ?: return 0L
            for (file in files) {
                size += if (file.isDirectory) calculateDirectorySize(file) else file.length()
            }
        } catch (e: Exception) { }
        return size
    }

    fun clearDatabaseLocalPaths(onlyThumbnails: Boolean = false, onlyFiles: Boolean = false) {
        scope.launch {
            if (onlyThumbnails) driveDao.clearAllThumbnailPaths()
            else if (onlyFiles) driveDao.clearAllLocalPaths()
            else {
                driveDao.clearAllLocalPaths()
                driveDao.clearAllThumbnailPaths()
            }
        }
    }

    fun getCloudFileTypeStats(): Flow<List<DriveDao.FileTypeStat>> = driveDao.getCloudFileTypeStats()
    
    fun getTotalStorageUsed(): Flow<Long> = driveDao.getAllFiles().map { files ->
        var totalSize = 0L
        val processedGroups = mutableSetOf<String>()
        
        files.forEach { file ->
            if (file.splitGroupId == null) {
                totalSize += file.size
            } else if (!processedGroups.contains(file.splitGroupId)) {
                // Use logical total size from manifest for split files
                val master = currentManifest.splitFileMasters[file.splitGroupId]
                totalSize += master?.totalSize ?: (file.size * (file.totalParts)) // Heuristic fallback
                processedGroups.add(file.splitGroupId)
            }
        }
        totalSize
    }

    fun isChatSecure(chatId: Long): Boolean = currentManifest.secureFolderChatIds.contains(chatId)
    fun isVirtualFolderSecure(virtualId: String): Boolean = currentManifest.virtualFolders[virtualId]?.isSecure == true
    fun getVirtualFolderName(virtualId: String): String? = currentManifest.virtualFolders[virtualId]?.name
    fun getParentVirtualId(virtualId: String): String = currentManifest.virtualFolders[virtualId]?.parentId ?: "0"
    fun getSavedMessagesChatId(): Long = savedMessagesChatId

    private fun startTransferService() {
        val intent = Intent(context, com.awd.teledrive.data.service.TransferService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    private fun parseSplitMetadata(caption: String): SplitMetadata? {
        if (!caption.contains("[TD_SPLIT|")) return null
        val id = caption.substringAfter("ID:").substringBefore("|")
        val partInfo = caption.substringAfter("PART:").substringBefore("|")
        val partIndex = partInfo.substringBefore("/").toIntOrNull() ?: 0
        val totalParts = partInfo.substringAfter("/").toIntOrNull() ?: 1
        val originalName = caption.substringAfter("NAME:").substringBefore("]")
        return SplitMetadata(id, partIndex, totalParts, originalName)
    }

    private fun parseVirtualFolderTag(caption: String): String? {
        val startTag = "[VF:"
        val endTag = "]"
        val startIndex = caption.indexOf(startTag)
        if (startIndex == -1) return null
        val endIndex = caption.indexOf(endTag, startIndex)
        if (endIndex == -1) return null
        return caption.substring(startIndex + startTag.length, endIndex)
    }

    private fun cleanEncryptedFileName(fileName: String): String {
        return fileName.replace(Regex("^enc_\\d+_"), "").replace(Regex("^enc_"), "")
    }

    private data class SplitMetadata(val groupId: String, val partIndex: Int, val totalParts: Int, val originalName: String)
}
