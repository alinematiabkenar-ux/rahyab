package com.example.car

import java.util.Locale
import kotlin.math.abs

enum class PhoneViewportSource(val code: String) {
    LIVE("LIVE"),
    CACHED("CACHED"),
    ESTIMATED("ESTIMATED")
}

enum class ViewportFallbackSource(val code: String) {
    HOST_STABLE_AND_VISIBLE("HOST_STABLE_AND_VISIBLE"),
    HOST_STABLE_ONLY("HOST_STABLE_ONLY"),
    HOST_VISIBLE_ONLY("HOST_VISIBLE_ONLY"),
    CONSERVATIVE_FALLBACK("CONSERVATIVE_FALLBACK")
}

data class RectBoundsSummary(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0,
    val valid: Boolean = false
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    fun formatCompact(): String = if (!valid) "none" else "${width}x${height} [$left,$top,$right,$bottom]"
}

data class EdgeClearancesDp(
    val topDp: Float = Float.POSITIVE_INFINITY,
    val bottomDp: Float = Float.POSITIVE_INFINITY,
    val leftDp: Float = Float.POSITIVE_INFINITY,
    val rightDp: Float = Float.POSITIVE_INFINITY
) {
    val hasValues: Boolean get() = topDp.isFinite() && bottomDp.isFinite() && leftDp.isFinite() && rightDp.isFinite()
    val minDp: Float get() = if (hasValues) minOf(topDp, bottomDp, leftDp, rightDp) else Float.NaN
    fun formatCompact(): String = if (!hasValues) "—" else String.format(
        Locale.US, "T=%.1f B=%.1f L=%.1f R=%.1f dp", topDp, bottomDp, leftDp, rightDp
    )
}

data class DisplayViewDiag(
    val mapWidthPx: Int = 0,
    val mapHeightPx: Int = 0,
    val usableWidthPx: Int = 0,
    val usableHeightPx: Int = 0,
    val pixelRatio: Float = 0f,
    val orientation: String = "—",
    val zoom: Double = Double.NaN,
    val tilt: Double = Double.NaN,
    val bearing: Double = Double.NaN,
    val visibleForwardMeters: Double = Double.NaN,
    val markerScreenX: Float = Float.NaN,
    val markerScreenY: Float = Float.NaN,
    val markerUsablePctX: Float = Float.NaN,
    val markerUsablePctY: Float = Float.NaN,
    val minClearance: EdgeClearancesDp = EdgeClearancesDp(),
    val laneOverlayVisible: Boolean = false,
    val laneEffectiveMinZoom: Float = 15.0f,
    val avgFrameMs: Float = 0f,
    val maxFrameMs: Float = 0f,
    val droppedFrames: Long = 0L
)

data class CarViewDiagnosticsSnapshot(
    val phone: DisplayViewDiag = DisplayViewDiag(),
    val car: DisplayViewDiag = DisplayViewDiag(),
    val carConnected: Boolean = false,
    val stableArea: RectBoundsSummary = RectBoundsSummary(),
    val visibleArea: RectBoundsSummary = RectBoundsSummary(),
    val viewportFallbackSource: ViewportFallbackSource = ViewportFallbackSource.CONSERVATIVE_FALLBACK,
    val selectedCarMapView: CarMapView = CarMapView.NORMAL,
    val matchPhoneActive: Boolean = false,
    val phoneViewportSource: PhoneViewportSource = PhoneViewportSource.ESTIMATED,
    val turnFocusStage: String = "NONE",
    val forwardDistanceDiffPct: Double = Double.NaN,
    val markerClippingEvents: Long = 0L,
    val visibilityCorrectionsPerMin: Int = 0,
    val maxCorrectionDurationMs: Long = 0L,
    val projectionMaxErrorPx: Float = Float.NaN,
    val projectionAvgErrorPx: Float = Float.NaN,
    val projectionSampleCount: Int = 0
)

/**
 * V8: Bounded, privacy-safe in-memory telemetry store for the "Car view" diagnostics section.
 * Never stores or exports raw geographic coordinates (lat/lon).
 */
object CarViewDiagnosticsStore {
    private const val MAX_CORRECTION_TIMESTAMPS = 256
    private const val WINDOW_MS = 60_000L
    private const val FRAME_DROP_THRESHOLD_MS = 24f

    private val lock = Any()
    @Volatile
    private var snapshot = CarViewDiagnosticsSnapshot()

    private val correctionTimestamps = LongArray(MAX_CORRECTION_TIMESTAMPS)
    private var correctionCount = 0
    private var correctionHead = 0

    private var projErrorSumPx = 0.0
    private var projErrorCount = 0
    private var projMaxErrorPx = 0f

    private var phoneFrameSumMs = 0.0
    private var phoneFrameSamples = 0
    private var carFrameSumMs = 0.0
    private var carFrameSamples = 0

    fun snapshot(nowMs: Long = monotonicMs()): CarViewDiagnosticsSnapshot = synchronized(lock) {
        val perMin = countCorrectionsInWindowLocked(nowMs)
        val cur = snapshot
        val diffPct = computeForwardDiffPct(cur.phone.visibleForwardMeters, cur.car.visibleForwardMeters)
        cur.copy(
            visibilityCorrectionsPerMin = perMin,
            forwardDistanceDiffPct = diffPct
        )
    }

    fun updatePhoneViewport(
        widthPx: Int,
        heightPx: Int,
        usableWidthPx: Int,
        usableHeightPx: Int,
        pixelRatio: Float,
        source: PhoneViewportSource = PhoneViewportSource.LIVE
    ) = synchronized(lock) {
        val orient = if (widthPx > heightPx) "Landscape" else "Portrait"
        snapshot = snapshot.copy(
            phone = snapshot.phone.copy(
                mapWidthPx = widthPx,
                mapHeightPx = heightPx,
                usableWidthPx = usableWidthPx,
                usableHeightPx = usableHeightPx,
                pixelRatio = pixelRatio,
                orientation = orient
            ),
            phoneViewportSource = source
        )
    }

    fun updatePhoneViewportSource(source: PhoneViewportSource) = synchronized(lock) {
        snapshot = snapshot.copy(phoneViewportSource = source)
    }

    fun updatePhoneCamera(
        zoom: Double,
        tilt: Double,
        bearing: Double,
        visibleForwardMeters: Double,
        turnFocusStage: String,
        laneOverlayVisible: Boolean,
        laneEffectiveMinZoom: Float
    ) = synchronized(lock) {
        snapshot = snapshot.copy(
            phone = snapshot.phone.copy(
                zoom = zoom,
                tilt = tilt,
                bearing = bearing,
                visibleForwardMeters = visibleForwardMeters,
                laneOverlayVisible = laneOverlayVisible,
                laneEffectiveMinZoom = laneEffectiveMinZoom
            ),
            turnFocusStage = turnFocusStage
        )
    }

    fun updateCarViewport(
        widthPx: Int,
        heightPx: Int,
        usableWidthPx: Int,
        usableHeightPx: Int,
        pixelRatio: Float,
        stableArea: RectBoundsSummary,
        visibleArea: RectBoundsSummary,
        fallbackSource: ViewportFallbackSource
    ) = synchronized(lock) {
        val orient = if (widthPx > heightPx) "Landscape" else "Portrait"
        snapshot = snapshot.copy(
            carConnected = widthPx > 0 && heightPx > 0,
            car = snapshot.car.copy(
                mapWidthPx = widthPx,
                mapHeightPx = heightPx,
                usableWidthPx = usableWidthPx,
                usableHeightPx = usableHeightPx,
                pixelRatio = pixelRatio,
                orientation = orient
            ),
            stableArea = stableArea,
            visibleArea = visibleArea,
            viewportFallbackSource = fallbackSource
        )
    }

    fun onCarDisconnected() = synchronized(lock) {
        snapshot = snapshot.copy(carConnected = false)
    }

    fun updateCarCamera(
        selectedCarMapView: CarMapView,
        matchPhoneActive: Boolean,
        phoneViewportSource: PhoneViewportSource,
        zoom: Double,
        tilt: Double,
        bearing: Double,
        visibleForwardMeters: Double,
        turnFocusStage: String,
        laneOverlayVisible: Boolean,
        laneEffectiveMinZoom: Float
    ) = synchronized(lock) {
        snapshot = snapshot.copy(
            selectedCarMapView = selectedCarMapView,
            matchPhoneActive = matchPhoneActive,
            phoneViewportSource = phoneViewportSource,
            turnFocusStage = turnFocusStage,
            car = snapshot.car.copy(
                zoom = zoom,
                tilt = tilt,
                bearing = bearing,
                visibleForwardMeters = visibleForwardMeters,
                laneOverlayVisible = laneOverlayVisible,
                laneEffectiveMinZoom = laneEffectiveMinZoom
            )
        )
    }

    fun recordMarkerScreenState(
        isCar: Boolean,
        screenX: Float,
        screenY: Float,
        usablePctX: Float,
        usablePctY: Float,
        topClearanceDp: Float,
        bottomClearanceDp: Float,
        leftClearanceDp: Float,
        rightClearanceDp: Float,
        clipped: Boolean
    ) = synchronized(lock) {
        val target = if (isCar) snapshot.car else snapshot.phone
        val prev = target.minClearance
        val merged = EdgeClearancesDp(
            topDp = minOf(prev.topDp, topClearanceDp),
            bottomDp = minOf(prev.bottomDp, bottomClearanceDp),
            leftDp = minOf(prev.leftDp, leftClearanceDp),
            rightDp = minOf(prev.rightDp, rightClearanceDp)
        )
        val updated = target.copy(
            markerScreenX = screenX,
            markerScreenY = screenY,
            markerUsablePctX = usablePctX,
            markerUsablePctY = usablePctY,
            minClearance = merged
        )
        snapshot = snapshot.copy(
            phone = if (isCar) snapshot.phone else updated,
            car = if (isCar) updated else snapshot.car,
            markerClippingEvents = snapshot.markerClippingEvents + if (clipped) 1L else 0L
        )
    }

    fun recordVisibilityCorrection(durationMs: Long, nowMs: Long = monotonicMs()) = synchronized(lock) {
        correctionTimestamps[correctionHead] = nowMs
        correctionHead = (correctionHead + 1) % MAX_CORRECTION_TIMESTAMPS
        if (correctionCount < MAX_CORRECTION_TIMESTAMPS) correctionCount++
        val maxDur = maxOf(snapshot.maxCorrectionDurationMs, durationMs.coerceAtLeast(0L))
        snapshot = snapshot.copy(maxCorrectionDurationMs = maxDur)
    }

    fun recordProjectionErrorSample(errorPx: Float) = synchronized(lock) {
        if (!errorPx.isFinite() || errorPx < 0f) return@synchronized
        projErrorSumPx += errorPx
        projErrorCount++
        if (errorPx > projMaxErrorPx) projMaxErrorPx = errorPx
        snapshot = snapshot.copy(
            projectionMaxErrorPx = projMaxErrorPx,
            projectionAvgErrorPx = (projErrorSumPx / projErrorCount).toFloat(),
            projectionSampleCount = projErrorCount
        )
    }

    fun recordFrameTiming(isCar: Boolean, frameIntervalMs: Float) = synchronized(lock) {
        if (!frameIntervalMs.isFinite() || frameIntervalMs <= 0f || frameIntervalMs > 500f) return@synchronized
        val dropped = if (frameIntervalMs > FRAME_DROP_THRESHOLD_MS) 1L else 0L
        if (isCar) {
            carFrameSumMs += frameIntervalMs
            carFrameSamples++
            val cur = snapshot.car
            snapshot = snapshot.copy(
                car = cur.copy(
                    avgFrameMs = (carFrameSumMs / carFrameSamples).toFloat(),
                    maxFrameMs = maxOf(cur.maxFrameMs, frameIntervalMs),
                    droppedFrames = cur.droppedFrames + dropped
                )
            )
        } else {
            phoneFrameSumMs += frameIntervalMs
            phoneFrameSamples++
            val cur = snapshot.phone
            snapshot = snapshot.copy(
                phone = cur.copy(
                    avgFrameMs = (phoneFrameSumMs / phoneFrameSamples).toFloat(),
                    maxFrameMs = maxOf(cur.maxFrameMs, frameIntervalMs),
                    droppedFrames = cur.droppedFrames + dropped
                )
            )
        }
    }

    fun reset() = synchronized(lock) {
        snapshot = CarViewDiagnosticsSnapshot()
        correctionCount = 0
        correctionHead = 0
        projErrorSumPx = 0.0
        projErrorCount = 0
        projMaxErrorPx = 0f
        phoneFrameSumMs = 0.0
        phoneFrameSamples = 0
        carFrameSumMs = 0.0
        carFrameSamples = 0
    }

    private fun countCorrectionsInWindowLocked(nowMs: Long): Int {
        var count = 0
        for (i in 0 until correctionCount) {
            val ts = correctionTimestamps[i]
            if (nowMs - ts in 0L..WINDOW_MS) count++
        }
        return count
    }

    private fun computeForwardDiffPct(phoneM: Double, carM: Double): Double {
        if (!phoneM.isFinite() || !carM.isFinite() || phoneM <= 1.0) return Double.NaN
        return (abs(carM - phoneM) / phoneM) * 100.0
    }

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
}
