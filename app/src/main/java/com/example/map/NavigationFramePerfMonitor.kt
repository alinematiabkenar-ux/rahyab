package com.example.map

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.Property
import org.maplibre.android.style.layers.PropertyFactory
import java.util.ArrayDeque

data class FramePerfSnapshot(
    val avgFps: Double = 60.0,
    val p95FrameMs: Double = 16.6,
    val degradationLevel: Int = 0,
    val activeReductions: List<String> = emptyList(),
    val isMonitoring: Boolean = false
) {
    val disable3dBuildings: Boolean get() = degradationLevel >= 1
    val reduceLabelDensity: Boolean get() = degradationLevel >= 2
    val reduceRasterOpacity: Boolean get() = degradationLevel >= 3
}

/**
 * C4: Pure rolling frame-time monitor for active navigation.
 * If p95 frame time stays > 33 ms for 10 s continuously, steps up progressive reductions:
 *   Level 1 -> disable 3D buildings
 *   Level 2 -> reduce secondary label density
 *   Level 3 -> reduce raster overlay opacity
 * Restores one level at a time once p95 stays <= 25 ms for 10 s continuously.
 */
class NavigationFramePerfTracker(
    private val windowSize: Int = 120,
    private val p95SlowThresholdMs: Double = P95_SLOW_THRESHOLD_MS,
    private val p95RecoverThresholdMs: Double = P95_RECOVER_THRESHOLD_MS,
    private val sustainedWindowMs: Long = SUSTAINED_WINDOW_MS
) {
    private val samples = ArrayDeque<Double>(windowSize)
    private var slowSinceMs: Long = -1L
    private var healthySinceMs: Long = -1L
    var degradationLevel: Int = 0
        private set

    fun recordFrameDuration(frameDurationMs: Double, nowMs: Long): FramePerfSnapshot {
        val clamped = frameDurationMs.coerceIn(1.0, 250.0)
        if (samples.size >= windowSize) samples.removeFirst()
        samples.addLast(clamped)

        val avgMs = samples.average().coerceAtLeast(1.0)
        val avgFps = (1000.0 / avgMs).coerceAtMost(120.0)
        val sorted = samples.sorted()
        val p95Idx = (((sorted.size - 1) * 0.95).toInt()).coerceIn(0, sorted.lastIndex)
        val p95Ms = sorted[p95Idx]

        if (samples.size >= MIN_SAMPLES_FOR_DECISION) {
            if (p95Ms > p95SlowThresholdMs) {
                healthySinceMs = -1L
                if (slowSinceMs < 0L) {
                    slowSinceMs = nowMs
                } else if (nowMs - slowSinceMs >= sustainedWindowMs && degradationLevel < MAX_LEVEL) {
                    degradationLevel += 1
                    slowSinceMs = nowMs
                }
            } else if (p95Ms <= p95RecoverThresholdMs) {
                slowSinceMs = -1L
                if (degradationLevel > 0) {
                    if (healthySinceMs < 0L) {
                        healthySinceMs = nowMs
                    } else if (nowMs - healthySinceMs >= sustainedWindowMs) {
                        degradationLevel -= 1
                        healthySinceMs = nowMs
                    }
                } else {
                    healthySinceMs = -1L
                }
            } else {
                slowSinceMs = -1L
                healthySinceMs = -1L
            }
        }

        return FramePerfSnapshot(
            avgFps = avgFps,
            p95FrameMs = p95Ms,
            degradationLevel = degradationLevel,
            activeReductions = reductionsForLevel(degradationLevel),
            isMonitoring = true
        )
    }

    fun reset() {
        samples.clear()
        slowSinceMs = -1L
        healthySinceMs = -1L
        degradationLevel = 0
    }

    companion object {
        const val P95_SLOW_THRESHOLD_MS = 33.0
        const val P95_RECOVER_THRESHOLD_MS = 25.0
        const val SUSTAINED_WINDOW_MS = 10_000L
        const val MIN_SAMPLES_FOR_DECISION = 10
        const val MAX_LEVEL = 3

        fun reductionsForLevel(level: Int): List<String> = buildList {
            if (level >= 1) add("3D buildings off")
            if (level >= 2) add("Reduced label density")
            if (level >= 3) add("Reduced raster opacity")
        }
    }
}

object NavigationFramePerfStore {
    private val _snapshot = MutableStateFlow(FramePerfSnapshot())
    val snapshot: StateFlow<FramePerfSnapshot> = _snapshot.asStateFlow()

    fun update(snapshot: FramePerfSnapshot) {
        _snapshot.value = snapshot
    }

    fun markIdle() {
        val cur = _snapshot.value
        _snapshot.value = cur.copy(isMonitoring = false, degradationLevel = 0, activeReductions = emptyList())
    }

    /**
     * Applies C4 progressive reductions directly to existing MapLibre layers without style reload.
     */
    fun applyReductionsToStyle(
        style: Style?,
        degradationLevel: Int,
        displayMode: MapDisplayMode,
        details: MapDetailsState,
        isMapTilted: Boolean
    ) {
        if (style == null || !style.isFullyLoaded) return
        val disable3d = degradationLevel >= 1
        val reduceLabels = degradationLevel >= 2
        val reduceRaster = degradationLevel >= 3
        MapDetailsLayerController.applyVisibilityToStyle(
            style = style,
            displayMode = displayMode,
            details = details,
            isMapTilted = isMapTilted,
            autoReduced3D = disable3d
        )
        runCatching {
            for (layer in style.layers) {
                val id = layer.id
                if (id.endsWith("_label_pois") || id.endsWith("_label_housenumbers") ||
                    id.endsWith("_label_parks") || id.endsWith("_label_water")
                ) {
                    if (reduceLabels) {
                        layer.setProperties(PropertyFactory.visibility(Property.NONE))
                    }
                }
                if (id.startsWith("sat_") || id.startsWith("relief_")) {
                    layer.setProperties(PropertyFactory.rasterOpacity(if (reduceRaster) 0.72f else 1.0f))
                }
            }
        }
    }
}
