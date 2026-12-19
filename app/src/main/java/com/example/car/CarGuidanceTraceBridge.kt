package com.example.car

import com.example.data.preferences.UserSettings
import com.example.diagnostics.GuidanceSurface
import com.example.diagnostics.GuidanceTraceEventType
import com.example.diagnostics.GuidanceTraceObservation
import com.example.diagnostics.GuidanceTraceStore
import com.example.navigation.ActiveNavigationState

/**
 * Transition-deduplicated helper bridging Android Auto template updates into
 * [GuidanceTraceStore] without inflating [CarNavigationScreen.kt] or logging per frame.
 *
 * Host-controlled Android Auto lane/step template presentation is explicitly tagged
 * [GuidanceTraceObservation.HOST_UNMEASURED] because the app cannot observe head-unit pixels.
 */
object CarGuidanceTraceBridge {
    @Volatile
    private var lastLaneDecisionSig: String = ""

    @Volatile
    private var lastDiagramSig: String = ""

    fun onTripTemplatePushed(
        nav: ActiveNavigationState,
        settings: UserSettings,
        hasLanesAttached: Boolean
    ) {
        if (!GuidanceTraceStore.isEnabled) return
        val m = nav.displayedManeuver
        val mIdx = m?.index ?: -1
        val dec = nav.laneDecision?.takeIf { it.maneuverIndex == mIdx }
        val laneSig = "${nav.route?.id}|$mIdx|${dec?.confidence}|${dec?.preferredIndices}|${dec?.otherValidIndices}|${dec?.shouldSkipLaneChangeInstruction}"
        val dist = nav.displayedManeuverDistanceMeters.takeIf { it.isFinite() && it >= 0.0 }
        val spd = nav.currentSpeedMps.takeIf { it.isFinite() && it >= 0f }
        if (laneSig != lastLaneDecisionSig) {
            lastLaneDecisionSig = laneSig
            GuidanceTraceStore.record(
                surface = GuidanceSurface.ANDROID_AUTO_APP_SURFACE,
                eventType = GuidanceTraceEventType.LANE_DECISION,
                observation = GuidanceTraceObservation.DECISION_ONLY,
                maneuverIndex = mIdx,
                alongRouteDistanceM = dist,
                speedMps = spd,
                settingsSummary = GuidanceTraceStore.summarizeSettings(settings),
                dataAvailability = GuidanceTraceStore.summarizeDataAvailability(nav),
                detail = "slots=${dec?.slots?.size ?: 0} pref=${dec?.preferredIndices} other=${dec?.otherValidIndices}"
            )
        }
        val showPanel = CarLanePanelBitmapRenderer.shouldShowLanePanel(nav, settings.junctionPreviewEnabled)
        val diagSig = "${nav.route?.id}|$mIdx|panel=$showPanel|stepLanes=$hasLanesAttached|tf=${nav.turnFocusActive}"
        if (diagSig != lastDiagramSig) {
            lastDiagramSig = diagSig
            GuidanceTraceStore.record(
                surface = GuidanceSurface.ANDROID_AUTO_HOST_TEMPLATE,
                eventType = GuidanceTraceEventType.DIAGRAM_PRESENTATION,
                observation = GuidanceTraceObservation.HOST_UNMEASURED,
                maneuverIndex = mIdx,
                alongRouteDistanceM = dist,
                speedMps = spd,
                dataAvailability = GuidanceTraceStore.summarizeDataAvailability(nav),
                detail = "panelEligible=$showPanel stepLanes=$hasLanesAttached tf=${nav.turnFocusActive} pixels=unmeasured"
            )
        }
    }

    fun reset() {
        lastLaneDecisionSig = ""
        lastDiagramSig = ""
    }
}
