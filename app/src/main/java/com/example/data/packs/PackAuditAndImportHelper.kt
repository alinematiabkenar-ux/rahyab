package com.example.data.packs

import android.content.Context
import android.net.Uri
import com.example.data.local.InstalledPackDao
import com.example.data.local.InstalledPackEntity
import com.example.data.local.PackInstallStatus
import com.example.data.model.UsStatesCatalog
import kotlinx.coroutines.Job
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure mechanical extraction from [StatePackManager] (R3):
 * startup pack integrity audit and zero-permission SAF local pack file import.
 */
internal object PackAuditAndImportHelper {

    suspend fun auditInstalledPacks(
        manager: StatePackManager,
        installedPackDao: InstalledPackDao,
        activeJobs: ConcurrentHashMap<String, Job>
    ) {
        SafePackImportHelper.cleanupAndRecoverOnStartup(manager.packsRootDir)
        val existing = installedPackDao.getAllOnce().associateBy { it.stateCode.lowercase() }
        for (state in UsStatesCatalog.allPackEntries) {
            val code = state.code
            val pm = manager.pmtilesFile(code)
            val vh = manager.valhallaTarFile(code)
            val db = manager.placesDbFile(code)
            val anyPresent = pm.exists() || vh.exists() || db.exists()
            val record = existing[code]

            if (!anyPresent && record == null) continue

            val pmValid = pm.exists() && manager.isValidPmtilesFile(pm)
            val vhValid = manager.hasUsableRoutingForState(code)
            val dbValid = db.exists() && manager.isValidPlacesDb(db)

            val currentStatus = record?.status?.let {
                runCatching { PackInstallStatus.valueOf(it) }.getOrNull()
            }

            if (currentStatus == PackInstallStatus.DOWNLOADING ||
                currentStatus == PackInstallStatus.PAUSED ||
                currentStatus == PackInstallStatus.QUEUED
            ) {
                if (activeJobs[code]?.isActive != true) {
                    installedPackDao.upsert(
                        record.copy(
                            status = PackInstallStatus.PAUSED.name,
                            hasPmtiles = pmValid,
                            hasValhalla = vhValid,
                            hasPlacesDb = dbValid,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
                continue
            }

            val computedStatus = when {
                pmValid && vhValid && dbValid -> {
                    val manifestEntry = manager.manifest.value?.states?.find { it.stateCode.equals(code, true) }
                    if (manifestEntry != null && record != null &&
                        MapUpdateVersionHelper.isNewerVersion(record.installedVersion, manifestEntry.version)
                    ) {
                        PackInstallStatus.UPDATE_AVAILABLE
                    } else {
                        PackInstallStatus.INSTALLED
                    }
                }
                pmValid || vhValid || dbValid -> PackInstallStatus.CORRUPTED
                else -> PackInstallStatus.NOT_DOWNLOADED
            }

            if (computedStatus == PackInstallStatus.NOT_DOWNLOADED) {
                installedPackDao.delete(code)
            } else {
                val diskBytes = manager.getStateDiskBytes(code)
                installedPackDao.upsert(
                    InstalledPackEntity(
                        stateCode = code,
                        status = computedStatus.name,
                        installedVersion = record?.installedVersion ?: "local",
                        buildVersion = record?.buildVersion ?: record?.installedVersion ?: "local",
                        availableVersion = record?.availableVersion ?: "",
                        parentStateCode = state.parentStateCode,
                        totalBytes = record?.totalBytes?.takeIf { it > 0 } ?: diskBytes,
                        downloadedBytes = diskBytes,
                        hasPmtiles = pmValid,
                        hasValhalla = vhValid,
                        hasPlacesDb = dbValid,
                        placesSource = record?.placesSource ?: "overture+osm",
                        pmtilesSha256 = record?.pmtilesSha256.orEmpty(),
                        valhallaSha256 = record?.valhallaSha256.orEmpty(),
                        placesSha256 = record?.placesSha256.orEmpty(),
                        errorMessage = if (computedStatus == PackInstallStatus.CORRUPTED) {
                            PackArchiveAndValidation.buildMissingFilesNote(pmValid, vhValid, dbValid)
                        } else null,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
        if (manager.hasAnyValidValhallaTiles()) {
            manager.cleanupLegacyUnifiedValhallaTilesOnce()
        }
        manager.notifyPacksChangedInternal()
    }

    suspend fun importLocalUri(
        context: Context,
        manager: StatePackManager,
        stateCode: String,
        uri: Uri,
        displayName: String?,
        language: com.example.i18n.AppLanguage = com.example.i18n.AppLanguage.ENGLISH
    ): Result<String> {
        val code = stateCode.lowercase()
        val effectiveName = displayName ?: uri.lastPathSegment ?: ""
        return try {
            val targets = SafePackImportHelper.ImportTargets(
                stateDir = manager.stateDir(code),
                pmtilesFile = manager.pmtilesFile(code),
                valhallaTarFile = manager.valhallaTarFile(code),
                placesDbFile = manager.placesDbFile(code),
                extrasDbFile = manager.extrasDbFile(code),
                onTarReplaced = { manager.clearStateExtractedTiles(code) },
                onPlacesDbReplaced = { dbFile -> manager.scheduleBackgroundPlacesIndexing(code, dbFile) }
            )
            val incomingSize = SafePackImportHelper.queryUriSizeBytes(context, uri)
            val input = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalArgumentException("Cannot open selected file"))
            val res = input.use { stream ->
                SafePackImportHelper.importStreamForState(
                    stateCode = code,
                    displayName = effectiveName,
                    stream = stream,
                    targets = targets,
                    incomingSizeBytes = incomingSize,
                    language = language
                )
            }
            if (res.isSuccess) {
                manager.auditInstalledPacks()
            }
            res.map { displayName ?: it }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
