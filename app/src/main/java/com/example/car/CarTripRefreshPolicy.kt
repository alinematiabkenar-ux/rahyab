package com.example.car

import androidx.car.app.model.Distance
import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter
import com.example.i18n.DistanceUnit
import com.example.navigation.ActiveNavigationState
import com.example.navigation.LaneGuidanceDecision
import kotlin.math.roundToInt

/**
 * S7: Snapshot of user-visible Android Auto trip/maneuver panel content formatted using the
 * exact same [BilingualFormatter] helper as the phone screen.
 */
data class CarTripUiSignature(
    val maneuverIndex: Int,
    val focusManeuverIndex: Int,
    val isRerouting: Boolean,
    val hasArrived: Boolean,
    val showLaneStrip: Boolean,
    val laneDecision: LaneGuidanceDecision?,
    val displayedDistanceText: String,
    val remainingDistanceText: String,
    val etaText: String
)

object CarTripRefreshPolicy {
    const val MIN_CONTENT_REFRESH_INTERVAL_MS = 500L

    fun buildSignature(
        nav: ActiveNavigationState,
        unit: DistanceUnit,
        language: AppLanguage
    ): CarTripUiSignature = CarTripUiSignature(
        maneuverIndex = nav.currentManeuverIndex,
        focusManeuverIndex = nav.turnFocusManeuverIndex,
        isRerouting = nav.isRerouting,
        hasArrived = nav.hasArrived,
        showLaneStrip = nav.showLaneStrip,
        laneDecision = nav.laneDecision,
        displayedDistanceText = BilingualFormatter.formatDistance(nav.displayedManeuverDistanceMeters, unit, language),
        remainingDistanceText = BilingualFormatter.formatDistance(nav.remainingDistanceMeters, unit, language),
        etaText = BilingualFormatter.formatDuration(nav.remainingTimeSeconds, language)
    )

    fun shouldRefresh(
        previous: CarTripUiSignature?,
        current: CarTripUiSignature,
        nowElapsedMs: Long,
        lastRefreshElapsedMs: Long
    ): Boolean {
        if (previous == null || lastRefreshElapsedMs == 0L) return true
        val criticalChange = previous.maneuverIndex != current.maneuverIndex ||
            previous.focusManeuverIndex != current.focusManeuverIndex ||
            previous.isRerouting != current.isRerouting ||
            previous.hasArrived != current.hasArrived ||
            previous.showLaneStrip != current.showLaneStrip ||
            previous.laneDecision != current.laneDecision
        if (criticalChange) return true
        val contentChanged = previous.displayedDistanceText != current.displayedDistanceText ||
            previous.remainingDistanceText != current.remainingDistanceText ||
            previous.etaText != current.etaText
        return contentChanged && (nowElapsedMs - lastRefreshElapsedMs) >= MIN_CONTENT_REFRESH_INTERVAL_MS
    }

    /**
     * S7: Aligns Android Auto [Distance] rounding and unit breakpoints with
     * [BilingualFormatter.formatDistance] so car and phone show the exact same rounded distance.
     */
    fun toPhoneAlignedCarDistance(meters: Double, unit: DistanceUnit): Distance {
        val safeMeters = meters.coerceAtLeast(0.0)
        return if (unit == DistanceUnit.METRIC) {
            val km = safeMeters / 1000.0
            when {
                km >= 10.0 -> Distance.create(km.roundToInt().toDouble(), Distance.UNIT_KILOMETERS)
                km >= 0.5 -> Distance.create((km * 10.0).roundToInt() / 10.0, Distance.UNIT_KILOMETERS_P1)
                else -> {
                    val roundedMeters = ((safeMeters / 10.0).roundToInt() * 10).coerceAtLeast(10)
                    Distance.create(roundedMeters.toDouble(), Distance.UNIT_METERS)
                }
            }
        } else {
            val miles = safeMeters / 1609.344
            when {
                miles >= 10.0 -> Distance.create(miles.roundToInt().toDouble(), Distance.UNIT_MILES)
                miles >= 0.2 -> Distance.create((miles * 10.0).roundToInt() / 10.0, Distance.UNIT_MILES_P1)
                else -> {
                    val feet = safeMeters * 3.28084
                    val roundedFeet = ((feet / 50.0).roundToInt() * 50).coerceAtLeast(50)
                    Distance.create(roundedFeet.toDouble(), Distance.UNIT_FEET)
                }
            }
        }
    }
}
