package com.example.car

import com.example.navigation.MapViewportMetrics
import kotlin.math.roundToInt

/** Pure integer rectangle for platform-independent unit testing of Android Auto surface areas. */
data class IntRectBounds(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    fun isEmpty(): Boolean = width <= 0 || height <= 0
    fun toSummary(valid: Boolean): RectBoundsSummary =
        RectBoundsSummary(left, top, right, bottom, valid && !isEmpty())
}

data class CarViewportResolution(
    val viewport: MapViewportMetrics,
    val fallbackSource: ViewportFallbackSource,
    val stableSummary: RectBoundsSummary,
    val visibleSummary: RectBoundsSummary
)

/**
 * V4: Adaptive Android Auto viewport tracker.
 *
 * - Tracks whether the Android Auto host has actually delivered valid `stableArea` and `visibleArea`.
 * - NEVER treats an unknown initial area as confirmed full-screen.
 * - Prefers valid `stableArea` for persistent framing while intersecting temporary obstructions
 *   from `visibleArea` and accounting for app-owned overlays separately.
 * - Uses conservative orientation/RTL-aware temporary fallback ONLY until host geometry arrives
 *   (supports both left and right navigation cards; never permanently assumes a 35% left card).
 * - Coalesces duplicate area changes so reframing fires only when effective bounds truly change.
 */
class CarViewportTracker {
    private var surfaceWidth: Int = 0
    private var surfaceHeight: Int = 0
    private var pixelRatio: Float = 1f
    private var hasHostStableArea: Boolean = false
    private var hostStableArea: IntRectBounds = IntRectBounds()
    private var hasHostVisibleArea: Boolean = false
    private var hostVisibleArea: IntRectBounds = IntRectBounds()
    private var appOverlayTopPx: Int = 0
    private var appOverlayBottomPx: Int = 0
    private var appOverlayLeftPx: Int = 0
    private var appOverlayRightPx: Int = 0
    private var isRtlLayout: Boolean = false
    private var isNavigating: Boolean = false
    private var lastResolution: CarViewportResolution? = null

    fun onSurfaceAvailable(width: Int, height: Int, pixelRatio: Float): Boolean {
        surfaceWidth = width.coerceAtLeast(0)
        surfaceHeight = height.coerceAtLeast(0)
        this.pixelRatio = pixelRatio.coerceAtLeast(0.75f)
        hasHostStableArea = false
        hostStableArea = IntRectBounds()
        hasHostVisibleArea = false
        hostVisibleArea = IntRectBounds()
        return recomputeIfChanged()
    }

    fun onStableAreaChanged(rect: IntRectBounds): Boolean {
        val clamped = clampToSurface(rect)
        if (isUsableArea(clamped)) {
            hasHostStableArea = true
            hostStableArea = clamped
        } else {
            hasHostStableArea = false
            hostStableArea = IntRectBounds()
        }
        return recomputeIfChanged()
    }

    fun onVisibleAreaChanged(rect: IntRectBounds): Boolean {
        val clamped = clampToSurface(rect)
        if (isUsableArea(clamped)) {
            hasHostVisibleArea = true
            hostVisibleArea = clamped
        } else {
            hasHostVisibleArea = false
            hostVisibleArea = IntRectBounds()
        }
        return recomputeIfChanged()
    }

    fun updateOverlayContext(
        isNavigating: Boolean = this.isNavigating,
        isRtlLayout: Boolean = this.isRtlLayout,
        appTopPx: Int = appOverlayTopPx,
        appBottomPx: Int = appOverlayBottomPx,
        appLeftPx: Int = appOverlayLeftPx,
        appRightPx: Int = appOverlayRightPx
    ): Boolean {
        this.isNavigating = isNavigating
        this.isRtlLayout = isRtlLayout
        this.appOverlayTopPx = appTopPx.coerceAtLeast(0)
        this.appOverlayBottomPx = appBottomPx.coerceAtLeast(0)
        this.appOverlayLeftPx = appLeftPx.coerceAtLeast(0)
        this.appOverlayRightPx = appRightPx.coerceAtLeast(0)
        return recomputeIfChanged()
    }

    fun currentResolution(): CarViewportResolution = lastResolution ?: computeResolution()

    fun reset() {
        surfaceWidth = 0
        surfaceHeight = 0
        pixelRatio = 1f
        hasHostStableArea = false
        hostStableArea = IntRectBounds()
        hasHostVisibleArea = false
        hostVisibleArea = IntRectBounds()
        appOverlayTopPx = 0
        appOverlayBottomPx = 0
        appOverlayLeftPx = 0
        appOverlayRightPx = 0
        lastResolution = null
    }

    private fun recomputeIfChanged(): Boolean {
        val next = computeResolution()
        val changed = next != lastResolution
        lastResolution = next
        return changed
    }

    private fun computeResolution(): CarViewportResolution {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            return CarViewportResolution(
                viewport = MapViewportMetrics(0, 0, density = pixelRatio),
                fallbackSource = ViewportFallbackSource.CONSERVATIVE_FALLBACK,
                stableSummary = RectBoundsSummary(valid = false),
                visibleSummary = RectBoundsSummary(valid = false)
            )
        }

        val (hostRect, source) = when {
            hasHostStableArea && hasHostVisibleArea -> {
                val intersected = IntRectBounds(
                    left = maxOf(hostStableArea.left, hostVisibleArea.left),
                    top = maxOf(hostStableArea.top, hostVisibleArea.top),
                    right = minOf(hostStableArea.right, hostVisibleArea.right),
                    bottom = minOf(hostStableArea.bottom, hostVisibleArea.bottom)
                )
                val chosen = if (isUsableArea(intersected)) intersected else hostStableArea
                chosen to ViewportFallbackSource.HOST_STABLE_AND_VISIBLE
            }
            hasHostStableArea -> hostStableArea to ViewportFallbackSource.HOST_STABLE_ONLY
            hasHostVisibleArea -> hostVisibleArea to ViewportFallbackSource.HOST_VISIBLE_ONLY
            else -> buildConservativeFallback() to ViewportFallbackSource.CONSERVATIVE_FALLBACK
        }

        // Apply app-owned overlays without double-counting host margins
        var effLeft = maxOf(hostRect.left, appOverlayLeftPx)
        var effTop = maxOf(hostRect.top, appOverlayTopPx)
        var effRight = minOf(hostRect.right, surfaceWidth - appOverlayRightPx)
        var effBottom = minOf(hostRect.bottom, surfaceHeight - appOverlayBottomPx)

        // Ensure minimum usable dimensions so framing math never divides by tiny/negative spans
        val minSpanPx = (MIN_USABLE_SPAN_DP * pixelRatio).roundToInt().coerceAtMost(minOf(surfaceWidth, surfaceHeight))
        if (effRight - effLeft < minSpanPx) {
            effLeft = hostRect.left
            effRight = hostRect.right
        }
        if (effBottom - effTop < minSpanPx) {
            effTop = hostRect.top
            effBottom = hostRect.bottom
        }

        val viewport = MapViewportMetrics(
            widthPx = surfaceWidth,
            heightPx = surfaceHeight,
            insetLeftPx = effLeft.coerceIn(0, surfaceWidth),
            insetTopPx = effTop.coerceIn(0, surfaceHeight),
            insetRightPx = (surfaceWidth - effRight).coerceIn(0, surfaceWidth),
            insetBottomPx = (surfaceHeight - effBottom).coerceIn(0, surfaceHeight),
            density = pixelRatio
        )
        return CarViewportResolution(
            viewport = viewport,
            fallbackSource = source,
            stableSummary = hostStableArea.toSummary(hasHostStableArea),
            visibleSummary = hostVisibleArea.toSummary(hasHostVisibleArea)
        )
    }

    private fun buildConservativeFallback(): IntRectBounds {
        val marginPx = (16f * pixelRatio).roundToInt()
        val isLandscape = surfaceWidth > surfaceHeight
        return if (isLandscape) {
            // Conservative temporary reserve until Android Auto host sends stableArea/visibleArea.
            // Supports both LTR (left card) and RTL (right card) without permanent hardcoded bias.
            val cardReserve = if (isNavigating) {
                minOf((surfaceWidth * 0.26f).roundToInt(), (320f * pixelRatio).roundToInt())
            } else {
                marginPx
            }
            val left = if (isRtlLayout) marginPx else cardReserve
            val right = if (isRtlLayout) (surfaceWidth - cardReserve) else (surfaceWidth - marginPx)
            IntRectBounds(
                left = left.coerceIn(0, surfaceWidth / 2),
                top = marginPx.coerceIn(0, surfaceHeight / 4),
                right = right.coerceIn(surfaceWidth / 2, surfaceWidth),
                bottom = (surfaceHeight - marginPx).coerceIn(surfaceHeight / 2, surfaceHeight)
            )
        } else {
            val topReserve = if (isNavigating) (surfaceHeight * 0.22f).roundToInt() else marginPx
            val bottomReserve = (48f * pixelRatio).roundToInt().coerceAtMost(surfaceHeight / 4)
            IntRectBounds(
                left = marginPx.coerceIn(0, surfaceWidth / 4),
                top = topReserve.coerceIn(0, surfaceHeight / 2),
                right = (surfaceWidth - marginPx).coerceIn(surfaceWidth / 2, surfaceWidth),
                bottom = (surfaceHeight - bottomReserve).coerceIn(surfaceHeight / 2, surfaceHeight)
            )
        }
    }

    private fun clampToSurface(rect: IntRectBounds): IntRectBounds {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return IntRectBounds()
        val l = rect.left.coerceIn(0, surfaceWidth)
        val t = rect.top.coerceIn(0, surfaceHeight)
        val r = rect.right.coerceIn(l, surfaceWidth)
        val b = rect.bottom.coerceIn(t, surfaceHeight)
        return IntRectBounds(l, t, r, b)
    }

    private fun isUsableArea(rect: IntRectBounds): Boolean {
        val minSpan = (MIN_USABLE_SPAN_DP * pixelRatio).roundToInt().coerceAtLeast(64)
        return rect.width >= minSpan && rect.height >= minSpan
    }

    companion object {
        private const val MIN_USABLE_SPAN_DP = 72f
    }
}
