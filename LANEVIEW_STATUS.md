# RahYab Big, Clear Lane View Status

## Checklist
- [x] V0 — DONE (Audit, no code change — findings below)
- [x] V1 — DONE: Shared pure-Kotlin `LaneTierPalette` (`STRONG` #1E88E5 @ 0.95, `LIGHT` #64B5F6 @ 0.85, `ASPHALT` #3A3F47/#2A2E35 w/ 60% white arrows, `RESTRICTED` asphalt + diamond/HOV mark never target, VALID->STRONG when no ACTIVE, LOW confidence no blue) wired across map overlay, top panel, lane banner, junction view, and Android Auto lanes image
- [x] V2 — DONE: On-map lane overlay redesign (`RouteOverlaySplitter`, `LaneOverlayBuilder`, `LaneOverlayGeometryHelper`, `LaneMapArrowBitmapFactory`, `LaneMapLayerHelper`, `MapLibreMapContainer`, `DriveScreen`, `CarMapStyleHelper`, `CarMapSurfaceRenderer`, `RahYabViewModelTurnFocus`): opaque road base (`#3A3F47`/`#2A2E35`), solid white outer edges, white dashed separators (2–4 px), 1.5x lane widths (z18 = 22.8 px), V1 tier fills, arrows in every lane (150 m + 40 m large, 100% target / 60% inactive white + HOV diamond), route line & chevrons split/hidden along overlay segment, Turn Focus early-draw fallback capped at 250 m city / 500 m highway when uncertain, LOW confidence road/markings/arrows without blue fill
- [x] V3 — DONE: Top lane panel (`LanePanelVisibilityPolicy`, `FullLaneDiagramOverlay`, `FullLaneDiagramParts`, `TurnByTurnTopHud`, `DriveTopOverlay`, `RahYabViewModelTurnFocus`, `RahYabViewModelNavigationStep`, `TurnFocusSessionTracker`, `RahYabNavigationHub`): full Turn Focus window & lane-strip-only 600 m window for >= 2 lanes including LOW confidence (all lanes/arrows rendered with zero blue fill + side-hint footer), ~26% portrait height (114 dp boxes) / ~38% landscape width cap, distance countdown + exit badge + street label header, replaces small lane banner, keeps compact mode with Junction View using V1 tiers, keeps wrong-lane & wrong-exit buttons reachable
- [x] V4 — DONE: Android Auto (`CarLaneBitmapRenderer` V1 tiers w/ `STRONG`/`LIGHT`/`ASPHALT`/`RESTRICTED` diamond, new `CarLanePanelBitmapRenderer` 500x260 px bitmap wired in `CarNavigationScreen` via `RoutingInfo.setJunctionImage` during Turn Focus when no highway Junction View is active, and car map overlay V2 design via `CarMapStyleHelper` + `RouteOverlaySplitter`)
- [x] V5 — SUPERSEDED by LANEVOICE (blue-lane phrase superseded by spoken lane position instructions in LANEVOICE S1–S5)
- [x] V6 — DONE: Simulation (`LaneDemoScenarios.buildFourLaneTwoBlueWithHovRoute`, `RahYabViewModelSimulation.startFourLaneTwoBlueHovDemoImpl`, `SettingsAndAboutScreen` 1-tap launch button + EN/FA strings; I-5 & Eugene city simulation lane enrichment verified intact)
- [x] V7 — DONE: `LaneViewRedesignTest.kt` (Robolectric native graphics) covering V1 tiers, V2 1.5x width scaling & arrows in every lane & route split/hide & LOW confidence & 250 m/500 m uncertain draw cap, V3 top panel visibility & landscape/portrait sizing, V4 CarLaneBitmapRenderer & CarLanePanelBitmapRenderer pixel-level tier verification, and V6 4-lane 2-blue + HOV demo
- [x] FINAL — DONE: All 21 unit test suites pass (`BUILD SUCCESSFUL`) and APK builds with zero errors (V5 superseded by LANEVOICE)

---

## V0 Audit Findings (No Code Change)

### Cause 1 — Non-target lanes nearly invisible & VALID lanes dropped when ACTIVE exists: **CONFIRMED**
- `app/src/main/java/com/example/map/LaneMapLayerHelper.kt:110-121`: `LAYER_LANE_NON_TARGET` renders non-target lanes as `#64748B` at `lineOpacity(0.58f)` with no opaque asphalt base band underneath, so non-target lanes fade into the map (especially at night).
- `app/src/main/java/com/example/map/LaneOverlayBuilder.kt:151-158`: when `hasPreferredActive` is true, `targetFlags` sets `isTarget = true` **only** for `ACTIVE` lanes and marks `VALID` lanes as `isTarget = false`. Thus a road with one `ACTIVE` + one `VALID` lane shows only ONE blue lane on the map.
- `app/src/main/java/com/example/map/LaneOverlayBuilder.kt:209-211`: `arrowMarkers` is built only for `laneFeatures.filter { it.isTarget }`, leaving non-target lanes completely blank without arrows.

### Cause 2 — Lane width too narrow at focus zoom (~8–15 px): **CONFIRMED**
- `app/src/main/java/com/example/map/LaneMapLayerHelper.kt:76-84`: `laneWidthExpr` stops are `16 -> 4.0f`, `17 -> 7.8f`, `18 -> 15.2f`, `19 -> 30.0f`, `20 -> 58.0f`, yielding only ~8–15 px per lane at focus zoom levels 17–18.

### Cause 3 — Normal blue route line runs under the lane overlay: **CONFIRMED**
- `app/src/main/java/com/example/ui/components/MapLibreMapContainer.kt:283-323` and `app/src/main/java/com/example/car/CarMapStyleHelper.kt:66-83`: write the full remaining route (`splitIdx..shape.lastIndex`) into `SOURCE_PRIMARY_ROUTE`, feeding `LAYER_PRIMARY_ROUTE_CASING`, `LAYER_PRIMARY_ROUTE`, and `LAYER_ROUTE_CHEVRONS` (`MapStyleOverlayLayers.kt:94-175`). The route line and chevrons are never hidden or split along the lane-overlay segment, causing the blue route line and narrow blue lane strip to visually merge.

### Cause 4 — Lanes drawn only on final certain-count approach (missing for most of focus window): **CONFIRMED**
- `app/src/main/java/com/example/map/LaneOverlayBuilder.kt:163-171` delegates to `LaneGuidanceValidator.computeApproachDrawDistanceMeters(...)` (`LaneGuidanceValidator.kt:45-75`). When `edgeLaneCountsByShapeIndex` hits an edge upstream with `|edgeCount - maneuverLaneCount| > 1`, it immediately stops and returns that short distance (or returns `null` at line 171 if `< 5.0 m`), leaving most of the Turn Focus approach with no on-map lanes.
- Additionally, `DriveScreen.kt:185`, `CarMapStyleHelper.kt:135`, and `LaneMapLayerHelper.kt:193` suppress the entire map overlay whenever `laneConfidence == LaneConfidence.LOW`.

### Cause 5 — VALID tier in top panel is too faint (~0.34 alpha) and blends with INACTIVE: **CONFIRMED**
- `app/src/main/java/com/example/ui/components/FullLaneDiagramOverlay.kt:146`: `validBg = accentBase.copy(alpha = if (isNightMode) 0.28f else 0.34f)` over a dark `#0B1220`/`#1E293B` surface, looking nearly identical to `inactiveBg` (`#334155`/`#475569`).
- `app/src/main/java/com/example/ui/components/LaneGuidanceBannerRow.kt:150-154` uses white at `0.16f`/`0.24f` alpha for `VALID`, and `app/src/main/java/com/example/car/CarLaneBitmapRenderer.kt:81-84` uses `Color.argb(105, 30, 136, 229)` (~0.41 alpha).

### When `dedicated_lane_panel` is hidden today (all conditions, including confidence cases)
1. **Top-level HUD absent** (`DriveTopOverlay.kt:119`): hidden when `!navState.isNavigating || navState.displayedManeuver == null`.
2. **Rerouting** (`NavigationHudComponents.kt:185`): hidden when `isRerouting == true`.
3. **Neither lane strip nor Turn Focus active** (`NavigationHudComponents.kt:186`, `DriveTopOverlay.kt:128,152`):
   - Hidden outside `TravelMode.DRIVE` (`isDriveMode == false`).
   - `showLaneStrip` (`NavigationSessionController.kt:237-238`) is false when `hasArrived`, `isOffRouteNow`, `shouldReroute`, `isRerouting`, `upcomingManeuver.lanes.isEmpty()`, or `distToNextManeuver > laneWindowMeters`.
   - Turn Focus only sets `showLaneStrip = true` when `laneDecision?.shouldShowFullDiagram == true` (`RahYabViewModelTurnFocus.kt:119,197`; `RahYabViewModelNavigationStep.kt:95`).
4. **No lane data** (`NavigationHudComponents.kt:169,187-188`): `effectiveLaneDecision == null` when `maneuver.lanes.isEmpty()`, or `effectiveLaneDecision.slots.isEmpty()`.
5. **All lanes equally suitable for non-turn maneuvers** (`NavigationHudComponents.kt:189`, `LaneGuidanceDecision.kt:171-186`): hidden when `shouldSkipLaneChangeInstruction == true` (e.g., straight/through maneuver where every lane is valid).
6. **LOW confidence / non-actionable guidance** (`FullLaneDiagramOverlay.kt:94-101`, `NavigationHudComponents.kt:173-179`): even though the `dedicated_lane_panel` container `Box` mounts, `FullLaneDiagramOverlay` **does not render the lane diagram** whenever `decision.confidence == LaneConfidence.LOW || !decision.hasActionableLaneGuidance` (caused by `< 2` lanes, unmarked-only lanes, no target lanes, all-valid straight, incompatible arrow, non-contiguous targets, wrong-side turn, carried `> 300 m` or across intersection, user wrong-lane report, or `laneConfidence == LOW` override). Instead it early-returns the small `LaneSideHintBanner`.
7. **MEDIUM confidence**: `dedicated_lane_panel` IS rendered, with active fill dimmed to `0.58f`/`0.42f` alpha (`FullLaneDiagramOverlay.kt:130-139`).
8. **HIGH confidence**: `dedicated_lane_panel` IS rendered (provided conditions 1–5 pass).
