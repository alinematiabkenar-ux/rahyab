package com.example

import com.example.i18n.AppLanguage
import com.example.i18n.stringsFor
import com.example.navigation.LatLon
import com.example.navigation.RoutingPackSelector
import org.junit.Assert.*
import org.junit.Test

/**
 * A10: Cross-state offline routing audit verifying border-buffered short crossings vs
 * long multi-state journeys across OR, WA, CA-N, and CA-S packs, plus bilingual user messaging.
 */
class AutomotiveCrossStateRoutingAuditTest {

    private val westCoastInstalled = setOf("or", "wa", "ca-north", "ca-south")

    // Canonical West Coast coordinates
    private val portlandOr = LatLon(45.5152, -122.6784)
    private val vancouverWa = LatLon(45.6387, -122.6615)
    private val eugeneOr = LatLon(44.0521, -123.0868)
    private val seattleWa = LatLon(47.6062, -122.3321)
    private val ashlandOr = LatLon(42.1946, -122.7095)
    private val reddingCaN = LatLon(40.5865, -122.3917)
    private val yrekaCaN = LatLon(41.7354, -122.6345)
    private val sacramentoCaN = LatLon(38.5816, -121.4944)
    private val fresnoCaN = LatLon(36.7378, -119.7871)
    private val bakersfieldCaS = LatLon(35.3733, -119.0187)
    private val losAngelesCaS = LatLon(34.0522, -118.2437)

    @Test
    fun portlandOrToVancouverWaRoutesInsideOregonBorderBuffer() {
        val result = RoutingPackSelector.selectPack(portlandOr, vancouverWa, westCoastInstalled)
        assertTrue("Expected Selected for Portland OR -> Vancouver WA, got $result", result is RoutingPackSelector.SelectionResult.Selected)
        val selected = result as RoutingPackSelector.SelectionResult.Selected
        assertEquals("or", selected.pack.code)
    }

    @Test
    fun eugeneOrToSeattleWaReturnsProtectiveCrossStateTooLong() {
        val result = RoutingPackSelector.selectPack(eugeneOr, seattleWa, westCoastInstalled)
        assertTrue("Expected CrossStateTooLong for Eugene OR -> Seattle WA, got $result", result is RoutingPackSelector.SelectionResult.CrossStateTooLong)
        val tooLong = result as RoutingPackSelector.SelectionResult.CrossStateTooLong
        assertEquals("or", tooLong.originPack?.code)
        assertEquals("wa", tooLong.destinationPack?.code)
    }

    @Test
    fun orToWaShortAndLongPairsBehavePredictably() {
        val shortCross = RoutingPackSelector.selectPack(portlandOr, vancouverWa, westCoastInstalled)
        assertTrue(shortCross is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (shortCross as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Portland OR (45.5152) sits inside WA's +0.45 deg southern buffer (minLat 45.5435 - 0.45 = 45.0935)
        val borderToSeattle = RoutingPackSelector.selectPack(portlandOr, seattleWa, westCoastInstalled)
        assertTrue(borderToSeattle is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("wa", (borderToSeattle as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Salem OR (44.9429) -> Seattle WA (47.6062) exceeds both OR and WA single-pack buffers
        val salemOr = LatLon(44.9429, -123.0351)
        val longCross = RoutingPackSelector.selectPack(salemOr, seattleWa, westCoastInstalled)
        assertTrue("Salem OR -> Seattle WA exceeds WA/OR single-pack buffer", longCross is RoutingPackSelector.SelectionResult.CrossStateTooLong)
    }

    @Test
    fun orToCaNorthShortBorderCrossingSelectsSinglePackWhileDeepTripReturnsCrossStateTooLong() {
        // Ashland OR -> Yreka CA-N lies within both OR and CA-N +0.45 deg latitude buffers
        val shortCross = RoutingPackSelector.selectPack(ashlandOr, yrekaCaN, westCoastInstalled)
        assertTrue("Expected Selected for Ashland OR -> Yreka CA-N, got $shortCross", shortCross is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (shortCross as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Eugene OR -> Redding CA-N exceeds any single pack's buffered bbox
        val longCross = RoutingPackSelector.selectPack(eugeneOr, reddingCaN, westCoastInstalled)
        assertTrue("Expected CrossStateTooLong for Eugene OR -> Redding CA-N, got $longCross", longCross is RoutingPackSelector.SelectionResult.CrossStateTooLong)
        val tooLong = longCross as RoutingPackSelector.SelectionResult.CrossStateTooLong
        assertEquals("or", tooLong.originPack?.code)
        assertEquals("ca-north", tooLong.destinationPack?.code)
    }

    @Test
    fun caNorthToCaSouthBorderOverlapSelectsSinglePackWhileLongTripReturnsCrossStateTooLong() {
        // Fresno (border region of ca-north / ca-south) -> Bakersfield lies within ca-south buffered bbox
        val borderRegion = RoutingPackSelector.selectPack(fresnoCaN, bakersfieldCaS, westCoastInstalled)
        assertTrue("Expected Selected for Fresno -> Bakersfield, got $borderRegion", borderRegion is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("ca-south", (borderRegion as RoutingPackSelector.SelectionResult.Selected).pack.code)

        // Sacramento (CA-N) -> Los Angeles (CA-S) exceeds single regional pack buffer
        val longCross = RoutingPackSelector.selectPack(sacramentoCaN, losAngelesCaS, westCoastInstalled)
        assertTrue("Expected CrossStateTooLong for Sacramento -> Los Angeles, got $longCross", longCross is RoutingPackSelector.SelectionResult.CrossStateTooLong)
        val tooLong = longCross as RoutingPackSelector.SelectionResult.CrossStateTooLong
        assertEquals("ca-north", tooLong.originPack?.code)
        assertEquals("ca-south", tooLong.destinationPack?.code)
    }

    @Test
    fun caSouthToOrReturnsCrossStateTooLongWhenAllWestCoastPacksInstalled() {
        val result = RoutingPackSelector.selectPack(losAngelesCaS, eugeneOr, westCoastInstalled)
        assertTrue("Expected CrossStateTooLong for Los Angeles CA-S -> Eugene OR, got $result", result is RoutingPackSelector.SelectionResult.CrossStateTooLong)
        val tooLong = result as RoutingPackSelector.SelectionResult.CrossStateTooLong
        assertEquals("ca-south", tooLong.originPack?.code)
        assertEquals("or", tooLong.destinationPack?.code)
    }

    @Test
    fun missingIntermediatePackReportsMissingStatesBeforeCrossStateTooLong() {
        // Only OR and CA-S installed (missing CA-N in corridor)
        val result = RoutingPackSelector.selectPack(losAngelesCaS, eugeneOr, setOf("or", "ca-south"))
        assertTrue("Expected MissingStates when CA-N is not installed, got $result", result is RoutingPackSelector.SelectionResult.MissingStates)
        val missingCodes = (result as RoutingPackSelector.SelectionResult.MissingStates).missingStates.map { it.code }
        assertTrue("Expected ca-north in missing states $missingCodes", "ca-north" in missingCodes || "ca" in missingCodes)
    }

    @Test
    fun reroutePreferredPackPinningPreservesActiveBorderPack() {
        val pinned = RoutingPackSelector.selectPack(
            origin = vancouverWa,
            destination = portlandOr,
            installedPackCodes = westCoastInstalled,
            preferredPackCode = "or"
        )
        assertTrue(pinned is RoutingPackSelector.SelectionResult.Selected)
        assertEquals("or", (pinned as RoutingPackSelector.SelectionResult.Selected).pack.code)
    }

    @Test
    fun bilingualCrossStateTooLongMessagesAreNonBlankAndActionable() {
        val en = stringsFor(AppLanguage.ENGLISH).routingCrossStateTooLong
        val fa = stringsFor(AppLanguage.PERSIAN).routingCrossStateTooLong
        assertTrue("English cross-state message must be actionable", en.isNotBlank() && en.contains("state", ignoreCase = true))
        assertTrue("Persian cross-state message must be actionable", fa.isNotBlank() && fa.contains("مرز"))
    }
}
