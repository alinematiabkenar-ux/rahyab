package com.example.diagnostics

import java.util.Locale

/**
 * A2/K1: Privacy-safe flat JSON serializer/deserializer for [CarSessionRecord] lists.
 * Tolerates truncated, malformed, or partially corrupted JSON by recovering valid records
 * and skipping corrupted entries without throwing. Never emits raw GPS coordinates.
 */
internal object CarSessionJsonCodec {

    fun serializeJsonArray(list: List<CarSessionRecord>): String = buildString {
        append("[\n")
        list.forEachIndexed { idx, r ->
            if (idx > 0) append(",\n")
            append("  {")
            append("\"sessionId\":").append(q(r.sessionId))
            append(",\"startTimeMs\":").append(r.startTimeMs)
            append(",\"endTimeMs\":").append(r.endTimeMs)
            append(",\"durationMs\":").append(r.durationMs)
            append(",\"carApiLevel\":").append(r.carApiLevel)
            append(",\"topScreenClass\":").append(q(r.topScreenClass))
            append(",\"lastTemplateType\":").append(q(r.lastTemplateType))
            append(",\"lastTemplateError\":").append(r.lastTemplateError?.let { q(it) } ?: "null")
            append(",\"surfaceWidthPx\":").append(r.surfaceWidthPx)
            append(",\"surfaceHeightPx\":").append(r.surfaceHeightPx)
            append(",\"dpi\":").append(r.dpi)
            append(",\"pixelRatio\":").append(fmtNum(r.pixelRatio.toDouble()))
            append(",\"usableWidthPx\":").append(r.usableWidthPx)
            append(",\"usableHeightPx\":").append(r.usableHeightPx)
            append(",\"stableArea\":").append(q(r.stableArea))
            append(",\"visibleArea\":").append(q(r.visibleArea))
            append(",\"viewportFallbackSource\":").append(q(r.viewportFallbackSource))
            append(",\"selectedCarMapView\":").append(q(r.selectedCarMapView))
            append(",\"matchPhoneActive\":").append(r.matchPhoneActive)
            append(",\"carZoom\":").append(r.carZoom?.takeIf { it.isFinite() }?.let { fmtNum(it) } ?: "null")
            append(",\"carTilt\":").append(r.carTilt?.takeIf { it.isFinite() }?.let { fmtNum(it) } ?: "null")
            append(",\"avgDivergenceMeters\":").append(fmtNum(r.avgDivergenceMeters))
            append(",\"maxDivergenceMeters\":").append(fmtNum(r.maxDivergenceMeters))
            append(",\"avgCarApplyLagMs\":").append(r.avgCarApplyLagMs)
            append(",\"maxCarApplyLagMs\":").append(r.maxCarApplyLagMs)
            append(",\"animRestarts\":").append(r.animRestarts)
            append(",\"dupSeqDropped\":").append(r.dupSeqDropped)
            append(",\"headingOnlyPoses\":").append(r.headingOnlyPoses)
            append(",\"guardCorrections\":").append(r.guardCorrections)
            append(",\"actualClips\":").append(r.actualClips)
            append(",\"marginViolations\":").append(r.marginViolations)
            append(",\"emergencyReframes\":").append(r.emergencyReframes)
            append(",\"maxCorrectionDurationMs\":").append(r.maxCorrectionDurationMs)
            append(",\"ownerChanges\":").append(r.ownerChanges)
            append(",\"currentOwner\":").append(q(r.currentOwner))
            append(",\"ownerGeneration\":").append(r.ownerGeneration)
            append(",\"reroutesByPhone\":").append(r.reroutesByPhone)
            append(",\"reroutesByHeadless\":").append(r.reroutesByHeadless)
            append(",\"reroutesBlocked\":").append(r.reroutesBlocked)
            append(",\"gpsProfileChanges\":").append(r.gpsProfileChanges)
            append(",\"lastGpsProfile\":").append(q(r.lastGpsProfile))
            append(",\"droppedFrames\":").append(r.droppedFrames)
            append(",\"worstFrameMs\":").append(fmtNum(r.worstFrameMs.toDouble()))
            append(",\"avgFrameMs\":").append(fmtNum(r.avgFrameMs.toDouble()))
            append(",\"turnFocusEntries\":").append(r.turnFocusEntries)
            append(",\"templateFallbackCount\":").append(r.templateFallbackCount)
            append("}")
        }
        append("\n]")
    }

    fun parseJsonArray(raw: String): List<CarSessionRecord> {
        if (raw.isBlank()) return emptyList()
        val objects = runCatching { SimpleFlatJson.splitObjects(raw) }.getOrDefault(emptyList())
        return objects.mapNotNull { obj ->
            runCatching {
                val fields = SimpleFlatJson.parseObject(obj)
                val sid = fields["sessionId"]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                CarSessionRecord(
                    sessionId = sid,
                    startTimeMs = fields["startTimeMs"]?.toLongOrNull() ?: 0L,
                    endTimeMs = fields["endTimeMs"]?.toLongOrNull() ?: 0L,
                    durationMs = fields["durationMs"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L,
                    carApiLevel = fields["carApiLevel"]?.toIntOrNull() ?: 0,
                    topScreenClass = fields["topScreenClass"] ?: "—",
                    lastTemplateType = fields["lastTemplateType"] ?: "—",
                    lastTemplateError = fields["lastTemplateError"],
                    surfaceWidthPx = fields["surfaceWidthPx"]?.toIntOrNull() ?: 0,
                    surfaceHeightPx = fields["surfaceHeightPx"]?.toIntOrNull() ?: 0,
                    dpi = fields["dpi"]?.toIntOrNull() ?: 0,
                    pixelRatio = fields["pixelRatio"]?.toFloatOrNull() ?: 0f,
                    usableWidthPx = fields["usableWidthPx"]?.toIntOrNull() ?: 0,
                    usableHeightPx = fields["usableHeightPx"]?.toIntOrNull() ?: 0,
                    stableArea = fields["stableArea"] ?: "none",
                    visibleArea = fields["visibleArea"] ?: "none",
                    viewportFallbackSource = fields["viewportFallbackSource"] ?: "CONSERVATIVE_FALLBACK",
                    selectedCarMapView = fields["selectedCarMapView"] ?: "NORMAL",
                    matchPhoneActive = fields["matchPhoneActive"] == "true",
                    carZoom = fields["carZoom"]?.toDoubleOrNull()?.takeIf { it.isFinite() },
                    carTilt = fields["carTilt"]?.toDoubleOrNull()?.takeIf { it.isFinite() },
                    avgDivergenceMeters = fields["avgDivergenceMeters"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0,
                    maxDivergenceMeters = fields["maxDivergenceMeters"]?.toDoubleOrNull()?.takeIf { it.isFinite() } ?: 0.0,
                    avgCarApplyLagMs = fields["avgCarApplyLagMs"]?.toLongOrNull() ?: 0L,
                    maxCarApplyLagMs = fields["maxCarApplyLagMs"]?.toLongOrNull() ?: 0L,
                    animRestarts = fields["animRestarts"]?.toIntOrNull() ?: 0,
                    dupSeqDropped = fields["dupSeqDropped"]?.toIntOrNull() ?: 0,
                    headingOnlyPoses = fields["headingOnlyPoses"]?.toIntOrNull() ?: 0,
                    guardCorrections = fields["guardCorrections"]?.toLongOrNull() ?: 0L,
                    actualClips = fields["actualClips"]?.toLongOrNull() ?: 0L,
                    marginViolations = fields["marginViolations"]?.toLongOrNull() ?: 0L,
                    emergencyReframes = fields["emergencyReframes"]?.toLongOrNull() ?: 0L,
                    maxCorrectionDurationMs = fields["maxCorrectionDurationMs"]?.toLongOrNull() ?: 0L,
                    ownerChanges = fields["ownerChanges"]?.toIntOrNull() ?: 0,
                    currentOwner = fields["currentOwner"] ?: "NONE",
                    ownerGeneration = fields["ownerGeneration"]?.toLongOrNull() ?: 0L,
                    reroutesByPhone = fields["reroutesByPhone"]?.toIntOrNull() ?: 0,
                    reroutesByHeadless = fields["reroutesByHeadless"]?.toIntOrNull() ?: 0,
                    reroutesBlocked = fields["reroutesBlocked"]?.toIntOrNull() ?: 0,
                    gpsProfileChanges = fields["gpsProfileChanges"]?.toIntOrNull() ?: 0,
                    lastGpsProfile = fields["lastGpsProfile"] ?: "—",
                    droppedFrames = fields["droppedFrames"]?.toLongOrNull() ?: 0L,
                    worstFrameMs = fields["worstFrameMs"]?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f,
                    avgFrameMs = fields["avgFrameMs"]?.toFloatOrNull()?.takeIf { it.isFinite() } ?: 0f,
                    turnFocusEntries = fields["turnFocusEntries"]?.toIntOrNull() ?: 0,
                    templateFallbackCount = fields["templateFallbackCount"]?.toIntOrNull() ?: 0
                )
            }.getOrNull()
        }
    }

    private fun q(s: String): String = SimpleFlatJson.quote(s)
    private fun fmtNum(v: Double): String = if (v.isFinite()) String.format(Locale.US, "%.3f", v) else "0.0"
}
