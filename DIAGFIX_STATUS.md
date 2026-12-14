# RahYab DIAGFIX Status

Task: DIAGFIX — keep car diagnostics after disconnect, one complete copy, trace_attributes fallback, no online fetches while offline.

## Checklist
- [x] K1 Keep the last car session's diagnostics after disconnect — Added CarSessionDiagnosticsStore & CarSessionLifecycleBridge persisting last 5 sessions (no coordinates) to filesDir/diagnostics/last_car_session.json every 60s and on disconnect, with disconnected fallback in Car Screen/View/Sync diagnostics.
- [x] K2 One complete "Copy all" report — Added DiagnosticsFullReportBuilder with all 17 ordered sections (live or last car session), PreDriveSelfTestHistoryStore, and RouteDiagnosticsHistoryStore persisting last 5 routes across restarts.
- [x] K3 trace_attributes fallback when edge_walk fails — Added ValhallaTraceFallbackHelper deduping consecutive shape points and retrying once with map_snap (same attributes/filters) on both offline and online dev paths, recording traceMethod & traceFailureCount.
- [x] K4 No online fetches when there is no validated internet — Added ValidatedInternetGate (NET_CAPABILITY_VALIDATED) gating WeatherAlertsClient, ImageryPackManager, StatePackManager, MapUpdateCheckWorker, VoicePackManager/ExtraVoiceManifestStore, and PhotonSearchClient with 0 HTTP calls/errors while offline and 30-min throttled NetworkCallback retry.
- [x] K5 Tests — Added DiagFixCarAndReportTest (K1 persistence/5-session rotation/no-coords, K2 17-section Copy all connected & disconnected + persisted 5-route history) and DiagFixTraceAndOnlineGateTest (K3 dedupe + single map_snap retry with identical filters, K4 0 HTTP/0 error log without NET_CAPABILITY_VALIDATED + 30-min retry throttle).
- [x] K6 Final check — Full unit test suite passed (391/391, 0 failures), debug APK built cleanly, all new Kotlin files < 400 lines, zero existing files grew, versionCode/versionName untouched.
