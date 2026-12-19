package com.example

import com.example.data.preferences.UserSettings
import com.example.diagnostics.GuidanceSurface
import com.example.diagnostics.GuidanceTraceEventType
import com.example.diagnostics.GuidanceTraceObservation
import com.example.diagnostics.GuidanceTraceStore
import com.example.i18n.AppLanguage
import com.example.i18n.EnglishStrings
import com.example.i18n.PersianStrings
import com.example.navigation.SpeechLifecycleState
import com.example.navigation.SpeechPriority
import com.example.navigation.SpeechTraceRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GuidanceTraceStoreTest {

    @Before
    fun setUp() {
        GuidanceTraceStore.resetForTesting()
    }

    @After
    fun tearDown() {
        GuidanceTraceStore.resetForTesting()
    }

    @Test
    fun disabledByDefault_recordsNothing() {
        assertFalse(GuidanceTraceStore.isEnabled)
        GuidanceTraceStore.record(
            surface = GuidanceSurface.PHONE_SCREEN,
            eventType = GuidanceTraceEventType.FOCUS_DECISION,
            observation = GuidanceTraceObservation.DECISION_ONLY,
            maneuverIndex = 2,
            alongRouteDistanceM = 500.0,
            speedMps = 13.4f,
            detail = "entered"
        )
        val snap = GuidanceTraceStore.snapshotNow()
        assertEquals(0, snap.records.size)
        assertEquals(0L, snap.totalRecorded)
    }

    @Test
    fun enabled_usesMonotonicClock_boundsRingBuffer_andSanitizesCoordinates() {
        var fakeNanos = 1_000_000L
        GuidanceTraceStore.setMonotonicClockForTesting {
            fakeNanos += 16_000_000L
            fakeNanos
        }
        GuidanceTraceStore.setEnabled(true, "OregonField")

        // Record more than MAX_EVENTS to confirm bounded ring buffer eviction
        repeat(GuidanceTraceStore.MAX_EVENTS + 15) { idx ->
            GuidanceTraceStore.record(
                surface = GuidanceSurface.ANDROID_AUTO_APP_SURFACE,
                eventType = GuidanceTraceEventType.CAMERA_COMMAND_SENT,
                observation = GuidanceTraceObservation.MEASURED_APP,
                maneuverIndex = idx % 8,
                alongRouteDistanceM = 400.0,
                speedMps = 15.0f,
                gpsAgeMs = 120L,
                settingsSummary = GuidanceTraceStore.summarizeSettings(UserSettings()),
                detail = if (idx == GuidanceTraceStore.MAX_EVENTS + 14) "near 44.0521, -123.0868 dest" else "step=$idx"
            )
        }

        val snap = GuidanceTraceStore.snapshotNow()
        assertEquals(GuidanceTraceStore.MAX_EVENTS, snap.records.size)
        assertEquals(15L, snap.droppedCount)
        assertEquals((GuidanceTraceStore.MAX_EVENTS + 15).toLong(), snap.totalRecorded)

        // Strictly monotonic timestamps
        for (i in 1 until snap.records.size) {
            assertTrue(snap.records[i].elapsedNanos > snap.records[i - 1].elapsedNanos)
        }

        // Coordinate pairs redacted and export explicitly notes unmeasured fields
        val export = GuidanceTraceStore.formatExportText(snap)
        assertFalse(export.contains("44.0521"))
        assertFalse(export.contains("-123.0868"))
        assertTrue(export.contains("[coord_redacted]"))
        assertTrue(export.contains("aa_host_template_pixels=unmeasured"))
        assertTrue(export.contains("physical_display_pixels=unmeasured"))
        assertTrue(export.contains("speaker_audibility=unmeasured"))
    }

    @Test
    fun speechTraceSink_separatesCallbacksFromAudibility_andOmitsUtteranceText() {
        GuidanceTraceStore.setEnabled(true, "speech_test")
        val sink = GuidanceTraceStore.speechTraceSink()
        val secretDestination = "123 Secret Home Drive"

        listOf(
            SpeechLifecycleState.SELECTED,
            SpeechLifecycleState.STARTED,
            SpeechLifecycleState.COMPLETED,
            SpeechLifecycleState.FAILED
        ).forEach { state ->
            sink.onTraceUpdated(
                SpeechTraceRecord(
                    instructionId = "id_${state.name}",
                    routeId = "r1",
                    maneuverIndex = 3,
                    stage = "approach_500m",
                    intendedText = "Turn right toward $secretDestination",
                    language = AppLanguage.ENGLISH,
                    priority = SpeechPriority.IMMINENT_MANEUVER,
                    segmentCount = 1,
                    completedSegments = if (state == SpeechLifecycleState.COMPLETED) 1 else 0,
                    selectedAtMs = 100L,
                    queuedAtMs = 110L,
                    startedAtMs = 120L,
                    finishedAtMs = 900L,
                    finalState = state,
                    errorCode = if (state == SpeechLifecycleState.FAILED) -1 else null
                )
            )
        }

        val records = GuidanceTraceStore.snapshotNow().records
        assertEquals(4, records.size)
        assertEquals(GuidanceTraceEventType.SPEECH_REQUEST, records[0].eventType)
        assertEquals(GuidanceTraceObservation.DECISION_ONLY, records[0].observation)
        assertEquals(GuidanceTraceEventType.TTS_START, records[1].eventType)
        assertEquals(GuidanceTraceEventType.TTS_DONE, records[2].eventType)
        assertEquals(GuidanceTraceEventType.TTS_ERROR, records[3].eventType)

        val export = GuidanceTraceStore.formatExportText()
        assertFalse("Personal utterance text must never leak into trace export", export.contains(secretDestination))
        assertTrue(export.contains("audible=unmeasured"))
    }

    @Test
    fun localizedStrings_existInEnglishAndPersian() {
        assertTrue(EnglishStrings.diagSectionGuidanceTrace.isNotBlank())
        assertTrue(EnglishStrings.diagGuidanceTraceCopyButton.isNotBlank())
        assertTrue(EnglishStrings.diagGuidanceTraceParkedOnlyNote.isNotBlank())
        assertTrue(PersianStrings.diagSectionGuidanceTrace.isNotBlank())
        assertTrue(PersianStrings.diagGuidanceTraceCopyButton.isNotBlank())
        assertTrue(PersianStrings.diagGuidanceTraceParkedOnlyNote.isNotBlank())

        val formattedEn = String.format(EnglishStrings.diagGuidanceTraceEventCountFormat, "12", "0", "s1")
        val formattedFa = String.format(PersianStrings.diagGuidanceTraceEventCountFormat, "۱۲", "۰", "s1")
        assertTrue(formattedEn.contains("12"))
        assertTrue(formattedFa.contains("۱۲"))
    }
}
