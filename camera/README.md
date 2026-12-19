# Camera (`com.epod.camera`)

Minimal point-and-shoot film-simulation camera engineered for **Mudita Kompakt** (`480×800 px`, Carta 1300 E-Ink, API 31, zero GMS) and compatible Android devices (`minSdk = 28`, `targetSdk = 34`).

## Highlights

- **Pure Free Shoot**: Switch film stocks between any two shots—no artificial roll locking or counters.
- **Zero-Lag Capture Queue**: Captures raw `YUV_420_888` frames directly to an atomic private queue (`filesDir/queue/`) so shutter response stays instant, then develops oldest-first in the background (`JobScheduler`) or on demand from the viewfinder queue button (`•N`) or Settings (`Develop now`).
- **5 Film Stocks**:
  - **Neutral** — Calibrated unsharpened output with optional film grain.
  - **Gold 200** — Warm sunlit highlights, olive greens, subtle red halation.
  - **Classic Chrome** — Restrained editorial chroma and crisp contrast.
  - **ProCCD 2004** — Creamy highlight bloom and cool-mint shadow lift.
  - **Tri-X 400** — Panchromatic black & white with deep blacks and warm silver tone.
- **Hardware-Accelerated Development with CPU Fallback**: Runs 1/4-resolution bloom/halation, inverse-log recovery, radial vignette, 33³ 3D `.cube` LUT grading, and ISO-coupled grain on GLES 3.0 (falling back to tiled CPU development when needed), exporting 94% JPEGs with EXIF metadata to `DCIM/Film/`.
- **Strict E-Ink UI**: High-contrast Day/Night themes, custom Canvas glyphs, `3×4` paged gallery with `QUEUE` badges, 1-step delete confirmation, Volume Up/Down shutter, and 8 switchable launcher icon styles.

## Build, Test & Deploy

```bash
# Run unit tests & Android lint
./scripts/verify.sh camera --unit --lint

# Verify Roborazzi screenshots
./scripts/verify.sh camera --screenshots

# Build, install, and launch over adb
./camera/scripts/adb-deploy.sh [--debug] [ip:port]

# Sample memory & idle/viewfinder CPU over adb
./camera/scripts/perf-check.sh [ip:port]

# Re-develop archived .i420 + .json raw captures locally on JVM (enable "KEEP RAW CAPTURES" in Dev Settings)
./camera/scripts/redevelop-raw.sh [--pull|--pull=<adb-serial>] [--serial <adb-serial>] <input-dir> [output-dir] [--stocks neutral,gold200,classic_chrome,proccd,trix400] [--grain off|subtle|normal|strong] [--tonemap-log auto|true|false]

# Publish a signed Obtainium GitHub Release (camera-vN / epod-camera-vN.apk)
./camera/scripts/publish-release.sh [--local | --remote] [version]
```

### 1-Tap Updates via GitHub Releases + Obtainium
- **Obtainium**: Source `https://github.com/eddiehu/eink-apps` · Filter release titles `^[Cc]amera[ -]v[0-9]+$` · Fallback to older releases `On` · Version extraction `^camera-(v[0-9]+)$` (`$1`) · APK regex `^epod-camera-.*\.apk$`.
