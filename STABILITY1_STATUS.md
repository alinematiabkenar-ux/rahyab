# STABILITY1_STATUS.md

TASK: STABILITY1 — fix verified bugs: car route-preview crash and busy states, unsafe manual import, headless voice settings, main-thread file checks in the car renderer, routing readiness badge, and GPS tracking state after a failed request.

## Checklist
- [x] B1 Car route preview never builds an invalid template — added CarRoutePreviewTemplatePolicy with loading/error/ready modes and guardTemplateBuild across car screens
- [ ] B2 Car route preview: no duplicate screens and no endless busy state
- [ ] B3 Car speed overlay: no file I/O per pose
- [ ] B4 Headless Android Auto applies the full saved voice settings
- [ ] B5 Safe manual import
- [ ] B6 Routing readiness uses a readable tar
- [ ] B7 Location tracking state after a failed request
- [ ] B8 Tests
- [ ] B9 Final check
