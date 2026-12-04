# RahYab Blue Route Line Gap Fix (ROUTELINE) Status

## Root Cause
`RouteOverlaySplitter.splitRemainingRouteExcludingOverlay` removes the primary route line along `overlayStartShapeIndex..overlayEndShapeIndex` at EVERY zoom level in `MapLibreMapContainer.kt` and `CarMapStyleHelper.kt`, while the lane overlay layers in `LaneMapLayerHelper.kt` only render at zoom `>= 15.0` (outgoing ramp at `14.5`). Below zoom 15 (normal driving zoom, overview, user-panned map, Android Auto), neither the lanes nor the blue route are drawn on that segment (up to ~1 km before the maneuver), showing a plain white street.

## Checklist
- [x] L1 — DONE: Unified zoom threshold (`LaneMapLayerHelper.LANE_OVERLAY_MIN_ZOOM = 15.0f`) across all 6 lane overlay layers (road base, target strips, outer edges, separators, outgoing ramp, arrows) and added `areLaneOverlayLayersReady(style)`
- [x] L2 — DONE: Added pure `RouteOverlaySplitter.extractOverlayGap(shape, snappedShapeIndex, overlay)`, registered `route-overlay-gap-source` + `route-overlay-gap-casing` + `route-overlay-gap` (`maxzoom = LANE_OVERLAY_MIN_ZOOM = 15.0`) at primary route stack position in `MapStyleOverlayLayers.kt`, and wired phone route effect in `MapLibreMapContainer.kt`
- [x] L3 — DONE: Added `RouteOverlaySplitter.resolveEffectiveOverlayForSplit` guarding splitter (`overlay = null` when not navigating, lane highlight OFF, lane layers not ready, no lane features, or `< 2` road base points) and clamping hidden segment (`<= 1000 m` highway, `<= 600 m` city, `<= 60 m` after maneuver); wired into `MapLibreMapContainer.kt` and `DriveScreen.kt`
- [x] L4 — DONE: Android Auto parity (`CarMapStyleHelper` / `CarMapSurfaceRenderer` use `"route-overlay-gap"` layer + `resolveEffectiveOverlayForSplit` guards/clamp + `laneLayersReady` tracking) and route preview (not navigating) never splits the route
- [x] L5 — DONE: Added `RouteLineGapFixTest.kt` (~315 lines) verifying randomized + demo split/gap coverage within 1 m, empty gap on null overlay, L3 guards, highway/city/after-maneuver clamp limits, `LANE_OVERLAY_MIN_ZOOM` & Phone/Car style JSON consistency, and route preview never splitting
- [x] FINAL — DONE: All ROUTELINE, WIDEN, LANEVOICE, LANEVIEW, PerStateRouting, TopBanner, and ArchitectureLineCount unit tests pass; APK compiled cleanly with zero errors; `versionCode` unchanged (58)
