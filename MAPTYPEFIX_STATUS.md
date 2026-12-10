# MAPTYPEFIX_STATUS

- [x] T1: Settings "Map type" section with Phone & Car screen thumbnail rows + "Car screen uses the same map type as the phone" switch (default ON) + migration + pure Persian labels
- [x] T2: Live apply during navigation (phone & car immediate style reload restoring route, lanes, puck, alerts, camera within one frame + confirmation snackbar & CarToast)
- [x] T3: No silent fallback (effective mode computed from current center coverage; phone banner, car CarToast, download badges, automatic switch to real Satellite/Terrain when entering covered area)
- [x] T4: Clearly distinct night modes (DRIVE_SIMPLE night vs CITY night: landuse, buildings, water outline, POI filter) + unit test
- [x] T5: Diagnostics "Map display" section (phone/car modes, car-follows-phone, effective modes, covering imagery packs, last style reload timestamps)
- [x] T6: Comprehensive unit tests covering Settings rows, car-follows-phone + migration, single style reload during navigation preserving routes, uncovered fallback banner/toast, auto-switch on entering covered area, night diff, and Latin-free Persian labels
- [x] FINAL: All unit tests pass, APK builds with zero errors, all items DONE
