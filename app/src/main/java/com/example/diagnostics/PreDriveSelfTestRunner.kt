package com.example.diagnostics

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.RahYabApplication
import com.example.car.CarScreenDiagnosticsStore
import com.example.car.CarViewDiagnosticsStore
import com.example.data.packs.ValhallaPerStateStorage
import com.example.i18n.AppLanguage
import com.example.navigation.LocationReadinessState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class PreDriveCheckStatus {
    PASS,
    WARNING,
    FAIL,
    NOT_TESTED
}

data class PreDriveCheckItem(
    val id: String,
    val titleEn: String,
    val titleFa: String,
    val status: PreDriveCheckStatus,
    val detailEn: String,
    val detailFa: String
) {
    fun title(lang: AppLanguage): String = if (lang == AppLanguage.PERSIAN) titleFa else titleEn
    fun detail(lang: AppLanguage): String = if (lang == AppLanguage.PERSIAN) detailFa else detailEn
}

data class PreDriveSelfTestReport(
    val timestampMs: Long,
    val checks: List<PreDriveCheckItem>
) {
    val overallStatus: PreDriveCheckStatus
        get() = when {
            checks.any { it.status == PreDriveCheckStatus.FAIL } -> PreDriveCheckStatus.FAIL
            checks.any { it.status == PreDriveCheckStatus.WARNING } -> PreDriveCheckStatus.WARNING
            checks.all { it.status == PreDriveCheckStatus.PASS } -> PreDriveCheckStatus.PASS
            else -> PreDriveCheckStatus.WARNING
        }
}

/**
 * Asynchronous, 100% local offline Pre-Drive Self-Test (DRIVE-READY D15).
 *
 * Strictly distinguishes PASS, WARNING, FAIL, and NOT_TESTED — never reports false PASS
 * for unverified items (such as unplugged Android Auto head unit or missing packs).
 */
object PreDriveSelfTestRunner {

    suspend fun run(
        app: RahYabApplication,
        nowMs: Long = System.currentTimeMillis()
    ): PreDriveSelfTestReport = withContext(Dispatchers.IO) {
        val checks = mutableListOf<PreDriveCheckItem>()
        val settings = app.navigationHub.latestSettings.value

        // 1–3. Independent per-state Offline Map Packs, Search, and Routing validation (A5)
        val navState = app.navigationHub.navigationState.value
        val activeDest = navState.route?.shape?.lastOrNull()
        val packAudit = PerStatePackHealthValidator.auditAllPacks(
            context = app,
            packManager = app.packManager,
            referenceLocation = app.navigationHub.getCurrentReferenceLocation(),
            activeDestination = activeDest,
            isNavigationActive = navState.isNavigating,
            runRoutingSelfTest = { code -> app.routingEngine.runPackSelfTest(code) }
        )
        checks += packAudit.overallCheck
        packAudit.perState.forEach { checks += it.toCheckItem() }
        checks += packAudit.searchSummaryCheck
        checks += packAudit.routingSummaryCheck

        // 4. Voice Engine & Language Readiness
        val ttsDiag = runCatching { app.voiceGuidanceManager.refreshTtsDiagnostics() }.getOrNull()
        val hasBuiltInFa = runCatching { app.voiceGuidanceManager.hasBuiltInPersianInstalled() }.getOrDefault(false)
        val wantsFa = settings.voiceConfig.voiceLanguageOverride.resolveLanguage(settings.language) == AppLanguage.PERSIAN
        checks += when {
            !settings.voiceGuidanceEnabled -> PreDriveCheckItem(
                id = "voice_engine",
                titleEn = "Voice Guidance",
                titleFa = "راهنمای صوتی",
                status = PreDriveCheckStatus.WARNING,
                detailEn = "Voice guidance is muted in Settings.",
                detailFa = "راهنمای صوتی در تنظیمات بی‌صدا شده است."
            )
            wantsFa && (hasBuiltInFa || ttsDiag?.isPersianInstalled == true) -> PreDriveCheckItem(
                id = "voice_engine",
                titleEn = "Voice Guidance",
                titleFa = "راهنمای صوتی",
                status = PreDriveCheckStatus.PASS,
                detailEn = if (hasBuiltInFa) "Built-in offline Persian voice ready." else "System Persian TTS ready.",
                detailFa = if (hasBuiltInFa) "صدای آفلاین فارسی آماده است." else "موتور گفتار فارسی سیستم آماده است."
            )
            wantsFa -> PreDriveCheckItem(
                id = "voice_engine",
                titleEn = "Voice Guidance",
                titleFa = "راهنمای صوتی",
                status = PreDriveCheckStatus.WARNING,
                detailEn = "Persian voice not installed; will fall back to English TTS.",
                detailFa = "صدای فارسی نصب نشده؛ از صدای انگلیسی سیستم استفاده می‌شود."
            )
            ttsDiag?.isInitialized == true -> PreDriveCheckItem(
                id = "voice_engine",
                titleEn = "Voice Guidance",
                titleFa = "راهنمای صوتی",
                status = PreDriveCheckStatus.PASS,
                detailEn = "English voice guidance ready.",
                detailFa = "راهنمای صوتی انگلیسی آماده است."
            )
            else -> PreDriveCheckItem(
                id = "voice_engine",
                titleEn = "Voice Guidance",
                titleFa = "راهنمای صوتی",
                status = PreDriveCheckStatus.WARNING,
                detailEn = "System TTS is still initializing or unavailable.",
                detailFa = "موتور گفتار سیستم هنوز آماده نشده یا در دسترس نیست."
            )
        }

        // 5. GPS & Location Permission
        val readiness = app.locationTracker.refreshReadiness()
        checks += when (readiness) {
            LocationReadinessState.READY -> PreDriveCheckItem(
                id = "gps_readiness",
                titleEn = "GPS & Location",
                titleFa = "موقعیت‌یاب GPS",
                status = PreDriveCheckStatus.PASS,
                detailEn = "Valid recent GPS fix acquired.",
                detailFa = "موقعیت معتبر GPS دریافت شده است."
            )
            LocationReadinessState.WAITING_FOR_GPS -> PreDriveCheckItem(
                id = "gps_readiness",
                titleEn = "GPS & Location",
                titleFa = "موقعیت‌یاب GPS",
                status = PreDriveCheckStatus.WARNING,
                detailEn = "Permission & Location ON, waiting for outdoor satellite fix.",
                detailFa = "مجوز و مکان فعال است؛ در انتظار دریافت سیگنال ماهواره در فضای باز."
            )
            LocationReadinessState.PERMISSION_NEEDED -> PreDriveCheckItem(
                id = "gps_readiness",
                titleEn = "GPS & Location",
                titleFa = "موقعیت‌یاب GPS",
                status = PreDriveCheckStatus.FAIL,
                detailEn = "Location permission is not granted.",
                detailFa = "مجوز دسترسی به موقعیت مکانی داده نشده است."
            )
            LocationReadinessState.LOCATION_OFF -> PreDriveCheckItem(
                id = "gps_readiness",
                titleEn = "GPS & Location",
                titleFa = "موقعیت‌یاب GPS",
                status = PreDriveCheckStatus.FAIL,
                detailEn = "Device Location Services are turned off.",
                detailFa = "سرویس موقعیت مکانی گوشی خاموش است."
            )
        }

        // 6. Foreground Navigation Service & Notifications
        checks += evaluateNotificationAndServiceCheck(app)

        // 7. Android Auto Connection (never false PASS when unplugged!)
        val carDiag = CarScreenDiagnosticsStore.state.value
        val carView = CarViewDiagnosticsStore.snapshot()
        checks += if (carView.carConnected && carView.car.mapWidthPx > 0 && carView.car.mapHeightPx > 0) {
            PreDriveCheckItem(
                id = "android_auto",
                titleEn = "Android Auto Display",
                titleFa = "نمایشگر Android Auto",
                status = PreDriveCheckStatus.PASS,
                detailEn = "Connected (API ${carDiag.carApiLevel}, ${carView.car.mapWidthPx}x${carView.car.mapHeightPx}).",
                detailFa = "متصل است (API ${carDiag.carApiLevel}، ${carView.car.mapWidthPx}x${carView.car.mapHeightPx})."
            )
        } else {
            PreDriveCheckItem(
                id = "android_auto",
                titleEn = "Android Auto Display",
                titleFa = "نمایشگر Android Auto",
                status = PreDriveCheckStatus.NOT_TESTED,
                detailEn = "Not connected to car head unit; verify after plugging into vehicle.",
                detailFa = "به نمایشگر خودرو متصل نیست؛ پس از اتصال به خودرو بررسی کنید."
            )
        }

        PreDriveSelfTestReport(timestampMs = nowMs, checks = checks)
    }

    internal fun evaluateNotificationAndServiceCheck(context: Context): PreDriveCheckItem {
        val hasLoc = ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED || ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasLoc) {
            return PreDriveCheckItem(
                id = "foreground_service",
                titleEn = "Background Navigation Service",
                titleFa = "سرویس مسیریابی پس‌زمینه",
                status = PreDriveCheckStatus.FAIL,
                detailEn = "Location permission required for background navigation service.",
                detailFa = "برای سرویس مسیریابی پس‌زمینه مجوز موقعیت لازم است."
            )
        }
        val notifGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        return if (notifGranted) {
            PreDriveCheckItem(
                id = "foreground_service",
                titleEn = "Background Navigation Service",
                titleFa = "سرویس مسیریابی پس‌زمینه",
                status = PreDriveCheckStatus.PASS,
                detailEn = "Foreground location service and notification permissions ready.",
                detailFa = "مجوز سرویس مسیریابی و اعلان‌ها آماده است."
            )
        } else {
            PreDriveCheckItem(
                id = "foreground_service",
                titleEn = "Background Navigation Service",
                titleFa = "سرویس مسیریابی پس‌زمینه",
                status = PreDriveCheckStatus.WARNING,
                detailEn = "Notification permission denied; background banner may be hidden.",
                detailFa = "مجوز اعلان داده نشده است؛ ممکن است اعلان مسیریابی نمایش داده نشود."
            )
        }
    }
}
