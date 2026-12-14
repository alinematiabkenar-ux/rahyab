package com.example.car

import java.util.Locale
import kotlin.math.abs

enum class PhoneViewportSource(val code: String) { LIVE("LIVE"), CACHED("CACHED"), ESTIMATED("ESTIMATED") }

enum class ViewportFallbackSource(val code: String) {
    HOST_STABLE_AND_VISIBLE("HOST_STABLE_AND_VISIBLE"),
    HOST_STABLE_ONLY("HOST_STABLE_ONLY"),
    HOST_VISIBLE_ONLY("HOST_VISIBLE_ONLY"),
    CONSERVATIVE_FALLBACK("CONSERVATIVE_FALLBACK")
}

enum class MeasurementSource(val code: String) {
    RUNTIME_DEVICE("RUNTIME_DEVICE"),
    SIMULATED_TEST("SIMULATED_TEST")
}

data class RectBoundsSummary(
    val left: Int = 0, val top: Int = 0, val right: Int = 0, val bottom: Int = 0, val valid: Boolean = false
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    fun formatCompact(): String = if (!valid) "none" else "${width}x${height} [$left,$top,$right,$bottom]"
}

data class EdgeClearancesDp(
    val topDp: Float = Float.POSITIVE_INFINITY, val bottomDp: Float = Float.POSITIVE_INFINITY,
    val leftDp: Float = Float.POSITIVE_INFINITY, val rightDp: Float = Float.POSITIVE_INFINITY
) {
    val hasValues: Boolean get() = topDp.isFinite() && bottomDp.isFinite() && leftDp.isFinite() && rightDp.isFinite()
    val minDp: Float get() = if (hasValues) minOf(topDp, bottomDp, leftDp, rightDp) else Float.NaN
    fun formatCompact(): String = if (!hasValues) "—" else String.format(
        Locale.US, "T=%.1f B=%.1f L=%.1f R=%.1f dp", topDp, bottomDp, leftDp, rightDp
    )
}

/** Separated per-display visibility telemetry (predicted vs actual, margin vs true clip). */
data class VisibilityDisplayStats(
    val predictedUnsafeCandidates: Long = 0L,
    val preventedUnsafeFrames: Long = 0L,
    val actualMarkerClippingEvents: Long = 0L,
    val actualSafetyMarginViolations: Long = 0L,
    val emergencyCorrections: Long = 0L,
    val correctionsPerMin: Int = 0,
    val maxCorrectionDurationMs: Long = 0L,
    val physicallyConstrainedFrames: Long = 0L
)

data class DisplayViewDiag(
    val mapWidthPx: Int = 0, val mapHeightPx: Int = 0,
    val usableWidthPx: Int = 0, val usableHeightPx: Int = 0,
    val pixelRatio: Float = 0f, val orientation: String = "—",
    val zoom: Double = Double.NaN, val tilt: Double = Double.NaN, val bearing: Double = Double.NaN,
    val visibleForwardMeters: Double = Double.NaN,
    val markerScreenX: Float = Float.NaN, val markerScreenY: Float = Float.NaN,
    val markerUsablePctX: Float = Float.NaN, val markerUsablePctY: Float = Float.NaN,
    val minClearance: EdgeClearancesDp = EdgeClearancesDp(),
    val minActualMarkerClearance: EdgeClearancesDp = EdgeClearancesDp(),
    val visibility: VisibilityDisplayStats = VisibilityDisplayStats(),
    val laneOverlayVisible: Boolean = false, val laneEffectiveMinZoom: Float = 15.0f,
    val avgFrameMs: Float = 0f, val maxFrameMs: Float = 0f, val droppedFrames: Long = 0L
)

data class CarViewDiagnosticsSnapshot(
    val measurementSource: MeasurementSource = MeasurementSource.RUNTIME_DEVICE,
    val phone: DisplayViewDiag = DisplayViewDiag(),
    val car: DisplayViewDiag = DisplayViewDiag(),
    val carConnected: Boolean = false,
    val stableArea: RectBoundsSummary = RectBoundsSummary(),
    val visibleArea: RectBoundsSummary = RectBoundsSummary(),
    val viewportFallbackSource: ViewportFallbackSource = ViewportFallbackSource.CONSERVATIVE_FALLBACK,
    val selectedCarMapView: CarMapView = CarMapView.NORMAL,
    val matchPhoneActive: Boolean = false,
    val phoneViewportSource: PhoneViewportSource = PhoneViewportSource.ESTIMATED,
    val phoneFreshnessRejectReason: String? = null,
    val parityRelaxationReason: String? = null,
    val turnFocusStage: String = "NONE",
    val forwardDistanceDiffPct: Double = Double.NaN,
    val projectionMaxErrorPx: Float = Float.NaN,
    val projectionAvgErrorPx: Float = Float.NaN,
    val projectionSampleCount: Int = 0,
    val phoneMapVisible: Boolean = true
) {
    /** Aggregate actual clipping events across phone + car (kept separate in phone/car.visibility). */
    val markerClippingEvents: Long
        get() = phone.visibility.actualMarkerClippingEvents + car.visibility.actualMarkerClippingEvents
    val visibilityCorrectionsPerMin: Int
        get() = phone.visibility.correctionsPerMin + car.visibility.correctionsPerMin
    val maxCorrectionDurationMs: Long
        get() = maxOf(phone.visibility.maxCorrectionDurationMs, car.visibility.maxCorrectionDurationMs)
}

/**
 * V8/P9: Bounded, privacy-safe in-memory telemetry store for the "Car view" diagnostics section.
 * Strictly separates phone vs car, predicted vs actual clipping, margin vs true clipping,
 * and runtime physical-device vs simulated-test measurements. Never stores raw lat/lon.
 */
object CarViewDiagnosticsStore {
    private const val MAX_TS = 256
    private const val WINDOW_MS = 60_000L
    private const val FRAME_DROP_THRESHOLD_MS = 24f

    private val lock = Any()
    @Volatile private var snapshot = CarViewDiagnosticsSnapshot()

    private val phoneCorrTs = LongArray(MAX_TS); private var phoneCorrCount = 0; private var phoneCorrHead = 0
    private val carCorrTs = LongArray(MAX_TS); private var carCorrCount = 0; private var carCorrHead = 0
    private var projErrorSumPx = 0.0; private var projErrorCount = 0; private var projMaxErrorPx = 0f
    private var phoneFrameSumMs = 0.0; private var phoneFrameSamples = 0
    private var carFrameSumMs = 0.0; private var carFrameSamples = 0

    fun setMeasurementSource(source: MeasurementSource) = synchronized(lock) {
        snapshot = snapshot.copy(measurementSource = source)
    }

    fun setPhoneMapVisible(visible: Boolean) = synchronized(lock) {
        snapshot = snapshot.copy(phoneMapVisible = visible)
    }

    fun snapshot(nowMs: Long = monotonicMs()): CarViewDiagnosticsSnapshot = synchronized(lock) {
        val cur = snapshot
        val pPerMin = countInWindow(phoneCorrTs, phoneCorrCount, nowMs)
        val cPerMin = countInWindow(carCorrTs, carCorrCount, nowMs)
        val diffPct = computeForwardDiffPct(cur.phone.visibleForwardMeters, cur.car.visibleForwardMeters)
        cur.copy(
            phone = cur.phone.copy(visibility = cur.phone.visibility.copy(correctionsPerMin = pPerMin)),
            car = cur.car.copy(visibility = cur.car.visibility.copy(correctionsPerMin = cPerMin)),
            forwardDistanceDiffPct = diffPct
        )
    }

    fun updatePhoneViewport(
        widthPx: Int, heightPx: Int, usableWidthPx: Int, usableHeightPx: Int, pixelRatio: Float,
        source: PhoneViewportSource = PhoneViewportSource.LIVE
    ) = synchronized(lock) {
        val orient = if (widthPx > heightPx) "Landscape" else "Portrait"
        snapshot = snapshot.copy(
            phone = snapshot.phone.copy(
                mapWidthPx = widthPx, mapHeightPx = heightPx, usableWidthPx = usableWidthPx,
                usableHeightPx = usableHeightPx, pixelRatio = pixelRatio, orientation = orient
            ),
            phoneViewportSource = source
        )
    }

    fun updatePhoneViewportSource(source: PhoneViewportSource, rejectReason: String? = null) = synchronized(lock) {
        snapshot = snapshot.copy(phoneViewportSource = source, phoneFreshnessRejectReason = rejectReason)
    }

    fun updatePhoneCamera(
        zoom: Double, tilt: Double, bearing: Double, visibleForwardMeters: Double,
        turnFocusStage: String, laneOverlayVisible: Boolean, laneEffectiveMinZoom: Float
    ) = synchronized(lock) {
        snapshot = snapshot.copy(
            phone = snapshot.phone.copy(
                zoom = zoom, tilt = tilt, bearing = bearing, visibleForwardMeters = visibleForwardMeters,
                laneOverlayVisible = laneOverlayVisible, laneEffectiveMinZoom = laneEffectiveMinZoom
            ),
            turnFocusStage = turnFocusStage
        )
    }

    fun updateCarViewport(
        widthPx: Int, heightPx: Int, usableWidthPx: Int, usableHeightPx: Int, pixelRatio: Float,
        stableArea: RectBoundsSummary, visibleArea: RectBoundsSummary, fallbackSource: ViewportFallbackSource
    ) = synchronized(lock) {
        val orient = if (widthPx > heightPx) "Landscape" else "Portrait"
        snapshot = snapshot.copy(
            carConnected = widthPx > 0 && heightPx > 0,
            car = snapshot.car.copy(
                mapWidthPx = widthPx, mapHeightPx = heightPx, usableWidthPx = usableWidthPx,
                usableHeightPx = usableHeightPx, pixelRatio = pixelRatio, orientation = orient
            ),
            stableArea = stableArea, visibleArea = visibleArea, viewportFallbackSource = fallbackSource
        )
    }

    fun onCarDisconnected() = synchronized(lock) { snapshot = snapshot.copy(carConnected = false) }

    fun updateCarCamera(
        selectedCarMapView: CarMapView, matchPhoneActive: Boolean, phoneViewportSource: PhoneViewportSource,
        zoom: Double, tilt: Double, bearing: Double, visibleForwardMeters: Double,
        turnFocusStage: String, laneOverlayVisible: Boolean, laneEffectiveMinZoom: Float,
        parityRelaxationReason: String? = null, phoneFreshnessRejectReason: String? = null
    ) {
        synchronized(lock) {
            snapshot = snapshot.copy(
                selectedCarMapView = selectedCarMapView, matchPhoneActive = matchPhoneActive, phoneViewportSource = phoneViewportSource,
                turnFocusStage = turnFocusStage, parityRelaxationReason = parityRelaxationReason,
                phoneFreshnessRejectReason = phoneFreshnessRejectReason ?: snapshot.phoneFreshnessRejectReason,
                car = snapshot.car.copy(
                    zoom = zoom, tilt = tilt, bearing = bearing, visibleForwardMeters = visibleForwardMeters,
                    laneOverlayVisible = laneOverlayVisible, laneEffectiveMinZoom = laneEffectiveMinZoom
                )
            )
        }
        // A1: Always invoke cross-store observer outside CarViewDiagnosticsStore.lock (zero lock nesting)
        com.example.diagnostics.CarSessionDiagnosticsRecorder.onTurnFocusStageObserved(turnFocusStage)
    }

    /** Records predicted pre-frame check (never mixed into actual clipping counters). */
    fun recordPredictedPreFrame(
        isCar: Boolean, unsafeCandidate: Boolean, prevented: Boolean,
        isEmergency: Boolean, physicallyConstrained: Boolean
    ) = synchronized(lock) {
        updateDisplay(isCar) { d ->
            val v = d.visibility
            d.copy(
                visibility = v.copy(
                    predictedUnsafeCandidates = v.predictedUnsafeCandidates + if (unsafeCandidate) 1L else 0L,
                    preventedUnsafeFrames = v.preventedUnsafeFrames + if (prevented) 1L else 0L,
                    physicallyConstrainedFrames = v.physicallyConstrainedFrames + if (physicallyConstrained) 1L else 0L
                )
            )
        }
    }

    /** Records actual post-apply screen position, margin clearance, and true marker clipping separately. */
    fun recordActualMarkerScreenState(
        isCar: Boolean, screenX: Float, screenY: Float, usablePctX: Float, usablePctY: Float,
        topClearanceDp: Float, bottomClearanceDp: Float, leftClearanceDp: Float, rightClearanceDp: Float,
        actualMarkerTopDp: Float, actualMarkerBottomDp: Float, actualMarkerLeftDp: Float, actualMarkerRightDp: Float,
        safetyMarginViolated: Boolean, actualMarkerClipped: Boolean,
        displayVisible: Boolean = if (isCar) true else snapshot.phoneMapVisible
    ) = synchronized(lock) {
        val effectiveVisible = if (isCar) displayVisible else (displayVisible && snapshot.phoneMapVisible)
        if (!effectiveVisible) return@synchronized
        updateDisplay(isCar) { d ->
            val prev = d.minClearance
            val prevAct = d.minActualMarkerClearance
            val v = d.visibility
            d.copy(
                markerScreenX = screenX, markerScreenY = screenY,
                markerUsablePctX = usablePctX, markerUsablePctY = usablePctY,
                minClearance = EdgeClearancesDp(
                    minOf(prev.topDp, topClearanceDp), minOf(prev.bottomDp, bottomClearanceDp),
                    minOf(prev.leftDp, leftClearanceDp), minOf(prev.rightDp, rightClearanceDp)
                ),
                minActualMarkerClearance = EdgeClearancesDp(
                    minOf(prevAct.topDp, actualMarkerTopDp), minOf(prevAct.bottomDp, actualMarkerBottomDp),
                    minOf(prevAct.leftDp, actualMarkerLeftDp), minOf(prevAct.rightDp, actualMarkerRightDp)
                ),
                visibility = v.copy(
                    actualSafetyMarginViolations = v.actualSafetyMarginViolations + if (safetyMarginViolated) 1L else 0L,
                    actualMarkerClippingEvents = v.actualMarkerClippingEvents + if (actualMarkerClipped) 1L else 0L
                )
            )
        }
    }

    fun recordVisibilityCorrection(
        isCar: Boolean, durationMs: Long, isEmergency: Boolean = false, nowMs: Long = monotonicMs()
    ) = synchronized(lock) {
        if (isCar) {
            carCorrTs[carCorrHead] = nowMs; carCorrHead = (carCorrHead + 1) % MAX_TS
            if (carCorrCount < MAX_TS) carCorrCount++
        } else {
            phoneCorrTs[phoneCorrHead] = nowMs; phoneCorrHead = (phoneCorrHead + 1) % MAX_TS
            if (phoneCorrCount < MAX_TS) phoneCorrCount++
        }
        updateDisplay(isCar) { d ->
            val v = d.visibility
            d.copy(
                visibility = v.copy(
                    emergencyCorrections = v.emergencyCorrections + if (isEmergency) 1L else 0L,
                    maxCorrectionDurationMs = maxOf(v.maxCorrectionDurationMs, durationMs.coerceAtLeast(0L))
                )
            )
        }
    }

    fun recordProjectionErrorSample(errorPx: Float) = synchronized(lock) {
        if (!errorPx.isFinite() || errorPx < 0f) return@synchronized
        projErrorSumPx += errorPx; projErrorCount++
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
            carFrameSumMs += frameIntervalMs; carFrameSamples++
            val avg = (carFrameSumMs / carFrameSamples).toFloat()
            updateDisplay(true) { it.copy(avgFrameMs = avg, maxFrameMs = maxOf(it.maxFrameMs, frameIntervalMs), droppedFrames = it.droppedFrames + dropped) }
        } else {
            phoneFrameSumMs += frameIntervalMs; phoneFrameSamples++
            val avg = (phoneFrameSumMs / phoneFrameSamples).toFloat()
            updateDisplay(false) { it.copy(avgFrameMs = avg, maxFrameMs = maxOf(it.maxFrameMs, frameIntervalMs), droppedFrames = it.droppedFrames + dropped) }
        }
    }

    fun reset() = synchronized(lock) {
        snapshot = CarViewDiagnosticsSnapshot()
        phoneCorrCount = 0; phoneCorrHead = 0; carCorrCount = 0; carCorrHead = 0
        projErrorSumPx = 0.0; projErrorCount = 0; projMaxErrorPx = 0f
        phoneFrameSumMs = 0.0; phoneFrameSamples = 0; carFrameSumMs = 0.0; carFrameSamples = 0
    }

    private inline fun updateDisplay(isCar: Boolean, transform: (DisplayViewDiag) -> DisplayViewDiag) {
        snapshot = if (isCar) snapshot.copy(car = transform(snapshot.car)) else snapshot.copy(phone = transform(snapshot.phone))
    }

    private fun countInWindow(arr: LongArray, count: Int, nowMs: Long): Int {
        var c = 0
        for (i in 0 until count) if (nowMs - arr[i] in 0L..WINDOW_MS) c++
        return c
    }

    private fun computeForwardDiffPct(phoneM: Double, carM: Double): Double =
        if (!phoneM.isFinite() || !carM.isFinite() || phoneM <= 1.0) Double.NaN else (abs(carM - phoneM) / phoneM) * 100.0

    private fun monotonicMs(): Long = System.nanoTime() / 1_000_000L
}
