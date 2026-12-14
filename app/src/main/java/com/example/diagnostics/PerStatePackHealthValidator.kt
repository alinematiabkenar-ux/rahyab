package com.example.diagnostics

import android.content.Context
import com.example.data.model.UsStatesCatalog
import com.example.data.packs.PackArchiveAndValidation
import com.example.data.packs.StatePackManager
import com.example.data.packs.ValhallaPerStateStorage
import com.example.navigation.LatLon
import com.example.navigation.RoutingPackSelfTestResult
import java.io.File
import java.util.Locale

data class StatePackHealthResult(
    val stateCode: String,
    val status: PreDriveCheckStatus,
    val pmtilesOk: Boolean,
    val placesDbOk: Boolean,
    val placesRowCount: Int,
    val placesSampleQuery: String?,
    val placesSearchVerified: Boolean,
    val routingReadable: Boolean,
    val routingTestStatus: PreDriveCheckStatus,
    val routingDistanceKm: Double?,
    val extrasStatus: PreDriveCheckStatus,
    val hasIncompleteDownload: Boolean,
    val buildVersion: String,
    val issuesEn: List<String>,
    val issuesFa: List<String>
) {
    fun toCheckItem(): PreDriveCheckItem {
        val label = stateCode.uppercase(Locale.US)
        val detailEn = if (issuesEn.isEmpty()) {
            val dist = routingDistanceKm?.let { String.format(Locale.US, " (%.1f km)", it) }.orEmpty()
            val ver = buildVersion.takeIf { it.isNotBlank() && it != "local" }?.let { " • v$it" }.orEmpty()
            "PMTiles, Places ($placesRowCount rows), Routing$dist, and Extras verified$ver."
        } else {
            issuesEn.joinToString("; ")
        }
        val detailFa = if (issuesFa.isEmpty()) {
            val dist = routingDistanceKm?.let { String.format(Locale.US, " (%.1f کیلومتر)", it) }.orEmpty()
            "نقشه، مکان‌ها ($placesRowCount ردیف)، مسیریابی$dist و داده‌های تکمیلی تأیید شد."
        } else {
            issuesFa.joinToString("؛ ")
        }
        return PreDriveCheckItem(
            id = "pack_health_${stateCode.lowercase(Locale.US)}",
            titleEn = "$label Offline Pack",
            titleFa = "بسته آفلاین $label",
            status = status,
            detailEn = detailEn,
            detailFa = detailFa
        )
    }
}

data class PerStateHealthAuditSummary(
    val perState: List<StatePackHealthResult>,
    val mismatchedBuildVersions: List<String>,
    val overallCheck: PreDriveCheckItem,
    val searchSummaryCheck: PreDriveCheckItem,
    val routingSummaryCheck: PreDriveCheckItem
)

/**
 * A5: Independent per-state offline pack health validator.
 *
 * Dynamically discovers every installed or partially-present state pack without hardcoding build
 * versions, validates PMTiles, Places DB + real per-pack FTS search, Valhalla readability +
 * per-pack offline routing, optional Extras DB, and leftover partial files strictly per state.
 */
object PerStatePackHealthValidator {

    suspend fun auditAllPacks(
        context: Context,
        packManager: StatePackManager,
        referenceLocation: LatLon?,
        activeDestination: LatLon? = null,
        isNavigationActive: Boolean = false,
        runRoutingSelfTest: suspend (stateCode: String) -> RoutingPackSelfTestResult
    ): PerStateHealthAuditSummary {
        val discoveredCodes = discoverCandidatePackCodes(context.filesDir, packManager)
        val orderedCodes = prioritizePackCodes(discoveredCodes, referenceLocation, activeDestination)
        val mismatchedVersions = runCatching { packManager.getMismatchedBuildVersions() }.getOrDefault(emptyList())

        if (orderedCodes.isEmpty()) {
            return PerStateHealthAuditSummary(
                perState = emptyList(),
                mismatchedBuildVersions = mismatchedVersions,
                overallCheck = PreDriveCheckItem(
                    id = "offline_packs",
                    titleEn = "Offline Map Packs",
                    titleFa = "بسته‌های نقشه آفلاین",
                    status = PreDriveCheckStatus.FAIL,
                    detailEn = "No offline state map packs are installed.",
                    detailFa = "هیچ بسته نقشه آفلاین ایالتی نصب نشده است."
                ),
                searchSummaryCheck = PreDriveCheckItem(
                    id = "offline_search",
                    titleEn = "Offline Place Search",
                    titleFa = "جستجوی آفلاین مکان‌ها",
                    status = PreDriveCheckStatus.NOT_TESTED,
                    detailEn = "No offline Places DB installed to test.",
                    detailFa = "پایگاه داده مکان‌های آفلاین برای آزمون نصب نشده است."
                ),
                routingSummaryCheck = PreDriveCheckItem(
                    id = "offline_routing",
                    titleEn = "Offline Routing Engine",
                    titleFa = "موتور مسیریابی آفلاین",
                    status = PreDriveCheckStatus.NOT_TESTED,
                    detailEn = "No offline Valhalla routing pack installed to test.",
                    detailFa = "بسته مسیریابی آفلاین برای آزمون نصب نشده است."
                )
            )
        }

        val results = orderedCodes.map { code ->
            auditSingleState(
                packManager = packManager,
                stateCode = code,
                isNavigationActive = isNavigationActive,
                mismatchedBuildVersions = mismatchedVersions,
                runRoutingSelfTest = runRoutingSelfTest
            )
        }

        val passedCodes = results.filter { it.status == PreDriveCheckStatus.PASS }.map { it.stateCode.uppercase(Locale.US) }
        val warnCodes = results.filter { it.status == PreDriveCheckStatus.WARNING }.map { it.stateCode.uppercase(Locale.US) }
        val failedStates = results.filter { it.status == PreDriveCheckStatus.FAIL }

        val overallStatus = when {
            failedStates.isNotEmpty() -> PreDriveCheckStatus.FAIL
            warnCodes.isNotEmpty() || mismatchedVersions.isNotEmpty() -> PreDriveCheckStatus.WARNING
            else -> PreDriveCheckStatus.PASS
        }
        val overallEn = buildString {
            if (passedCodes.isNotEmpty()) append("Ready: ${passedCodes.joinToString(", ")}. ")
            if (warnCodes.isNotEmpty()) append("Warnings: ${warnCodes.joinToString(", ")}. ")
            if (failedStates.isNotEmpty()) {
                append("Failed: ${failedStates.joinToString(", ") { it.stateCode.uppercase(Locale.US) }}.")
            }
            if (mismatchedVersions.isNotEmpty()) {
                append(" Build version mismatch (${mismatchedVersions.joinToString(" vs ")}).")
            }
        }.trim()
        val overallFa = buildString {
            if (passedCodes.isNotEmpty()) append("آماده: ${passedCodes.joinToString("، ")}. ")
            if (warnCodes.isNotEmpty()) append("هشدار: ${warnCodes.joinToString("، ")}. ")
            if (failedStates.isNotEmpty()) {
                append("خطا: ${failedStates.joinToString("، ") { it.stateCode.uppercase(Locale.US) }}.")
            }
            if (mismatchedVersions.isNotEmpty()) {
                append(" ناسازگاری نسخه بسته‌ها (${mismatchedVersions.joinToString(" / ")}).")
            }
        }.trim()

        val overallCheck = PreDriveCheckItem(
            id = "offline_packs",
            titleEn = "Offline Map Packs",
            titleFa = "بسته‌های نقشه آفلاین",
            status = overallStatus,
            detailEn = overallEn,
            detailFa = overallFa
        )

        val searchPassed = results.count { it.placesDbOk && it.placesSearchVerified }
        val searchFailed = results.filter { !it.placesDbOk || !it.placesSearchVerified }
        val searchCheck = PreDriveCheckItem(
            id = "offline_search",
            titleEn = "Offline Place Search",
            titleFa = "جستجوی آفلاین مکان‌ها",
            status = if (searchFailed.isEmpty()) PreDriveCheckStatus.PASS else PreDriveCheckStatus.FAIL,
            detailEn = if (searchFailed.isEmpty()) {
                "Verified real local FTS queries in $searchPassed/${results.size} state pack(s)."
            } else {
                "Search DB failed in ${searchFailed.joinToString(", ") { it.stateCode.uppercase(Locale.US) }}."
            },
            detailFa = if (searchFailed.isEmpty()) {
                "جستجوی آفلاین در $searchPassed از ${results.size} بسته تأیید شد."
            } else {
                "پایگاه داده جستجو در ${searchFailed.joinToString("، ") { it.stateCode.uppercase(Locale.US) }} نامعتبر است."
            }
        )

        val routingFailed = results.filter { !it.routingReadable || it.routingTestStatus == PreDriveCheckStatus.FAIL }
        val routingSkipped = results.filter { it.routingReadable && it.routingTestStatus == PreDriveCheckStatus.NOT_TESTED }
        val routingStatus = when {
            routingFailed.isNotEmpty() -> PreDriveCheckStatus.FAIL
            routingSkipped.isNotEmpty() -> PreDriveCheckStatus.NOT_TESTED
            else -> PreDriveCheckStatus.PASS
        }
        val routingCheck = PreDriveCheckItem(
            id = "offline_routing",
            titleEn = "Offline Routing Engine",
            titleFa = "موتور مسیریابی آفلاین",
            status = routingStatus,
            detailEn = when {
                routingFailed.isNotEmpty() ->
                    "Routing failed in ${routingFailed.joinToString(", ") { it.stateCode.uppercase(Locale.US) }}."
                routingSkipped.isNotEmpty() ->
                    "Routing test deferred while active navigation is running (${results.size} readable pack(s))."
                else ->
                    "Verified offline route calculation in ${results.size}/${results.size} state pack(s)."
            },
            detailFa = when {
                routingFailed.isNotEmpty() ->
                    "مسیریابی در ${routingFailed.joinToString("، ") { it.stateCode.uppercase(Locale.US) }} ناموفق بود."
                routingSkipped.isNotEmpty() ->
                    "آزمون مسیریابی در حین ناوبری فعال به تعویق افتاد."
                else ->
                    "محاسبه مسیر آفلاین در ${results.size} از ${results.size} بسته تأیید شد."
            }
        )

        return PerStateHealthAuditSummary(results, mismatchedVersions, overallCheck, searchCheck, routingCheck)
    }

    private suspend fun auditSingleState(
        packManager: StatePackManager,
        stateCode: String,
        isNavigationActive: Boolean,
        mismatchedBuildVersions: List<String>,
        runRoutingSelfTest: suspend (String) -> RoutingPackSelfTestResult
    ): StatePackHealthResult {
        val code = stateCode.lowercase(Locale.US)
        val label = code.uppercase(Locale.US)
        val issuesEn = mutableListOf<String>()
        val issuesFa = mutableListOf<String>()
        var hasHardFail = false
        var hasWarning = false

        val stateDir = packManager.stateDir(code)
        val incompleteFiles = stateDir.listFiles()?.filter { f ->
            f.isFile && (f.name.endsWith(".part") || f.name.endsWith(".tmp") || f.name.endsWith(".download"))
        }.orEmpty()
        val hasIncomplete = incompleteFiles.isNotEmpty()
        if (hasIncomplete) {
            hasHardFail = true
            issuesEn += "$label: incomplete download artifacts (${incompleteFiles.joinToString { it.name }})"
            issuesFa += "$label: فایل‌های دانلود ناقص یافت شد"
        }

        val pmtilesOk = PackArchiveAndValidation.isValidPmtilesFile(packManager.pmtilesFile(code))
        if (!pmtilesOk) {
            hasHardFail = true
            issuesEn += "$label: map tiles (PMTiles) missing or corrupted"
            issuesFa += "$label: فایل نقشه PMTiles موجود نیست یا خراب است"
        }

        val placesCheck = PackSqliteHealthInspector.validatePlacesDb(packManager.placesDbFile(code))
        if (!placesCheck.valid || !placesCheck.searchVerified) {
            hasHardFail = true
            issuesEn += "$label: ${placesCheck.errorEn}"
            issuesFa += "$label: ${placesCheck.errorFa}"
        }

        val tarFile = packManager.valhallaTarFile(code)
        val routingReadable = ValhallaPerStateStorage.isReadableValhallaTar(tarFile) ||
            packManager.hasExtractedValhallaTilesForState(code)
        var routingTestStatus = PreDriveCheckStatus.NOT_TESTED
        var routingDistKm: Double? = null
        if (!routingReadable) {
            hasHardFail = true
            routingTestStatus = PreDriveCheckStatus.FAIL
            issuesEn += "$label: Valhalla routing tiles missing or unreadable"
            issuesFa += "$label: فایل‌های مسیریابی Valhalla موجود نیست یا قابل خواندن نیست"
        } else if (isNavigationActive) {
            hasWarning = true
            routingTestStatus = PreDriveCheckStatus.NOT_TESTED
            issuesEn += "$label: routing self-test skipped during active navigation"
            issuesFa += "$label: آزمون مسیریابی در زمان ناوبری فعال رد شد"
        } else {
            val res = runCatching { runRoutingSelfTest(code) }.getOrNull()
            if (res?.routeSucceeded == true) {
                routingTestStatus = PreDriveCheckStatus.PASS
                routingDistKm = (res.distanceMeters ?: 0.0) / 1000.0
            } else {
                hasHardFail = true
                routingTestStatus = PreDriveCheckStatus.FAIL
                val err = res?.routeError ?: res?.openError ?: "unavailable"
                issuesEn += "$label: routing calculation failed ($err)"
                issuesFa += "$label: محاسبه مسیر ناموفق بود ($err)"
            }
        }

        val extrasFile = packManager.extrasDbFile(code)
        val extrasStatus = when {
            !extrasFile.exists() -> {
                hasWarning = true
                issuesEn += "$label: optional Extras DB not installed"
                issuesFa += "$label: پایگاه داده تکمیلی Extras نصب نشده است"
                PreDriveCheckStatus.NOT_TESTED
            }
            PackSqliteHealthInspector.isValidSqliteFile(extrasFile) -> PreDriveCheckStatus.PASS
            else -> {
                hasHardFail = true
                issuesEn += "$label: Extras DB is corrupted"
                issuesFa += "$label: پایگاه داده تکمیلی Extras خراب است"
                PreDriveCheckStatus.FAIL
            }
        }

        val rawVer = runCatching { packManager.getRoutingPackVersion(code) }.getOrDefault("")
        val buildVer = rawVer.substringBefore('|').trim()
        if (mismatchedBuildVersions.isNotEmpty()) {
            hasWarning = true
            issuesEn += "$label: build version mismatch (${mismatchedBuildVersions.joinToString(" vs ")})"
            issuesFa += "$label: ناسازگاری نسخه بسته (${mismatchedBuildVersions.joinToString(" / ")})"
        }

        val finalStatus = when {
            hasHardFail -> PreDriveCheckStatus.FAIL
            hasWarning -> PreDriveCheckStatus.WARNING
            else -> PreDriveCheckStatus.PASS
        }
        return StatePackHealthResult(
            stateCode = code,
            status = finalStatus,
            pmtilesOk = pmtilesOk,
            placesDbOk = placesCheck.valid,
            placesRowCount = placesCheck.rowCount,
            placesSampleQuery = placesCheck.sampleQuery,
            placesSearchVerified = placesCheck.searchVerified,
            routingReadable = routingReadable,
            routingTestStatus = routingTestStatus,
            routingDistanceKm = routingDistKm,
            extrasStatus = extrasStatus,
            hasIncompleteDownload = hasIncomplete,
            buildVersion = buildVer,
            issuesEn = issuesEn,
            issuesFa = issuesFa
        )
    }

    private fun discoverCandidatePackCodes(filesDir: File, packManager: StatePackManager): Set<String> {
        val codes = linkedSetOf<String>()
        packManager.packsRootDir.listFiles()?.forEach { dir ->
            if (dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)) {
                codes.add(dir.name.lowercase(Locale.US))
            }
        }
        ValhallaPerStateStorage.valhallaTilesRootDir(filesDir).listFiles()?.forEach { dir ->
            if (dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)) {
                codes.add(dir.name.lowercase(Locale.US))
            }
        }
        return codes
    }

    internal fun prioritizePackCodes(
        codes: Set<String>,
        referenceLocation: LatLon?,
        activeDestination: LatLon?
    ): List<String> {
        val priority = linkedSetOf<String>()
        fun addMatching(pt: LatLon?) {
            if (pt == null) return
            UsStatesCatalog.allPackEntries
                .filter { it.code in codes && pt.lat in it.minLat..it.maxLat && pt.lon in it.minLon..it.maxLon }
                .forEach { priority.add(it.code) }
        }
        addMatching(referenceLocation)
        addMatching(activeDestination)
        return priority.toList() + codes.filterNot { it in priority }.sorted()
    }
}
