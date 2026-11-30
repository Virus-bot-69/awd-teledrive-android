package com.awd.teledrive.data.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.awd.teledrive.data.secure.SecureSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.combine
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TeleDriveWorkerManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureSettings: SecureSettings
) {
    fun scheduleBackup(enabled: Boolean) {
        try {
            val workManager = WorkManager.getInstance(context)
            if (!enabled) {
                workManager.cancelUniqueWork(BACKUP_PERIODIC_WORK_NAME)
                // Cancel only automatic one-off scans. A user-started Backup Now must continue
                // even if Auto Backup is switched off while it is running.
                workManager.cancelAllWorkByTag(AUTOMATIC_BACKUP_TAG)
                return
            }

            val isWifiOnly = secureSettings.getBoolean("backup_wifi_only", true)
            val networkType = if (isWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val backupRequest = PeriodicWorkRequestBuilder<MediaBackupWorker>(15, TimeUnit.MINUTES)
                .addTag(PERIODIC_BACKUP_TAG)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(networkType)
                        .build()
                )
                .build()

            workManager.enqueueUniquePeriodicWork(
                BACKUP_PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                backupRequest
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /** Manual Backup Now works whether Auto Backup is enabled or not. */
    fun triggerOneTimeBackup() = enqueueOnDemandBackup(manual = true)

    /** Called after MediaStore reports a new or changed media item. */
    fun triggerAutomaticBackup() = enqueueOnDemandBackup(manual = false)

    private fun enqueueOnDemandBackup(manual: Boolean) {
        try {
            val isWifiOnly = secureSettings.getBoolean("backup_wifi_only", true)
            val networkType = if (isWifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
            val tagPrefix = if (manual) MANUAL_BACKUP_TAG_PREFIX else AUTOMATIC_BACKUP_TAG_PREFIX
            val request = OneTimeWorkRequestBuilder<MediaBackupWorker>()
                .addTag(if (manual) MANUAL_BACKUP_TAG else AUTOMATIC_BACKUP_TAG)
                .addTag("$tagPrefix${System.currentTimeMillis()}")
                .setInputData(
                    workDataOf(
                        "manual" to manual,
                        "requestedAt" to System.currentTimeMillis()
                    )
                )
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(networkType)
                        .build()
                )
                .build()

            val uniqueWorkName = if (manual) MANUAL_BACKUP_WORK_NAME else BACKUP_ON_DEMAND_WORK_NAME
            WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueWorkName,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun scheduleCoreRefresh() {
        val refreshRequest = PeriodicWorkRequestBuilder<BackupWorker>(6, TimeUnit.HOURS)
            .build()

        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "core_refresh_worker",
            ExistingPeriodicWorkPolicy.KEEP,
            refreshRequest
        )
    }

    fun getBackupWorkInfo(): kotlinx.coroutines.flow.Flow<List<WorkInfo>> {
        val workManager = WorkManager.getInstance(context)
        return combine(
            workManager.getWorkInfosForUniqueWorkFlow(MANUAL_BACKUP_WORK_NAME),
            workManager.getWorkInfosForUniqueWorkFlow(BACKUP_ON_DEMAND_WORK_NAME),
            workManager.getWorkInfosForUniqueWorkFlow(BACKUP_PERIODIC_WORK_NAME)
        ) { manual, onDemand, periodic ->
            (manual + onDemand + periodic).distinctBy { it.id }
        }
    }

    companion object {
        private const val BACKUP_PERIODIC_WORK_NAME = "media_backup_worker"
        private const val BACKUP_ON_DEMAND_WORK_NAME = "media_backup_on_demand"
        private const val MANUAL_BACKUP_WORK_NAME = "media_backup_manual"
        const val MANUAL_BACKUP_TAG = "manual_media_backup"
        const val MANUAL_BACKUP_TAG_PREFIX = "manual_media_backup_"
        private const val AUTOMATIC_BACKUP_TAG = "automatic_media_backup"
        private const val AUTOMATIC_BACKUP_TAG_PREFIX = "automatic_media_backup_"
        private const val PERIODIC_BACKUP_TAG = "periodic_media_backup"
    }
}
