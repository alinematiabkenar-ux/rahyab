package com.example.navigation

import com.example.i18n.AppLanguage
import com.example.i18n.BilingualFormatter

/**
 * L3: Formats natural traffic-light, stop-sign, and landmark maneuver phrases in English and Persian
 * for the last two cues of a city maneuver (`<= 400 m`).
 *
 * Rules:
 * - Never combines signal + landmark in one sentence.
 * - Far cues (`> 400 m`) keep distance phrasing (returns `null`).
 * - When lane phrasing also applies, lane sentence follows the turn sentence.
 */
object ReferencePhraseFormatter {

    private val PERSIAN_BRAND_READINGS = mapOf(
        "shell" to "شل",
        "chevron" to "شورون",
        "arco" to "آرکو",
        "76" to "۷۶",
        "exxon" to "اکسون",
        "mobil" to "موبیل",
        "bp" to "بی‌پی",
        "starbucks" to "استارباکس",
        "dutch bros" to "داچ بروز",
        "walgreens" to "والگرینز",
        "cvs" to "سی‌وی‌اس",
        "rite aid" to "رایت اید",
        "safeway" to "سیف‌وی",
        "fred meyer" to "فرد مایر",
        "walmart" to "والمارت",
        "target" to "تارگت",
        "costco" to "کاستکو",
        "mcdonald's" to "مک‌دونالدز",
        "mcdonalds" to "مک‌دونالدز",
        "burger king" to "برگر کینگ",
        "wendy's" to "وندیز",
        "subway" to "ساب‌وی",
        "taco bell" to "تاکو بل",
        "chase" to "چیس",
        "wells fargo" to "ولز فارگو",
        "bank of america" to "بنک آو آمریکا"
    )

    fun isEligibleLastTwoCityStages(stage: String, distanceMeters: Double, isHighway: Boolean, speedMps: Float): Boolean {
        if (isHighway || speedMps >= LandmarkReferenceResolver.CITY_MAX_SPEED_MPS) return false
        if (distanceMeters > RouteReferencePoints.REFERENCE_CUE_MAX_DISTANCE_M) return false
        if (stage.isEmpty()) return true
        return stage in setOf(
            NavigationSessionController.STAGE_CITY_1000FT,
            NavigationSessionController.STAGE_CITY_POST_SIGNAL,
            NavigationSessionController.STAGE_CITY_POST_SIGNAL_DIST,
            NavigationSessionController.STAGE_CITY_PRE_STOP_LINE,
            NavigationSessionController.STAGE_CITY_NOW
        )
    }

    fun persianCategoryWord(categoryKey: String): String = when (categoryKey) {
        "fuel" -> "پمپ بنزین"
        "fast_food", "restaurant" -> "رستوران"
        "coffee" -> "کافه"
        "pharmacy" -> "داروخانه"
        "supermarket", "convenience" -> "سوپرمارکت"
        "bank" -> "بانک"
        "hotel" -> "هتل"
        "car_wash" -> "کارواش"
        "school" -> "مدرسه"
        "hospital" -> "بیمارستان"
        "church" -> "کلیسا"
        "park" -> "پارک"
        else -> ""
    }

    fun englishCategoryNoun(categoryKey: String): String = when (categoryKey) {
        "fuel" -> "gas station"
        "coffee" -> "coffee shop"
        "car_wash" -> "car wash"
        "park" -> "park"
        else -> ""
    }

    fun formatSpokenReferenceTurn(
        maneuver: RouteManeuver,
        reference: ManeuverReference,
        language: AppLanguage,
        laneSentence: String? = null
    ): String? {
        val roadName = maneuver.streetNames.firstOrNull()?.trim().orEmpty()
        val turnCore = if (language == AppLanguage.PERSIAN) {
            persianTurnClause(maneuver.type, roadName)
        } else {
            englishTurnClause(maneuver.type, roadName)
        } ?: return null

        val sentence = when (reference) {
            is ManeuverReference.TrafficLight -> {
                if (reference.ordinal !in 1..RouteReferencePoints.MAX_COUNTED_SIGNALS) return null
                if (language == AppLanguage.PERSIAN) {
                    val ordFa = when (reference.ordinal) {
                        1 -> "بعدی"
                        2 -> "دوم"
                        else -> "سوم"
                    }
                    "سر چراغ $ordFa $turnCore."
                } else {
                    val ordEn = when (reference.ordinal) {
                        1 -> "next"
                        2 -> "second"
                        else -> "third"
                    }
                    "At the $ordEn traffic light, $turnCore."
                }
            }

            is ManeuverReference.StopSign -> {
                if (language == AppLanguage.PERSIAN) {
                    "سر تابلوی ایست $turnCore."
                } else {
                    "At the stop sign, $turnCore."
                }
            }

            is ManeuverReference.Landmark -> {
                if (language == AppLanguage.PERSIAN) {
                    val landmarkLabelFa = buildPersianLandmarkLabel(reference)
                    when (reference.placement) {
                        LandmarkPlacement.BEFORE_TURN -> "بعد از $landmarkLabelFa $turnCore."
                        LandmarkPlacement.AT_CORNER -> "سر $landmarkLabelFa $turnCore."
                    }
                } else {
                    val landmarkLabelEn = buildEnglishLandmarkLabel(reference)
                    val turnActionOnly = englishTurnVerb(maneuver.type) ?: return null
                    val ontoSuffix = if (roadName.isNotBlank()) " onto $roadName" else ""
                    val preposition = if (reference.placement == LandmarkPlacement.BEFORE_TURN) "after" else "at"
                    "${turnActionOnly.replaceFirstChar { it.uppercase() }} $preposition the $landmarkLabelEn$ontoSuffix."
                }
            }
        }

        val trimmedLane = laneSentence?.trim().orEmpty()
        return if (trimmedLane.isNotEmpty()) {
            val cleanLane = if (trimmedLane.endsWith(".") || trimmedLane.endsWith("۔")) trimmedLane else "$trimmedLane."
            "$sentence $cleanLane"
        } else {
            sentence
        }
    }

    /**
     * Evaluates eligibility (`<= 400 m`, city, last two cues) and formats the reference turn sentence
     * with trailing lane cue and optional back-to-back clause.
     */
    fun tryFormatReferenceInstruction(
        maneuver: RouteManeuver,
        distanceMeters: Double,
        language: AppLanguage,
        announcementStage: String,
        isHighway: Boolean,
        speedMps: Float,
        maneuverReference: ManeuverReference?,
        includeLaneGuidance: Boolean,
        isFinalStage: Boolean,
        effectiveDecision: LaneGuidanceDecision?,
        allowEmbeddedClause: Boolean,
        suppressPreWideningPositions: Boolean,
        mergedLaneSentence: String?,
        nextManeuver: RouteManeuver?
    ): String? {
        if (maneuverReference == null ||
            !isEligibleLastTwoCityStages(announcementStage, distanceMeters, isHighway, speedMps)
        ) return null
        val trailingLane = when {
            !mergedLaneSentence.isNullOrBlank() -> mergedLaneSentence
            allowEmbeddedClause && effectiveDecision != null ->
                LaneVoiceCueBuilder.buildStandaloneCue(effectiveDecision, maneuver.type, language)
            includeLaneGuidance && !isFinalStage && suppressPreWideningPositions && effectiveDecision != null ->
                LaneWideningVoiceHelper.buildPreWideningSideHintOnly(effectiveDecision, maneuver.type, language)
            includeLaneGuidance && !isFinalStage && effectiveDecision != null &&
                !effectiveDecision.shouldSkipLaneChangeInstruction &&
                effectiveDecision.confidence == LaneConfidence.LOW ->
                LaneVoiceCueBuilder.buildLowConfidenceSideHint(effectiveDecision, maneuver.type, language)
            else -> null
        }
        val refPhrase = formatSpokenReferenceTurn(maneuver, maneuverReference, language, trailingLane) ?: return null
        val followUpClause = nextManeuver?.let { VoicePhraseBuilder.buildBackToBackClause(it, language) }
        return if (!followUpClause.isNullOrBlank()) {
            val base = refPhrase.trimEnd('.', '۔')
            if (language == AppLanguage.PERSIAN) "$base، $followUpClause." else "$base, $followUpClause."
        } else refPhrase
    }

    /** Short visual badge text for TurnByTurnTopHud and Android Auto Step cues (L4). */
    fun formatShortBannerLabel(reference: ManeuverReference, language: AppLanguage): String = when (reference) {
        is ManeuverReference.TrafficLight -> {
            if (language == AppLanguage.PERSIAN) {
                when (reference.ordinal) {
                    1 -> "چراغ بعدی"
                    2 -> "چراغ دوم"
                    3 -> "چراغ سوم"
                    else -> "چراغ ${BilingualFormatter.formatNumber(reference.ordinal, language)}"
                }
            } else {
                when (reference.ordinal) {
                    1 -> "Next light"
                    2 -> "2nd light"
                    3 -> "3rd light"
                    else -> "Light ${reference.ordinal}"
                }
            }
        }
        is ManeuverReference.StopSign -> if (language == AppLanguage.PERSIAN) "تابلوی ایست" else "At stop sign"
        is ManeuverReference.Landmark -> {
            if (language == AppLanguage.PERSIAN) {
                val prefix = if (reference.placement == LandmarkPlacement.BEFORE_TURN) "بعد از" else "سر"
                "$prefix ${buildPersianLandmarkLabel(reference)}"
            } else {
                val prefix = if (reference.placement == LandmarkPlacement.BEFORE_TURN) "After" else "At"
                "$prefix ${reference.displayName}"
            }
        }
    }

    private fun buildEnglishLandmarkLabel(ref: ManeuverReference.Landmark): String {
        val base = ref.displayName.trim()
        val extraNoun = englishCategoryNoun(ref.categoryKey)
        return if (extraNoun.isNotEmpty() && !base.lowercase().contains(extraNoun)) {
            "$base $extraNoun"
        } else {
            base
        }
    }

    private fun buildPersianLandmarkLabel(ref: ManeuverReference.Landmark): String {
        val catWord = persianCategoryWord(ref.categoryKey)
        val rawName = ref.displayName.trim()
        val localizedName = PERSIAN_BRAND_READINGS[rawName.lowercase()]
            ?: PERSIAN_BRAND_READINGS[ref.brand.trim().lowercase()]
            ?: rawName
        if (catWord.isBlank()) return localizedName
        if (localizedName.contains(catWord)) return localizedName
        val ezafeWord = if (catWord.endsWith("ه")) "${catWord}ٔ" else catWord
        return "$ezafeWord $localizedName"
    }

    private fun englishTurnVerb(type: ManeuverType): String? = when (type) {
        ManeuverType.RIGHT -> "turn right"
        ManeuverType.SLIGHT_RIGHT -> "bear right"
        ManeuverType.SHARP_RIGHT -> "make a sharp right"
        ManeuverType.LEFT -> "turn left"
        ManeuverType.SLIGHT_LEFT -> "bear left"
        ManeuverType.SHARP_LEFT -> "make a sharp left"
        ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> "make a U-turn"
        else -> null
    }

    private fun englishTurnClause(type: ManeuverType, roadName: String): String? {
        val verb = englishTurnVerb(type) ?: return null
        return if (roadName.isNotBlank()) "$verb onto $roadName" else verb
    }

    private fun persianTurnClause(type: ManeuverType, roadName: String): String? {
        val verb = when (type) {
            ManeuverType.RIGHT -> "به راست بپیچید"
            ManeuverType.SLIGHT_RIGHT -> "کمی به راست بروید"
            ManeuverType.SHARP_RIGHT -> "تند به راست بپیچید"
            ManeuverType.LEFT -> "به چپ بپیچید"
            ManeuverType.SLIGHT_LEFT -> "کمی به چپ بروید"
            ManeuverType.SHARP_LEFT -> "تند به چپ بپیچید"
            ManeuverType.U_TURN_LEFT, ManeuverType.U_TURN_RIGHT -> "دور بزنید"
            else -> return null
        }
        return if (roadName.isNotBlank()) "$verb به $roadName" else verb
    }
}
