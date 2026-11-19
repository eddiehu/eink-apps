# Music (`com.epod.music`)

**Status:** Planned placeholder (unimplemented).

Target hardware is **Mudita Kompakt** (`480 × 800 px` Carta 1300 E-Ink, MuditaOS K / API 31, `minSdk = 28`, `targetSdk = 34`, zero Google Mobile Services).

When implemented, `music/` will depend on `:core-eink` (`../core-eink`) for the monorepo's strict 2-token `#FFFFFF`/`#000000` E-Ink Compose UI, shared Settings/Dev Settings scaffolds, security/storage primitives, `RGB_565` S-curve monochrome luminance pipeline, and White/Black launcher icon toggle, alongside Media3 background playback (`WAKE_MODE_NETWORK`) and shared `epod` keystore signing for local `adb` deploys and Obtainium releases.
