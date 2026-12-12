package com.example.navigation

import com.example.car.PhoneViewportSnapshot
import com.example.car.PhoneViewportSource
import kotlin.math.abs

/**
 * V4 / V5B: Converts phone Compose overlay bounds (measured in window coordinates) into
 * MapView-local inset pixels without double-counting status/navigation bars or display cutouts,
 * and debounces DataStore persistence of the normalized phone viewport for headless Android Auto.
 */
object PhoneViewportMetricsHelper {

    /**
     * Computes MapView-local insets from window-space bounds of the MapView and its overlays.
     * Any overlay outside the MapView's bounds contributes 0 inset, preventing double-counted
     * system bar / cutout padding.
     */
    fun computeLocalViewportMetrics(
        mapWidthPx: Int,
        mapHeightPx: Int,
        mapTopInWindowPx: Int,
        mapBottomInWindowPx: Int,
        mapLeftInWindowPx: Int,
        mapRightInWindowPx: Int,
        topOverlayBottomInWindowPx: Int,
        bottomOverlayTopInWindowPx: Int,
        leftOverlayRightInWindowPx: Int = mapLeftInWindowPx,
        rightOverlayLeftInWindowPx: Int = mapRightInWindowPx,
        minTopSystemInsetPx: Int = 0,
        minBottomSystemInsetPx: Int = 0,
        pixelRatio: Float
    ): MapViewportMetrics {
        if (mapWidthPx <= 0 || mapHeightPx <= 0) {
            return MapViewportMetrics(0, 0, density = pixelRatio.coerceAtLeast(0.75f))
        }
        val rawTop = (topOverlayBottomInWindowPx - mapTopInWindowPx).coerceAtLeast(0)
        val rawBottom = if (bottomOverlayTopInWindowPx > 0 && bottomOverlayTopInWindowPx < mapBottomInWindowPx) {
            (mapBottomInWindowPx - bottomOverlayTopInWindowPx).coerceAtLeast(0)
        } else {
            0
        }
        val rawLeft = (leftOverlayRightInWindowPx - mapLeftInWindowPx).coerceAtLeast(0)
        val rawRight = if (rightOverlayLeftInWindowPx > 0 && rightOverlayLeftInWindowPx < mapRightInWindowPx) {
            (mapRightInWindowPx - rightOverlayLeftInWindowPx).coerceAtLeast(0)
        } else {
            0
        }

        val maxVerticalInset = (mapHeightPx * 0.45f).toInt()
        val maxHorizontalInset = (mapWidthPx * 0.35f).toInt()
        val insetTop = maxOf(rawTop, minTopSystemInsetPx).coerceIn(0, maxVerticalInset)
        val insetBottom = maxOf(rawBottom, minBottomSystemInsetPx).coerceIn(0, maxVerticalInset)
        val insetLeft = rawLeft.coerceIn(0, maxHorizontalInset)
        val insetRight = rawRight.coerceIn(0, maxHorizontalInset)

        return MapViewportMetrics(
            widthPx = mapWidthPx,
            heightPx = mapHeightPx,
            insetLeftPx = insetLeft,
            insetTopPx = insetTop,
            insetRightPx = insetRight,
            insetBottomPx = insetBottom,
            density = pixelRatio.coerceAtLeast(0.75f)
        )
    }

    fun toPhoneViewportSnapshot(
        viewport: MapViewportMetrics,
        timestampMs: Long
    ): PhoneViewportSnapshot? {
        if (!viewport.isValid) return null
        val d = viewport.density.coerceAtLeast(0.75f)
        val wDp = viewport.widthPx / d
        val hDp = viewport.heightPx / d
        val usableWDp = viewport.usableWidth / d
        val usableHDp = viewport.usableHeight / d
        if (usableWDp < 180f || usableHDp < 180f) return null
        return PhoneViewportSnapshot(
            widthDp = wDp,
            heightDp = hDp,
            usableWidthDp = usableWDp,
            usableHeightDp = usableHDp,
            pixelRatio = d,
            isPortrait = viewport.heightPx >= viewport.widthPx,
            source = PhoneViewportSource.LIVE,
            timestampMs = timestampMs
        )
    }
}

/**
 * V5B / V7: Debounces phone viewport persistence so DataStore is never written per-frame or
 * on minor 1–3 dp animation jitter.
 */
class PhoneViewportPersistDebouncer(
    private val minIntervalMs: Long = 1_500L,
    private val minDeltaDp: Float = 4f
) {
    private var lastPersisted: PhoneViewportSnapshot? = null
    private var lastPersistMs: Long = Long.MIN_VALUE

    fun shouldPersist(candidate: PhoneViewportSnapshot, nowMs: Long): Boolean {
        val prev = lastPersisted
        if (prev == null) {
            lastPersisted = candidate
            lastPersistMs = nowMs
            return true
        }
        val delta = maxOf(
            abs(candidate.widthDp - prev.widthDp),
            abs(candidate.heightDp - prev.heightDp),
            abs(candidate.usableWidthDp - prev.usableWidthDp),
            abs(candidate.usableHeightDp - prev.usableHeightDp)
        )
        if (delta < minDeltaDp && abs(candidate.pixelRatio - prev.pixelRatio) < 0.05f) {
            return false
        }
        if (nowMs - lastPersistMs < minIntervalMs) {
            return false
        }
        lastPersisted = candidate
        lastPersistMs = nowMs
        return true
    }

    fun reset() {
        lastPersisted = null
        lastPersistMs = Long.MIN_VALUE
    }
}
