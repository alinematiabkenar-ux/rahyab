package com.example.navigation

import com.example.data.packs.OsmLaneWayRecord
import com.example.data.packs.RouteOsmLaneData
import com.example.data.search.OfflinePlaceSearchEngine
import java.util.Locale
import kotlin.math.roundToInt

data class RouteCoverageSummary(
    val routeLengthMeters: Double,
    val osmLaneCoveredMeters: Double,
    val osmLaneCoveragePct: Double,
    val highConfidenceCount: Int,
    val mediumConfidenceCount: Int,
    val lowConfidenceCount: Int,
    val noLaneAdviceCount: Int,
    val totalExitsCount: Int,
    val exitsWithOsmNumberCount: Int
)

/**
 * A9: Computes per-route OSM lane/exit data coverage and builds a compact plain-text route
 * audit (< 200 KB) for Diagnostics export.
 */
object RouteAuditExporter {

    const val MAX_AUDIT_BYTES = 195_000

    fun computeCoverageSummary(
        route: OfflineRoute,
        osmData: RouteOsmLaneData?,
        hpmsThroughLanesLookup: ((RouteManeuver) -> Int?)? = null
    ): RouteCoverageSummary {
        val waysById = osmData?.waysById.orEmpty()
        var totalMeters = 0.0
        var coveredMeters = 0.0

        val shape = route.shape
        if (shape.size >= 2) {
            for (i in 0 until shape.lastIndex) {
                val segLen = OfflinePlaceSearchEngine.haversineMeters(
                    shape[i].lat, shape[i].lon, shape[i + 1].lat, shape[i + 1].lon
                )
                totalMeters += segLen
                val wayId = route.edgeWayIdsByShapeIndex[i]
                val osmWay = wayId?.let { waysById[it] }
                if (osmWay != null && hasOsmLaneMetadata(osmWay)) {
                    coveredMeters += segLen
                }
            }
        }
        if (totalMeters <= 0.0) {
            totalMeters = route.distanceMeters.coerceAtLeast(0.0)
        }
        val pct = if (totalMeters > 0.0) {
            ((coveredMeters / totalMeters) * 100.0).coerceIn(0.0, 100.0)
        } else 0.0

        var high = 0
        var med = 0
        var low = 0
        var noAdvice = 0
        var totalExits = 0
        var exitsWithOsmNum = 0

        for (maneuver in route.maneuvers) {
            if (WrongExitSuppressionHelper.isExitForkOrRampManeuver(maneuver.type)) {
                totalExits++
                val osmNode = osmData?.exitNodesByManeuverIndex?.get(maneuver.index)
                val hasOsmNumber = !osmNode?.ref.isNullOrBlank() ||
                    ((maneuver.exitInfoSource == ExitInfoSource.OSM || maneuver.exitInfoSource == ExitInfoSource.BOTH) &&
                        !maneuver.signpost?.primaryExitNumber.isNullOrBlank())
                if (hasOsmNumber) exitsWithOsmNum++
            }
            if (maneuver.lanes.isEmpty()) {
                noAdvice++
                continue
            }
            val edgeLaneCount = LaneGuidanceValidator.findApproachEdgeLaneCount(route, maneuver)
            val approachWayId = LaneGuidanceValidator.findApproachEdgeWayId(route, maneuver)
            val osmWay = approachWayId?.let { waysById[it] }
            val approachBearing = OsmLaneTagParser.computeApproachBearingDegrees(route, maneuver)
            val hasAddedExit = LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(
                route = route,
                maneuver = maneuver,
                osmWaysById = waysById
            )
            val decision = LaneGuidanceDecision.evaluate(
                maneuver = maneuver,
                edgeLaneCountBeforeManeuver = edgeLaneCount,
                hpmsThroughLanes = hpmsThroughLanesLookup?.invoke(maneuver),
                hasAddedExitLaneWithin700m = hasAddedExit,
                osmApproachWay = osmWay,
                approachBearingDeg = approachBearing
            )
            when (decision.confidence) {
                LaneConfidence.HIGH -> high++
                LaneConfidence.MEDIUM -> med++
                LaneConfidence.LOW -> low++
            }
        }

        return RouteCoverageSummary(
            routeLengthMeters = totalMeters,
            osmLaneCoveredMeters = coveredMeters,
            osmLaneCoveragePct = pct,
            highConfidenceCount = high,
            mediumConfidenceCount = med,
            lowConfidenceCount = low,
            noLaneAdviceCount = noAdvice,
            totalExitsCount = totalExits,
            exitsWithOsmNumberCount = exitsWithOsmNum
        )
    }

    fun buildAuditText(
        route: OfflineRoute,
        osmData: RouteOsmLaneData?,
        appVersionName: String,
        mapVersion: String,
        extrasSchemaVersion: String?,
        dateIso: String,
        hpmsThroughLanesLookup: ((RouteManeuver) -> Int?)? = null,
        laneVoiceLogs: List<LaneVoiceLogEntry> = LaneVoiceLogStore.snapshot(),
        candidateRoutes: List<OfflineRoute> = emptyList()
    ): String {
        val coverage = computeCoverageSummary(route, osmData, hpmsThroughLanesLookup)
        val waysById = osmData?.waysById.orEmpty()
        val sb = StringBuilder()

        sb.appendLine("=== RahYab Route Audit ===")
        sb.appendLine("appVersion=$appVersionName | mapVersion=$mapVersion | extrasSchema=${extrasSchemaVersion ?: osmData?.extrasSchemaVersion ?: "unknown"} | date=$dateIso")
        sb.appendLine(
            String.format(
                Locale.US,
                "route=%s | id=%s | routingPack=%s | distance=%.0fm | maneuvers=%d",
                route.summaryLabel.ifBlank { "—" },
                route.id,
                route.routingPackCode?.uppercase(Locale.US) ?: "unknown",
                route.distanceMeters,
                route.maneuvers.size
            )
        )
        sb.appendLine()
        sb.appendLine("[Lane data coverage on this route]")
        sb.appendLine(
            String.format(
                Locale.US,
                "osmLaneCoverage=%.1f%% (%.0fm / %.0fm)",
                coverage.osmLaneCoveragePct,
                coverage.osmLaneCoveredMeters,
                coverage.routeLengthMeters
            )
        )
        sb.appendLine(
            "maneuverConfidence: HIGH=${coverage.highConfidenceCount}, MEDIUM=${coverage.mediumConfidenceCount}, LOW=${coverage.lowConfidenceCount}, NONE=${coverage.noLaneAdviceCount}"
        )
        sb.appendLine("exitsWithOsmNumber=${coverage.exitsWithOsmNumberCount}/${coverage.totalExitsCount}")
        val scoredCandidates = if (candidateRoutes.isNotEmpty()) candidateRoutes else listOf(route)
        sb.appendLine()
        sb.appendLine("[Route preference scoring (${scoredCandidates.size})]")
        scoredCandidates.forEachIndexed { idx, cand ->
            sb.appendLine(RoutePreferenceScorer.formatAuditScoreLine(idx, cand))
        }
        sb.appendLine()
        sb.appendLine("[Maneuvers]")

        val truncationMarker = "\n... [TRUNCATED: audit exceeded ${MAX_AUDIT_BYTES / 1000} KB cap]"
        val maxBodyBytes = MAX_AUDIT_BYTES - truncationMarker.toByteArray(Charsets.UTF_8).size

        for (maneuver in route.maneuvers) {
            val block = formatManeuverBlock(route, maneuver, waysById, hpmsThroughLanesLookup, laneVoiceLogs)
            val currentBytes = sb.toString().toByteArray(Charsets.UTF_8).size
            val blockBytes = block.toByteArray(Charsets.UTF_8).size
            if (currentBytes + blockBytes > maxBodyBytes) {
                sb.append(truncationMarker)
                break
            }
            sb.append(block)
        }
        val voiceHeader = "\n[Lane voice log (${laneVoiceLogs.size})]\n"
        if (sb.toString().toByteArray(Charsets.UTF_8).size + voiceHeader.toByteArray(Charsets.UTF_8).size <= maxBodyBytes) {
            sb.append(voiceHeader)
            if (laneVoiceLogs.isEmpty()) {
                sb.appendLine("No spoken lane instructions logged yet.")
            } else {
                for (entry in laneVoiceLogs) {
                    val line = "${entry.formatCompact()}\n"
                    if (sb.toString().toByteArray(Charsets.UTF_8).size + line.toByteArray(Charsets.UTF_8).size > maxBodyBytes) {
                        sb.append(truncationMarker)
                        break
                    }
                    sb.append(line)
                }
            }
        }
        return sb.toString().trimEnd()
    }

    private fun formatManeuverBlock(
        route: OfflineRoute,
        maneuver: RouteManeuver,
        waysById: Map<Long, OsmLaneWayRecord>,
        hpmsThroughLanesLookup: ((RouteManeuver) -> Int?)?,
        laneVoiceLogs: List<LaneVoiceLogEntry>
    ): String = buildString {
        val edgeLaneCount = LaneGuidanceValidator.findApproachEdgeLaneCount(route, maneuver)
        val approachWayId = LaneGuidanceValidator.findApproachEdgeWayId(route, maneuver)
        val osmWay = approachWayId?.let { waysById[it] }
        val hpmsLanes = hpmsThroughLanesLookup?.invoke(maneuver)
        val approachBearing = OsmLaneTagParser.computeApproachBearingDegrees(route, maneuver)
        val hasAddedExit = LaneGuidancePrecisionHelper.detectAddedExitLaneWithin700m(
            route = route,
            maneuver = maneuver,
            osmWaysById = waysById
        )
        val decision = if (maneuver.lanes.isNotEmpty()) {
            LaneGuidanceDecision.evaluate(
                maneuver = maneuver,
                edgeLaneCountBeforeManeuver = edgeLaneCount,
                hpmsThroughLanes = hpmsLanes,
                hasAddedExitLaneWithin700m = hasAddedExit,
                osmApproachWay = osmWay,
                approachBearingDeg = approachBearing
            )
        } else null

        val street = maneuver.streetNames.joinToString(" / ").ifBlank { maneuver.instructionEn.ifBlank { "—" } }
        append("#${maneuver.index} ${maneuver.type.name} | street=$street | dist=${maneuver.lengthMeters.roundToInt()}m")
        if (ExitGoreTimingHelper.isExitOrRampManeuver(maneuver.type)) {
            append(" | goreIdx=${maneuver.goreShapeIndex} (begin=${maneuver.beginShapeIndex})")
        }
        appendLine()

        val confText = decision?.confidence?.name ?: "NONE"
        val reasonsText = decision?.reasons?.takeIf { it.isNotEmpty() }?.joinToString(",") ?: "none"
        appendLine(
            "  laneSource=${maneuver.laneSource.name} | conf=$confText | reasons=$reasonsText | edgeLanes=${edgeLaneCount ?: "-"} | hpms=${hpmsLanes ?: "-"}"
        )

        if (maneuver.lanes.isNotEmpty()) {
            val slots = decision?.slots
            val laneDesc = maneuver.lanes.mapIndexed { idx, lane ->
                val dirs = if (lane.directions.isEmpty()) "none" else lane.directions.joinToString("+") { it.name }
                val tier = slots?.getOrNull(idx)?.tier?.name ?: lane.level.name
                val rest = if (lane.isRestrictedForCars) ":RESTRICTED" else ""
                "$idx:($dirs)[$tier$rest]"
            }.joinToString(" | ")
            appendLine("  lanes=$laneDesc")
        }

        if (approachWayId != null) {
            append("  way_id=$approachWayId")
            if (osmWay != null) {
                append(" | osm{hw=${osmWay.highway ?: "-"}, oneway=${osmWay.oneway ?: "-"}, lanes=${osmWay.lanes ?: "-"}")
                if (osmWay.lanesFwd != null || osmWay.lanesBwd != null) {
                    append(", fwd=${osmWay.lanesFwd ?: "-"}, bwd=${osmWay.lanesBwd ?: "-"}")
                }
                val tl = osmWay.turnLanes ?: osmWay.turnLanesFwd ?: osmWay.turnLanesBwd
                if (!tl.isNullOrBlank()) append(", turn=$tl")
                if (!osmWay.restrictedLanes.isNullOrBlank()) append(", restricted=${osmWay.restrictedLanes}")
                append("}")
            } else {
                append(" | osm=missing")
            }
            appendLine()
        }

        val exitSummary = WrongExitSuppressionHelper.formatExitInfoSummary(maneuver)
        if (exitSummary.isNotBlank() || maneuver.exitInfoSource != ExitInfoSource.NONE || maneuver.osmExitNodeId != null) {
            appendLine(
                "  exit=${exitSummary.ifBlank { "none" }} | exitSource=${maneuver.exitInfoSource.name} | osmNode=${maneuver.osmExitNodeId ?: "-"}"
            )
        }

        val sectionProfile = route.laneSectionProfilesByManeuverIndex[maneuver.index]
            ?: if (maneuver.lanes.isNotEmpty()) {
                LaneSectionProfiler.profileManeuver(route, maneuver, waysById)
            } else null
        if (sectionProfile != null) {
            val wDist = sectionProfile.wideningDistanceBeforeManeuverMeters?.roundToInt()?.let { "${it}m" } ?: "-"
            appendLine(
                "  wideningStatus=${sectionProfile.status.name} | wideningDist=$wDist | prevCount=${sectionProfile.previousSectionCount ?: "-"} | targetCount=${sectionProfile.targetLaneCount} | addedSide=${sectionProfile.addedSide.name}"
            )
            val secList = sectionProfile.sections.joinToString(", ") { sec ->
                "${sec.laneCount?.toString() ?: "?"}@${sec.lengthMeters.roundToInt()}m(${sec.source.name})"
            }
            appendLine("  sections=[$secList]")
        }
        val spokenWideningCues = laneVoiceLogs.filter { it.maneuverIndex == maneuver.index && it.isWideningCue }
        for (cue in spokenWideningCues) {
            val speedText = String.format(Locale.US, "%.1fm/s", cue.speedMps)
            appendLine(
                "  wideningCueSpoken=dist:${cue.distanceMeters.roundToInt()}m | speed:$speedText | mode:${cue.mode} | \"${cue.phrase}\""
            )
        }
    }

    private fun hasOsmLaneMetadata(way: OsmLaneWayRecord): Boolean =
        way.lanes != null ||
            way.lanesFwd != null ||
            way.lanesBwd != null ||
            !way.turnLanes.isNullOrBlank() ||
            !way.turnLanesFwd.isNullOrBlank() ||
            !way.turnLanesBwd.isNullOrBlank()
}
