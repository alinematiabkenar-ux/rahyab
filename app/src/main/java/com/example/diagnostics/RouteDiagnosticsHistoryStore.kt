package com.example.diagnostics

import android.content.Context
import com.example.navigation.LastRouteDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * K2: Holds the most recent in-session Pre-Drive Self-Test result so the top "Copy all"
 * report includes the last pre-drive self-test verdict and timestamp.
 */
object PreDriveSelfTestHistoryStore {
    private val _lastReport = MutableStateFlow<PreDriveSelfTestReport?>(null)
    val lastReport: StateFlow<PreDriveSelfTestReport?> = _lastReport.asStateFlow()

    fun record(report: PreDriveSelfTestReport) {
        _lastReport.value = report
    }

    fun clearForTest() {
        _lastReport.value = null
    }
}

/**
 * K2/K3: Privacy-safe persisted record of a calculated route's diagnostics.
 * Never stores raw GPS coordinates, origin/destination points, or addresses.
 */
data class PersistedRouteDiagnosticsRecord(
    val timestampMs: Long,
    val routeSource: String,
    val routingPackCode: String? = null,
    val maneuverCount: Int = 0,
    val maneuversWithLaneDataCount: Int = 0,
    val shapePointsWithSpeedLimitCount: Int = 0,
    val totalShapePoints: Int = 0,
    val routingTimeMs: Long = 0L,
    val speedLimitSource: String = "none",
    val laneSource: String = "NONE",
    val exitInfoSource: String = "NONE",
    val traceMethod: String = "none",
    val traceFailureCount: Int = 0,
    val traceAttributesEnriched: Boolean = false,
    val traceStatus: String = if (traceAttributesEnriched) "ENRICHED_OK" else "FAILED",
    val traceFailureReason: String? = null,
    val sanityWarning: String? = null,
    val traceChunkCount: Int = 1,
    val traceChunkSummary: String? = null
) {
    fun toLastRouteDiagnostics(): LastRouteDiagnostics = LastRouteDiagnostics(
        maneuverCount = maneuverCount,
        maneuversWithLaneDataCount = maneuversWithLaneDataCount,
        shapePointsWithSpeedLimitCount = shapePointsWithSpeedLimitCount,
        totalShapePoints = totalShapePoints,
        routingTimeMs = routingTimeMs,
        traceAttributesEnriched = traceAttributesEnriched,
        timestampMs = timestampMs,
        routingPackCode = routingPackCode,
        sanityWarning = sanityWarning,
        routeSource = routeSource,
        speedLimitSource = speedLimitSource,
        laneSource = laneSource,
        exitInfoSource = exitInfoSource,
        traceMethod = traceMethod,
        traceFailureCount = traceFailureCount,
        traceStatus = traceStatus,
        traceFailureReason = traceFailureReason,
        traceChunkCount = traceChunkCount,
        traceChunkSummary = traceChunkSummary
    )
}

/**
 * K2: Persists the last 5 calculated routes' diagnostics to
 * `filesDir/diagnostics/last_route_diagnostics.json` (no coordinates) so route diagnostics
 * survive app restarts.
 */
object RouteDiagnosticsHistoryStore {
    const val MAX_ROUTES = 5
    private const val DIR_NAME = "diagnostics"
    private const val FILE_NAME = "last_route_diagnostics.json"

    private val lock = Any()
    private val _routes = MutableStateFlow<List<PersistedRouteDiagnosticsRecord>>(emptyList())
    val routes: StateFlow<List<PersistedRouteDiagnosticsRecord>> = _routes.asStateFlow()

    @Volatile private var loadedFromDisk = false

    fun storageFile(filesDir: File): File = File(File(filesDir, DIR_NAME), FILE_NAME)

    fun latestRoute(): PersistedRouteDiagnosticsRecord? = _routes.value.firstOrNull()

    fun ensureLoaded(context: Context): List<PersistedRouteDiagnosticsRecord> {
        if (loadedFromDisk) return _routes.value
        return loadFromFile(storageFile(context.applicationContext.filesDir))
    }

    fun loadFromFile(file: File): List<PersistedRouteDiagnosticsRecord> {
        val raw = CarSessionPersistenceWriter.readSafelySync(file)
        val parsed = if (raw.isNullOrBlank()) emptyList() else runCatching { parseJsonArray(raw) }.getOrDefault(emptyList())
        return synchronized(lock) {
            loadedFromDisk = true
            val merged = (_routes.value + parsed)
                .distinctBy { it.timestampMs to it.routingTimeMs }
                .sortedByDescending { it.timestampMs }
                .take(MAX_ROUTES)
            _routes.value = merged
            merged
        }
    }

    fun record(context: Context, diag: LastRouteDiagnostics) {
        val file = storageFile(context.applicationContext.filesDir)
        if (!loadedFromDisk) loadFromFile(file)
        recordToFile(file, diag)
    }

    fun recordToFile(file: File, diag: LastRouteDiagnostics): PersistedRouteDiagnosticsRecord {
        val cleanWarn = diag.sanityWarning?.let { AutomotiveDiagnosticsReport.sanitizeLine(it) }
        val rec = PersistedRouteDiagnosticsRecord(
            timestampMs = diag.timestampMs,
            routeSource = diag.routeSource,
            routingPackCode = diag.routingPackCode,
            maneuverCount = diag.maneuverCount,
            maneuversWithLaneDataCount = diag.maneuversWithLaneDataCount,
            shapePointsWithSpeedLimitCount = diag.shapePointsWithSpeedLimitCount,
            totalShapePoints = diag.totalShapePoints,
            routingTimeMs = diag.routingTimeMs,
            speedLimitSource = diag.speedLimitSource,
            laneSource = diag.laneSource,
            exitInfoSource = diag.exitInfoSource,
            traceMethod = diag.traceMethod,
            traceFailureCount = diag.traceFailureCount,
            traceAttributesEnriched = diag.traceAttributesEnriched,
            traceStatus = diag.traceStatus,
            traceFailureReason = diag.traceFailureReason?.let { AutomotiveDiagnosticsReport.sanitizeLine(it) },
            sanityWarning = cleanWarn,
            traceChunkCount = diag.traceChunkCount,
            traceChunkSummary = diag.traceChunkSummary?.let { AutomotiveDiagnosticsReport.sanitizeLine(it) }
        )
        val updated = synchronized(lock) {
            val next = (listOf(rec) + _routes.value).sortedByDescending { it.timestampMs }.take(MAX_ROUTES)
            _routes.value = next
            next
        }
        CarSessionPersistenceWriter.writeAtomicallySync(file, serializeJsonArray(updated))
        return rec
    }

    fun clearForTest() = synchronized(lock) {
        loadedFromDisk = false
        _routes.value = emptyList()
    }

    internal fun serializeJsonArray(list: List<PersistedRouteDiagnosticsRecord>): String = buildString {
        append("[\n")
        list.forEachIndexed { idx, r ->
            if (idx > 0) append(",\n")
            append("  {")
            append("\"timestampMs\":").append(r.timestampMs)
            append(",\"routeSource\":").append(SimpleFlatJson.quote(r.routeSource))
            append(",\"routingPackCode\":").append(r.routingPackCode?.let { SimpleFlatJson.quote(it) } ?: "null")
            append(",\"maneuverCount\":").append(r.maneuverCount)
            append(",\"maneuversWithLaneDataCount\":").append(r.maneuversWithLaneDataCount)
            append(",\"shapePointsWithSpeedLimitCount\":").append(r.shapePointsWithSpeedLimitCount)
            append(",\"totalShapePoints\":").append(r.totalShapePoints)
            append(",\"routingTimeMs\":").append(r.routingTimeMs)
            append(",\"speedLimitSource\":").append(SimpleFlatJson.quote(r.speedLimitSource))
            append(",\"laneSource\":").append(SimpleFlatJson.quote(r.laneSource))
            append(",\"exitInfoSource\":").append(SimpleFlatJson.quote(r.exitInfoSource))
            append(",\"traceMethod\":").append(SimpleFlatJson.quote(r.traceMethod))
            append(",\"traceFailureCount\":").append(r.traceFailureCount)
            append(",\"traceAttributesEnriched\":").append(r.traceAttributesEnriched)
            append(",\"traceStatus\":").append(SimpleFlatJson.quote(r.traceStatus))
            append(",\"traceFailureReason\":").append(r.traceFailureReason?.let { SimpleFlatJson.quote(it) } ?: "null")
            append(",\"sanityWarning\":").append(r.sanityWarning?.let { SimpleFlatJson.quote(it) } ?: "null")
            append(",\"traceChunkCount\":").append(r.traceChunkCount)
            append(",\"traceChunkSummary\":").append(r.traceChunkSummary?.let { SimpleFlatJson.quote(it) } ?: "null")
            append("}")
        }
        append("\n]")
    }

    internal fun parseJsonArray(raw: String): List<PersistedRouteDiagnosticsRecord> =
        SimpleFlatJson.splitObjects(raw).mapNotNull { obj ->
            val f = SimpleFlatJson.parseObject(obj)
            val ts = f["timestampMs"]?.toLongOrNull() ?: return@mapNotNull null
            val enrichedFlag = f["traceAttributesEnriched"] == "true"
            PersistedRouteDiagnosticsRecord(
                timestampMs = ts,
                routeSource = f["routeSource"] ?: "offline",
                routingPackCode = f["routingPackCode"],
                maneuverCount = f["maneuverCount"]?.toIntOrNull() ?: 0,
                maneuversWithLaneDataCount = f["maneuversWithLaneDataCount"]?.toIntOrNull() ?: 0,
                shapePointsWithSpeedLimitCount = f["shapePointsWithSpeedLimitCount"]?.toIntOrNull() ?: 0,
                totalShapePoints = f["totalShapePoints"]?.toIntOrNull() ?: 0,
                routingTimeMs = f["routingTimeMs"]?.toLongOrNull() ?: 0L,
                speedLimitSource = f["speedLimitSource"] ?: "none",
                laneSource = f["laneSource"] ?: "NONE",
                exitInfoSource = f["exitInfoSource"] ?: "NONE",
                traceMethod = f["traceMethod"] ?: "none",
                traceFailureCount = f["traceFailureCount"]?.toIntOrNull() ?: 0,
                traceAttributesEnriched = enrichedFlag,
                traceStatus = f["traceStatus"] ?: if (enrichedFlag) "ENRICHED_OK" else "FAILED",
                traceFailureReason = f["traceFailureReason"],
                sanityWarning = f["sanityWarning"],
                traceChunkCount = f["traceChunkCount"]?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                traceChunkSummary = f["traceChunkSummary"]
            )
        }
}
