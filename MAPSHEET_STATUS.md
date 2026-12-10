# MAPSHEET_STATUS

- [x] S1: Layers button placement (top right under search bar in browse mode; right control column in active navigation; 50dp)
- [x] S2: Redesigned Map Type / Map Details bottom sheet layout, 4 map type thumbnails, missing-pack download badge + progress ring + auto-select, 4-column details grid
- [x] S3: Offline MapLibre MapSnapshotter thumbnails with cacheDir PNG caching, shimmer placeholder, and original Canvas fallback illustrations
- [x] S4: 8 independent Map Details toggles persisted separately for phone & Android Auto, applied via layer visibility only (zero style reload), plus viewport road-alerts hazards overlay
- [x] S5: Live behavior (preserve camera/nav, instant layer toggle, persistence, Simple mode greying out Places & 3D buildings with hint)
- [x] S6: Android Auto "Map type" cycle action skipping missing packs + CarToast + independent car details defaults
- [x] S7: Accessibility (content descriptions, 48dp touch targets), haptic feedback, portrait & landscape support (6-column details grid + scrollable thumbnails row)
- [x] S8: Unit/UI tests covering all sheet, thumbnail cache, visibility-only toggling, car cycling, and EN/FA RTL requirements
- [x] FINAL: Full unit tests + APK build green, all items DONE
