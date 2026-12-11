package com.example.voice

/**
 * F3: Resolves an alternate installed Persian-capable built-in voice when the user's selected
 * Persian voice FAILED its self-test, without changing the saved selection.
 *
 * Rules:
 * - Returns null if the selected voice did NOT fail (PASS or untested counts as usable).
 * - Otherwise picks the first other installed Persian-capable voice (in catalog order) whose
 *   self-test PASSED.
 * - If none explicitly PASSED, picks the first other installed Persian-capable voice with no
 *   result yet (untested counts as usable).
 * - Returns null only when every installed Persian-capable voice FAILED (or none other exists).
 */
object PersianVoiceFallbackResolver {

    fun findFallbackSpec(
        selectedVoiceId: String,
        installedVoiceIds: Set<String>,
        selfTestResults: Map<String, VoiceSelfTestResult>,
        expectedLibVersion: String = VoiceSelfTest.SHERPA_LIB_VERSION
    ): VoicePackSpec? {
        val selectedRes = selfTestResults[selectedVoiceId]?.takeIf { it.libVersion == expectedLibVersion }
        if (selectedRes?.status != VoiceSelfTestStatus.FAIL) return null

        val others = VoicePackCatalog.allPersianVoices().filter { spec ->
            spec.id != selectedVoiceId && spec.id in installedVoiceIds
        }
        val firstPassed = others.firstOrNull { spec ->
            val r = selfTestResults[spec.id]?.takeIf { it.libVersion == expectedLibVersion }
            r?.status == VoiceSelfTestStatus.PASS
        }
        if (firstPassed != null) return firstPassed

        return others.firstOrNull { spec ->
            val r = selfTestResults[spec.id]?.takeIf { it.libVersion == expectedLibVersion }
            r == null
        }
    }

    fun findFallbackPack(
        selectedVoiceId: String,
        packManager: VoicePackManager,
        selfTest: VoiceSelfTest
    ): Pair<VoicePackSpec, InstalledVoicePack>? {
        if (!selfTest.isVoiceFailed(selectedVoiceId)) return null
        val others = VoicePackCatalog.allPersianVoices().filter { it.id != selectedVoiceId }
        val passed = others.firstNotNullOfOrNull { spec ->
            val pack = packManager.getInstalledVoice(spec.id) ?: return@firstNotNullOfOrNull null
            if (selfTest.getResult(spec.id)?.status == VoiceSelfTestStatus.PASS) spec to pack else null
        }
        if (passed != null) return passed
        return others.firstNotNullOfOrNull { spec ->
            val pack = packManager.getInstalledVoice(spec.id) ?: return@firstNotNullOfOrNull null
            if (!selfTest.isVoiceFailed(spec.id)) spec to pack else null
        }
    }
}
