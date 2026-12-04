package com.example.data.packs

import com.example.data.model.UsStatesCatalog
import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import java.io.File

/**
 * Pure local offline pack health diagnostics used by Android Auto and phone startup paths
 * to report specific missing or unreadable local files without making any network requests.
 */
object LocalPackHealthHelper {

    data class OfflinePackSnapshot(
        val validMapPacks: List<String>,
        val validSearchPacks: List<String>,
        val validRoutingPacks: List<String>,
        val brokenMapFiles: List<String>,
        val brokenSearchFiles: List<String>,
        val brokenRoutingFiles: List<String>
    )

    fun inspectLocalPacks(packManager: StatePackManager): OfflinePackSnapshot {
        val validMaps = mutableListOf<String>()
        val validSearch = mutableListOf<String>()
        val validRouting = mutableListOf<String>()
        val brokenMaps = mutableListOf<String>()
        val brokenSearch = mutableListOf<String>()
        val brokenRouting = mutableListOf<String>()

        val packsRoot = packManager.packsRootDir
        val existingDirCodes = packsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.map { it.name.lowercase() }
            ?.toSet()
            .orEmpty()

        for (state in UsStatesCatalog.allPackEntries) {
            val code = state.code
            val pm = File(File(packsRoot, code), "$code.pmtiles")
            val db = File(File(packsRoot, code), "${code}_places.db")
            val tar = File(File(packsRoot, code), "${code}_valhalla.tar")
            val hasExtracted = packManager.hasExtractedValhallaTilesForState(code)
            val dirPresent = code in existingDirCodes
            val anyFile = pm.exists() || db.exists() || tar.exists() || hasExtracted
            if (!dirPresent && !anyFile) continue

            val pmOk = pm.exists() && packManager.isValidPmtilesFile(pm)
            val dbOk = db.exists() && packManager.isValidPlacesDb(db)
            val routingOk = ValhallaPerStateStorage.isReadableValhallaTar(tar) || hasExtracted

            if (pmOk) validMaps += code else if (anyFile || pm.exists()) brokenMaps += pm.name
            if (dbOk) validSearch += code else if (anyFile || db.exists()) brokenSearch += db.name
            if (routingOk) validRouting += code else if (anyFile || tar.exists()) brokenRouting += tar.name
        }

        return OfflinePackSnapshot(
            validMapPacks = validMaps,
            validSearchPacks = validSearch,
            validRoutingPacks = validRouting,
            brokenMapFiles = brokenMaps,
            brokenSearchFiles = brokenSearch,
            brokenRoutingFiles = brokenRouting
        )
    }

    fun describeMissingMapMessage(
        packManager: StatePackManager,
        language: AppLanguage
    ): String? {
        val snap = inspectLocalPacks(packManager)
        if (snap.validMapPacks.isNotEmpty()) return null
        val str = stringsFor(language)
        if (snap.brokenMapFiles.isNotEmpty()) {
            return String.format(str.offlineFileUnreadableFormat, snap.brokenMapFiles.joinToString(", "))
        }
        return str.offlineFileMissingMap
    }

    fun describeMissingSearchMessage(
        packManager: StatePackManager,
        language: AppLanguage
    ): String? {
        val snap = inspectLocalPacks(packManager)
        if (snap.validSearchPacks.isNotEmpty()) return null
        val str = stringsFor(language)
        if (snap.brokenSearchFiles.isNotEmpty()) {
            return String.format(str.offlineFileUnreadableFormat, snap.brokenSearchFiles.joinToString(", "))
        }
        return str.offlineFileMissingSearch
    }

    fun describeMissingRoutingMessage(
        packManager: StatePackManager,
        language: AppLanguage
    ): String? {
        val snap = inspectLocalPacks(packManager)
        if (snap.validRoutingPacks.isNotEmpty()) return null
        val str = stringsFor(language)
        if (snap.brokenRoutingFiles.isNotEmpty()) {
            return String.format(str.offlineFileUnreadableFormat, snap.brokenRoutingFiles.joinToString(", "))
        }
        return str.offlineFileMissingRouting
    }
}
