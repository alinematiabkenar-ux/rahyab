package com.example.diagnostics

/**
 * Display/execution surface associated with a guidance trace event.
 * Explicitly distinguishes app-rendered surfaces from Android Auto host-controlled templates.
 */
enum class GuidanceSurface {
    PHONE_SCREEN,
    ANDROID_AUTO_APP_SURFACE,
    ANDROID_AUTO_HOST_TEMPLATE,
    HEADLESS
}

/**
 * Distinct guidance pipeline events tracked separately so decision time,
 * command dispatch, rendering, template submission, and TTS callbacks are never conflated.
 */
enum class GuidanceTraceEventType {
    FOCUS_DECISION,
    CAMERA_COMMAND_SENT,
    CAMERA_MOTION,
    FIRST_RENDERED_FRAME,
    LANE_DECISION,
    DIAGRAM_PRESENTATION,
    MAP_LAYER_READY,
    PROJECTED_LANE_VISIBILITY,
    SPEECH_REQUEST,
    TTS_START,
    TTS_DONE,
    TTS_ERROR
}

/**
 * Reliability classification of a recorded event.
 * Host-controlled Android Auto templates, compositor frames, and real speaker audibility
 * cannot be verified in-process and must be marked [HOST_UNMEASURED].
 */
enum class GuidanceTraceObservation(val label: String) {
    MEASURED_APP("measured_app"),
    DECISION_ONLY("decision_only"),
    HOST_UNMEASURED("unmeasured")
}

/**
 * Privacy-safe, bounded guidance trace event.
 * Strictly contains NO raw latitude/longitude, NO destination names/addresses, and NO personal data.
 */
data class GuidanceTraceRecord(
    val seq: Long,
    val elapsedNanos: Long,
    val sessionId: String,
    val maneuverIndex: Int,
    val surface: GuidanceSurface,
    val eventType: GuidanceTraceEventType,
    val observation: GuidanceTraceObservation,
    val alongRouteDistanceM: Double? = null,
    val speedMps: Float? = null,
    val gpsAgeMs: Long? = null,
    val settingsSummary: String = "",
    val dataAvailability: String = "",
    val detail: String = ""
)

data class GuidanceTraceSnapshot(
    val enabled: Boolean = false,
    val sessionId: String = "",
    val totalRecorded: Long = 0L,
    val droppedCount: Long = 0L,
    val records: List<GuidanceTraceRecord> = emptyList()
)
