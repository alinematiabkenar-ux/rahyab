package com.example.navigation

/**
 * Thread-safe route-stage deduplication and lifecycle tracker shared across
 * [VoiceSpeechQueue] (system TTS) and [com.example.voice.OfflineVoiceCoordinator] (built-in voice).
 */
internal class VoiceStageClaimTracker {
    private val lock = Any()
    private val queuedKeys = mutableSetOf<String>()
    private val startedKeys = mutableSetOf<String>()
    private val completedKeys = mutableSetOf<String>()
    private var lastSpokenRouteId: String? = null
    private var lastSpokenKey: String = ""
    private var lastSpokenTimeMs: Long = 0L

    fun stageKey(routeId: String?, maneuverIndex: Int?, stage: String): String? =
        if (!routeId.isNullOrBlank() && maneuverIndex != null && stage.isNotBlank()) "${routeId}_${maneuverIndex}_$stage" else null

    fun markStarted(ctx: SpeechContextTag) {
        stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k -> synchronized(lock) { startedKeys.add(k) } }
    }

    fun markCompleted(ctx: SpeechContextTag) {
        stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k ->
            synchronized(lock) { queuedKeys.remove(k); startedKeys.add(k); completedKeys.add(k) }
        }
    }

    fun markNotConsumed(ctx: SpeechContextTag) {
        stageKey(ctx.routeId, ctx.maneuverIndex, ctx.stage)?.let { k ->
            synchronized(lock) { queuedKeys.remove(k); if (k !in completedKeys) startedKeys.remove(k) }
        }
    }

    fun hasStarted(routeId: String?, maneuverIndex: Int, stage: String): Boolean =
        stageKey(routeId, maneuverIndex, stage)?.let { synchronized(lock) { it in startedKeys } } ?: false

    fun hasCompleted(routeId: String?, maneuverIndex: Int, stage: String): Boolean =
        stageKey(routeId, maneuverIndex, stage)?.let { synchronized(lock) { it in completedKeys } } ?: false

    fun tryClaim(routeId: String?, maneuverIndex: Int, stage: String, nowMs: Long): String? = synchronized(lock) {
        if (routeId != null && routeId != lastSpokenRouteId) {
            queuedKeys.clear(); startedKeys.clear(); completedKeys.clear()
            lastSpokenRouteId = routeId
        }
        val key = "${routeId.orEmpty()}_${maneuverIndex}_$stage"
        val alreadyClaimed = routeId != null && (key in queuedKeys || key in startedKeys || key in completedKeys)
        if (alreadyClaimed || (routeId == null && key == lastSpokenKey && nowMs - lastSpokenTimeMs < 7000L)) return null
        if (routeId != null) queuedKeys.add(key)
        key
    }

    fun confirmClaim(key: String, nowMs: Long) = synchronized(lock) {
        lastSpokenKey = key; lastSpokenTimeMs = nowMs
    }

    fun releaseClaim(routeId: String?, key: String) = synchronized(lock) {
        if (routeId != null) queuedKeys.remove(key)
    }

    fun recordStandalone(key: String, nowMs: Long) = synchronized(lock) {
        lastSpokenKey = key; lastSpokenTimeMs = nowMs
    }

    fun reset() = synchronized(lock) {
        lastSpokenKey = ""; lastSpokenTimeMs = 0L; lastSpokenRouteId = null
        queuedKeys.clear(); startedKeys.clear(); completedKeys.clear()
    }
}
