package com.example.ui.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.example.navigation.RouteManeuver
import kotlinx.coroutines.delay
import kotlin.math.pow

/**
 * C1: Pure state policy for auto-decluttering secondary floating controls while driving.
 * Moving (> 3 m/s) with no user touch for 6 s hides secondary buttons; tapping the map
 * reveals them for 8 s.
 */
object DriveDeclutterPolicy {
    const val MOVING_SPEED_THRESHOLD_MPS = 3.0f
    const val IDLE_HIDE_DELAY_MS = 6_000L
    const val REVEAL_ON_TAP_DURATION_MS = 8_000L

    fun shouldHideSecondaryControls(
        isNavigating: Boolean,
        speedMps: Float,
        autoDeclutterEnabled: Boolean,
        lastTouchElapsedMs: Long,
        revealUntilElapsedMs: Long,
        nowElapsedMs: Long
    ): Boolean {
        if (!isNavigating || !autoDeclutterEnabled) return false
        if (nowElapsedMs < revealUntilElapsedMs) return false
        if (speedMps <= MOVING_SPEED_THRESHOLD_MPS) return false
        return (nowElapsedMs - lastTouchElapsedMs) >= IDLE_HIDE_DELAY_MS
    }
}

@Stable
class DriveDeclutterHandle(
    val hideSecondaryControls: Boolean,
    val onMapTapReveal: () -> Unit
)

@Composable
fun rememberDriveDeclutterState(
    isNavigating: Boolean,
    speedMps: Float,
    autoDeclutterEnabled: Boolean
): DriveDeclutterHandle {
    var lastTouchMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var revealUntilMs by remember { mutableLongStateOf(0L) }
    var nowTickMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }

    val isMoving = speedMps > DriveDeclutterPolicy.MOVING_SPEED_THRESHOLD_MPS
    LaunchedEffect(isNavigating, autoDeclutterEnabled, isMoving, revealUntilMs) {
        if (!isNavigating || !autoDeclutterEnabled) {
            lastTouchMs = SystemClock.elapsedRealtime()
            revealUntilMs = 0L
            return@LaunchedEffect
        }
        while (isNavigating && autoDeclutterEnabled) {
            val now = SystemClock.elapsedRealtime()
            nowTickMs = now
            val alreadyHidden = DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true,
                speedMps = if (isMoving) DriveDeclutterPolicy.MOVING_SPEED_THRESHOLD_MPS + 1f else 0f,
                autoDeclutterEnabled = true,
                lastTouchElapsedMs = lastTouchMs,
                revealUntilElapsedMs = revealUntilMs,
                nowElapsedMs = now
            )
            if (alreadyHidden && now >= revealUntilMs) break
            delay(1_000L)
        }
    }

    val hideSecondary = DriveDeclutterPolicy.shouldHideSecondaryControls(
        isNavigating = isNavigating,
        speedMps = speedMps,
        autoDeclutterEnabled = autoDeclutterEnabled,
        lastTouchElapsedMs = lastTouchMs,
        revealUntilElapsedMs = revealUntilMs,
        nowElapsedMs = nowTickMs
    )
    val onReveal = remember {
        {
            val now = SystemClock.elapsedRealtime()
            lastTouchMs = now
            revealUntilMs = now + DriveDeclutterPolicy.REVEAL_ON_TAP_DURATION_MS
            nowTickMs = now
        }
    }
    return remember(hideSecondary, onReveal) { DriveDeclutterHandle(hideSecondary, onReveal) }
}

/**
 * C2: Banner readability rules — conditional "then" line (250 m city / 800 m highway),
 * middle-ellipsizing for long street names, and WCAG 2.1 contrast verification (>= 7:1).
 */
object BannerReadabilityPolicy {
    const val CITY_THEN_MAX_METERS = 250.0
    const val HIGHWAY_THEN_MAX_METERS = 800.0
    const val MIN_CONTRAST_RATIO = 7.0

    // High-contrast (>= 7:1 vs #FFFFFF) day & night banner background ARGB values
    const val BANNER_BG_HIGHWAY_DAY = 0xFF005A3C.toInt()
    const val BANNER_BG_HIGHWAY_NIGHT = 0xFF00402B.toInt()
    const val BANNER_BG_CITY_DAY = 0xFF0B1F42.toInt()
    const val BANNER_BG_CITY_NIGHT = 0xFF060E1F.toInt()
    const val BANNER_FG_WHITE = 0xFFFFFFFF.toInt()

    fun shouldShowThenManeuver(
        activeManeuver: RouteManeuver?,
        nextManeuver: RouteManeuver?,
        isHighwayContext: Boolean
    ): Boolean {
        if (activeManeuver == null || nextManeuver == null) return false
        val threshold = if (isHighwayContext || activeManeuver.isHighwayExitOrSplit) {
            HIGHWAY_THEN_MAX_METERS
        } else {
            CITY_THEN_MAX_METERS
        }
        return activeManeuver.lengthMeters <= threshold
    }

    fun middleEllipsizeStreetName(raw: String, maxChars: Int = 38): String {
        val clean = raw.trim()
        if (clean.length <= maxChars || maxChars < 10) return clean
        val keepEach = ((maxChars - 3) / 2).coerceAtLeast(3)
        val prefix = clean.substring(0, keepEach).trimEnd()
        val suffix = clean.substring(clean.length - keepEach).trimStart()
        return "$prefix … $suffix"
    }

    fun relativeLuminance(argb: Int): Double {
        fun linear(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        val r = linear((argb shr 16) and 0xFF)
        val g = linear((argb shr 8) and 0xFF)
        val b = linear(argb and 0xFF)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }
}
