package com.example

import com.example.i18n.AppLanguage
import com.example.i18n.DistanceUnit
import com.example.map.NavigationFramePerfTracker
import com.example.navigation.ConsistentSpeechPolicy
import com.example.navigation.ManeuverType
import com.example.navigation.NonManeuverSpeechThrottler
import com.example.navigation.RouteManeuver
import com.example.navigation.SpeechPriority
import com.example.ui.components.BannerReadabilityPolicy
import com.example.ui.components.DriveDeclutterPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuideClarityAndPerfTest {

    // --- C1: Decluttered drive screen ---

    @Test
    fun c1_hidesSecondaryControlsAfterSixSecondsWhenMovingAboveThreeMps() {
        val t0 = 10_000L
        assertFalse(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true,
                speedMps = 5.0f,
                autoDeclutterEnabled = true,
                lastTouchElapsedMs = t0,
                revealUntilElapsedMs = 0L,
                nowElapsedMs = t0 + 5_999L
            )
        )
        assertTrue(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true,
                speedMps = 5.0f,
                autoDeclutterEnabled = true,
                lastTouchElapsedMs = t0,
                revealUntilElapsedMs = 0L,
                nowElapsedMs = t0 + 6_000L
            )
        )
    }

    @Test
    fun c1_staysVisibleWhenStoppedOrToggleDisabledOrDuringEightSecondTapReveal() {
        val t0 = 10_000L
        // Stopped (<= 3 m/s)
        assertFalse(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true, speedMps = 2.5f, autoDeclutterEnabled = true,
                lastTouchElapsedMs = t0, revealUntilElapsedMs = 0L, nowElapsedMs = t0 + 20_000L
            )
        )
        // Toggle OFF
        assertFalse(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true, speedMps = 12.0f, autoDeclutterEnabled = false,
                lastTouchElapsedMs = t0, revealUntilElapsedMs = 0L, nowElapsedMs = t0 + 20_000L
            )
        )
        // Map tapped at t1 -> revealed for 8 seconds
        val tapMs = 30_000L
        val revealUntil = tapMs + DriveDeclutterPolicy.REVEAL_ON_TAP_DURATION_MS
        assertFalse(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true, speedMps = 12.0f, autoDeclutterEnabled = true,
                lastTouchElapsedMs = tapMs, revealUntilElapsedMs = revealUntil, nowElapsedMs = tapMs + 7_999L
            )
        )
        assertTrue(
            DriveDeclutterPolicy.shouldHideSecondaryControls(
                isNavigating = true, speedMps = 12.0f, autoDeclutterEnabled = true,
                lastTouchElapsedMs = tapMs, revealUntilElapsedMs = revealUntil, nowElapsedMs = tapMs + 8_000L
            )
        )
    }

    // --- C2: Banner readability & conditional "then" line ---

    @Test
    fun c2_thenLineThresholdIs250mCityAnd800mHighway() {
        val next = dummyManeuver(index = 1, lengthMeters = 300.0)
        // City: 250 m passes, 260 m hides
        assertTrue(BannerReadabilityPolicy.shouldShowThenManeuver(dummyManeuver(0, 250.0), next, isHighwayContext = false))
        assertFalse(BannerReadabilityPolicy.shouldShowThenManeuver(dummyManeuver(0, 260.0), next, isHighwayContext = false))
        // Highway: 800 m passes, 850 m hides
        assertTrue(BannerReadabilityPolicy.shouldShowThenManeuver(dummyManeuver(0, 800.0), next, isHighwayContext = true))
        assertFalse(BannerReadabilityPolicy.shouldShowThenManeuver(dummyManeuver(0, 850.0), next, isHighwayContext = true))
    }

    @Test
    fun c2_middleEllipsizePreservesStartAndEndOfLongStreetName() {
        val shortName = "Franklin Blvd"
        assertEquals(shortName, BannerReadabilityPolicy.middleEllipsizeStreetName(shortName, 38))

        val longName = "Martin Luther King Junior Memorial Parkway Extension Westbound"
        val truncated = BannerReadabilityPolicy.middleEllipsizeStreetName(longName, 34)
        assertTrue(truncated.contains("…"))
        assertTrue(truncated.startsWith("Martin Luther"))
        assertTrue(truncated.endsWith("Westbound"))
        assertTrue(truncated.length <= 36)
    }

    @Test
    fun c2_dayAndNightBannerPalettesExceedSevenToOneContrastRatio() {
        val bgs = listOf(
            BannerReadabilityPolicy.BANNER_BG_HIGHWAY_DAY,
            BannerReadabilityPolicy.BANNER_BG_HIGHWAY_NIGHT,
            BannerReadabilityPolicy.BANNER_BG_CITY_DAY,
            BannerReadabilityPolicy.BANNER_BG_CITY_NIGHT
        )
        for (bg in bgs) {
            val ratio = BannerReadabilityPolicy.contrastRatio(BannerReadabilityPolicy.BANNER_FG_WHITE, bg)
            assertTrue("Contrast ratio $ratio must be >= 7.0", ratio >= BannerReadabilityPolicy.MIN_CONTRAST_RATIO)
        }
    }

    // --- C3: Consistent speech & 4-second non-maneuver throttle ---

    @Test
    fun c3_niceDistanceRoundingAndConsistentLeadPhrases() {
        assertEquals(50, ConsistentSpeechPolicy.roundNiceDistanceMeters(48.0))
        assertEquals(200, ConsistentSpeechPolicy.roundNiceDistanceMeters(212.0))
        assertEquals(500, ConsistentSpeechPolicy.roundNiceDistanceMeters(480.0))
        assertEquals(500, ConsistentSpeechPolicy.roundNiceDistanceFeet(485.0))
        assertEquals("In 500 feet,", ConsistentSpeechPolicy.formatConsistentLead(150.0, DistanceUnit.IMPERIAL, AppLanguage.ENGLISH))
        assertEquals("در ۲۰۰ متری،".replace("۲۰۰", "200"), ConsistentSpeechPolicy.formatConsistentLead(210.0, DistanceUnit.METRIC, AppLanguage.PERSIAN))
    }

    @Test
    fun c3_nonManeuverThrottlerLimitsAlertsToOnePerFourSecondsWithoutBlockingManeuvers() {
        val throttler = NonManeuverSpeechThrottler()
        assertTrue(throttler.shouldAllow(SpeechPriority.LOW_PRIORITY_ALERT, 1_000L))
        throttler.recordSpoken(SpeechPriority.LOW_PRIORITY_ALERT, 1_000L)

        // Within 4 s: another non-maneuver alert is throttled
        assertFalse(throttler.shouldAllow(SpeechPriority.CRITICAL_ALERT, 3_500L))
        assertFalse(throttler.shouldAllow(SpeechPriority.LOW_PRIORITY_ALERT, 4_999L))
        // Maneuver is NEVER blocked
        assertTrue(throttler.shouldAllow(SpeechPriority.IMMINENT_MANEUVER, 2_000L))
        assertTrue(throttler.shouldAllow(SpeechPriority.PREPARATION_MANEUVER, 2_500L))
        // At 4 s: allowed again
        assertTrue(throttler.shouldAllow(SpeechPriority.CRITICAL_ALERT, 5_000L))
    }

    // --- C4: Frame performance progressive reductions & restore ---

    @Test
    fun c4_degradesProgressivelyAfterTenSecondsAbove33msAndRestoresWhenStable() {
        val tracker = NavigationFramePerfTracker()
        var now = 0L

        // Feed 15 initial slow frames (45 ms -> p95 = 45 ms > 33 ms)
        repeat(15) {
            now += 45L
            tracker.recordFrameDuration(45.0, now)
        }
        assertEquals(0, tracker.degradationLevel) // not 10 s yet

        // Advance 10 s of slow frames -> Level 1 (3D buildings off)
        now += 10_100L
        val snap1 = tracker.recordFrameDuration(45.0, now)
        assertEquals(1, snap1.degradationLevel)
        assertTrue(snap1.disable3dBuildings)
        assertFalse(snap1.reduceLabelDensity)

        // Another 10 s of slow frames -> Level 2 (reduced label density)
        now += 10_100L
        val snap2 = tracker.recordFrameDuration(45.0, now)
        assertEquals(2, snap2.degradationLevel)
        assertTrue(snap2.reduceLabelDensity)

        // Another 10 s of slow frames -> Level 3 (reduced raster opacity)
        now += 10_100L
        val snap3 = tracker.recordFrameDuration(45.0, now)
        assertEquals(3, snap3.degradationLevel)
        assertTrue(snap3.reduceRasterOpacity)
        assertEquals(3, snap3.activeReductions.size)

        // Now feed 130 smooth 16 ms frames so rolling window p95 drops <= 25 ms
        repeat(130) {
            now += 16L
            tracker.recordFrameDuration(16.0, now)
        }
        // Sustain healthy p95 for 10 s -> steps back down from 3 to 2
        now += 10_100L
        val recovered = tracker.recordFrameDuration(16.0, now)
        assertEquals(2, recovered.degradationLevel)
        assertTrue(recovered.avgFps > 55.0)
    }

    private fun dummyManeuver(index: Int, lengthMeters: Double) = RouteManeuver(
        index = index,
        type = ManeuverType.RIGHT,
        instructionEn = "Turn right",
        streetNames = listOf("Oak St"),
        lengthMeters = lengthMeters,
        timeSeconds = 20.0,
        beginShapeIndex = 0,
        endShapeIndex = 5,
        lat = 44.0521,
        lon = -123.0868
    )
}
