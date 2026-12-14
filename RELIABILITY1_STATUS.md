# RELIABILITY1 Status

TASK: RELIABILITY1 - make hidden failures visible and survivable: process exit reasons, memory pressure, crash-loop safe mode, main-thread stall capture.

## Checklist
- [x] R1 Record why the process ended (native crashes, ANRs, low-memory kills) — added ProcessExitRecorder (API 30+ async recording, 64 KB trace cap, last 5 trace files), wired into RahYabApplication, Diagnostics UI, and Copy all right after App & Device.
- [x] R2 Respond to memory pressure — implemented MemoryPressureManager and RahYabApplication.onTrimMemory (trims prerender cache, secondary TTS model, secondary Valhalla engine, search cache, and idle translit dictionary on critical; logs trim events to diagnostics).
- [x] R3 Crash-loop safe mode — implemented CrashLoopGuard (feature context tagging, 2 crashes/ANRs in 10 min triggers temporary safe mode overriding map mode, built-in voice, and last crash feature without modifying saved settings; phone banner + Android Auto CarToast + 30 min auto-clear).
- [x] R4 Main-thread stall capture — implemented MainThreadStallWatchdog (250 ms tick, >700 ms stall capture of top 15 frames once per stall, 20/hr rate limit, foreground/car session lifecycle gating, Diagnostics UI card + Copy all section).
- [x] R5 Tests (unit tests, no device needed) — added Reliability1HardeningTest covering R1 (new-only exits, 64 KB cap, 5 trace files, off-main-thread async, Copy all order), R2 (RUNNING_LOW secondary TTS/Valhalla eviction + reload + CRITICAL dict trim), R3 (2-in-10-min safe mode, 1-crash no-op, untouched saved settings, 30-min auto-clear & manual restore), R4 (900 ms stall single capture, top 15 frames, 20/hr cap).
- [x] R6 Final check — `:app:testDebugUnitTest` (all existing + new R5 unit tests, including `ArchitectureLineCountTest`), `:app:assembleDebug`, and `compile_applet` all passed; all new Kotlin files are < 400 lines; versionCode/versionName/workflows/data-pipeline untouched. (Git push not run because `.git` is not present in this cloud workspace.)
