package com.example.navigation

/**
 * Single source of truth controlling which exit signpost fields are safe to expose to drivers
 * across phone banners, junction scenes, Android Auto templates, cue builders, and TTS queues.
 *
 * Unverified proximity-only lookups ([ExitFieldSource.OSM_CORE_PROVISIONAL]) remain strictly
 * internal for diagnostics and candidate comparison — they MUST NOT surface in user-visible UI
 * or spoken instructions.
 */
object ExitSignpostSafety {

    private val INSTRUCTION_EXIT_NUM_RE = Regex("\\bexit\\s+\\d{1,4}(?:-?[A-Za-z])?\\b", RegexOption.IGNORE_CASE)

    fun isUserVisibleSource(source: ExitFieldSource): Boolean = when (source) {
        ExitFieldSource.VALHALLA,
        ExitFieldSource.OSM_BRANCH_VERIFIED,
        ExitFieldSource.ODOT_CONNECTION -> true
        ExitFieldSource.OSM_CORE_PROVISIONAL,
        ExitFieldSource.NONE -> false
    }

    /**
     * Returns only the signpost fields backed by verified routing or branch evidence.
     * Each field (`exitNumbers`, `exitBranches`, `exitTowards`, `exitNames`) is gated independently
     * by its own [SignpostProvenance] entry. Returns `null` when no user-visible field remains.
     */
    fun userVisibleSignpost(maneuver: RouteManeuver): HighwaySignpost? {
        val sp = maneuver.signpost ?: return null
        val prov = maneuver.signpostProvenance
        val numbers = if (isUserVisibleSource(prov.numberSource)) sp.exitNumbers else emptyList()
        val branches = if (isUserVisibleSource(prov.branchSource)) sp.exitBranches else emptyList()
        val towards = if (isUserVisibleSource(prov.towardsSource)) sp.exitTowards else emptyList()
        val names = if (isUserVisibleSource(prov.nameSource)) sp.exitNames else emptyList()
        val filtered = HighwaySignpost(
            exitNumbers = numbers,
            exitBranches = branches,
            exitTowards = towards,
            exitNames = names
        )
        return filtered.takeIf { it.hasContent }
    }

    fun hasProvisionalExitField(maneuver: RouteManeuver): Boolean {
        val p = maneuver.signpostProvenance
        return p.numberSource == ExitFieldSource.OSM_CORE_PROVISIONAL ||
            p.branchSource == ExitFieldSource.OSM_CORE_PROVISIONAL ||
            p.towardsSource == ExitFieldSource.OSM_CORE_PROVISIONAL ||
            p.nameSource == ExitFieldSource.OSM_CORE_PROVISIONAL
    }

    /**
     * Strips any `OSM_CORE_PROVISIONAL` fields from [maneuver.signpost] while preserving
     * authoritative Valhalla and branch-verified fields (and keeping `osmExitNodeId` / match
     * metadata internally for diagnostics).
     */
    fun stripProvisionalSignpostFields(maneuver: RouteManeuver): RouteManeuver {
        if (!hasProvisionalExitField(maneuver)) return maneuver
        val cleanSignpost = userVisibleSignpost(maneuver)
        val p = maneuver.signpostProvenance
        val cleanProv = SignpostProvenance(
            numberSource = p.numberSource.takeIf { isUserVisibleSource(it) } ?: ExitFieldSource.NONE,
            branchSource = p.branchSource.takeIf { isUserVisibleSource(it) } ?: ExitFieldSource.NONE,
            towardsSource = p.towardsSource.takeIf { isUserVisibleSource(it) } ?: ExitFieldSource.NONE,
            nameSource = p.nameSource.takeIf { isUserVisibleSource(it) } ?: ExitFieldSource.NONE,
            matchedDatasetId = p.matchedDatasetId,
            matchedRecordId = p.matchedRecordId,
            matchedConfidence = p.matchedConfidence
        )
        val hasVerifiedValhalla = listOf(
            cleanProv.numberSource,
            cleanProv.branchSource,
            cleanProv.towardsSource,
            cleanProv.nameSource
        ).any { it == ExitFieldSource.VALHALLA }
        val hasVerifiedOsm = listOf(
            cleanProv.numberSource,
            cleanProv.branchSource,
            cleanProv.towardsSource,
            cleanProv.nameSource
        ).any { it == ExitFieldSource.OSM_BRANCH_VERIFIED }
        val updatedSource = when {
            hasVerifiedValhalla && hasVerifiedOsm -> ExitInfoSource.BOTH
            hasVerifiedValhalla -> ExitInfoSource.VALHALLA
            hasVerifiedOsm -> ExitInfoSource.OSM
            else -> ExitInfoSource.NONE
        }
        return maneuver.copy(
            signpost = cleanSignpost,
            exitInfoSource = updatedSource,
            signpostProvenance = cleanProv
        )
    }

    /**
     * Returns fallback `instructionEn` text only when it will not reintroduce an unverified exit
     * number after a speculative signpost field has been stripped.
     */
    fun safeFallbackInstructionEn(maneuver: RouteManeuver): String {
        val raw = maneuver.instructionEn.trim()
        if (raw.isEmpty()) return ""
        val visNumber = userVisibleSignpost(maneuver)?.primaryExitNumber
        if (visNumber.isNullOrBlank() && INSTRUCTION_EXIT_NUM_RE.containsMatchIn(raw)) {
            return when (maneuver.type) {
                ManeuverType.EXIT_RIGHT -> "Take the exit on the right"
                ManeuverType.EXIT_LEFT -> "Take the exit on the left"
                ManeuverType.RAMP_RIGHT -> "Take the ramp on the right"
                ManeuverType.RAMP_LEFT -> "Take the ramp on the left"
                else -> "Take the exit"
            }
        }
        return raw
    }

    fun exitSidePhraseEn(type: ManeuverType): String = when (type) {
        ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT -> "on the right"
        ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT -> "on the left"
        else -> ""
    }

    fun exitSidePhraseFa(type: ManeuverType): String = when (type) {
        ManeuverType.EXIT_RIGHT, ManeuverType.RAMP_RIGHT -> "سمت راست"
        ManeuverType.EXIT_LEFT, ManeuverType.RAMP_LEFT -> "سمت چپ"
        else -> ""
    }
}
