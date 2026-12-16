# CONNECT1 Status

> Note: `.git` is not present in this workspace environment, so `git pull` / `git push` are unavailable locally and noted transparently.

## Checklist
- [ ] C1 Record every car session attempt (`car/CarSessionAttemptLog.kt`, diagnostics section, and Copy all)
- [ ] C2 Fast, non-blocking car startup (`RahYabCarAppService.onCreate` -> first `onGetTemplate` < 300ms, defer MapLibre/VirtualDisplay, `onSurfaceAvailable` < 50ms)
- [ ] C3 Safe foreground service and permissions in the car path
- [ ] C4 Clean teardown and quick reconnect (generation guard, resource cleanup, live resource count == 0)
- [ ] C5 Battery restrictions check and connection help in Settings > Android Auto
- [ ] C6 `trace_attributes` on routes longer than 200 km
- [ ] C7 Cleanups (delete 6 duplicate `public/assets/aistudio/` files, fix Valhalla version log, `"not checked yet"` in Routing section)
- [ ] C8 Unit tests covering C1–C7
- [ ] C9 Final build, unit tests, and verification
