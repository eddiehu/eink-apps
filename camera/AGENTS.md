# Camera (`com.epod.camera`)

## Map (`camera/app/src/`)
- `:core-eink`:`EInkTheme`,`EInkPrimitives`,`EInkAppearancePreferences`,`EInkSettingsScaffold`,`EInkDevSettingsScreen`,`EInkFontPicker`,`KompaktPreview`,`MonochromeArtworkCache`,`SafeKey`,`LauncherIconManager`,`MuditaDisplayModeController`.
- Root:`baseline-prof.txt`,`CameraApplication`,`AppContainer`,`MainActivity`.
- `model/`:`CameraModels`,`FilmRecipes` + `assets/luts/{gold200,classic_chrome,proccd,trix400}.cube`.
- `data/`:`CameraSettingsStore`,`CaptureQueueStore`,`MediaStoreGalleryRepository`,`GalleryArtworkLoader`.
- `camera/`:`CameraConfig`,`KompaktCameraController`.
- `processing/`:`ColorMath`,`FilmDevelopEngine`,`GlesFilmDevelopRenderer`,`CpuFilmDevelopEngine`,`DevelopCoordinator`,`DevelopJobService`.
- `ui/`:`CameraViewModel`,`CameraIcons`,`ViewfinderScreen`,`StockPickerSheet`,`GalleryScreen`,`PhotoViewerScreen`,`CameraSettingsScreen`.
- `test/`:`KompaktCameraControllerTest`,`CameraSettingsStoreTest`,`CaptureQueueStoreTest`,`MediaStoreGalleryRepositoryTest`,`GalleryArtworkLoaderTest`,`ColorMathTest`,`FilmDevelopEngineTest`,`CpuFilmDevelopEngineTest`,`DevelopCoordinatorTest`,`CameraScreenshotTest`,`CameraUiTest`,`CameraViewModelTest`.

## Capture & Queue Pipeline
- **Free Shoot & Atomic Queue (`KompaktCameraController`,`CaptureQueueStore`)**: Captures `YUV_420_888` (`ImageReader.maxImages=3`, `<=3264x2448` `4:3`, preview `~640x480`), offloads stride-stripped tightly packed I420 writes off `cameraHandler` onto `ioExecutor`. Write order: `StatFs >= 32 MB` -> `.i420.tmp` -> atomic `.i420` -> best-effort `.thumb.png` -> `.json` last. Delete order: `.json` first -> `.i420`/`.thumb.png`. `recoverAndRefresh()` prunes `.tmp`/orphans/corrupt payloads and caps transient retries at 3.
- **HAL & Orientation (`CameraConfigResolver`)**: Single `PREVIEW + YUV_420_888` session; preview stays on `TONEMAP_MODE_FAST`, still capture applies `EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_MINIMAL`, and clamped `min(33, maxCurvePoints)` log `TONEMAP_MODE_CONTRAST_CURVE` (recording `tonemapLogApplied`). Fixed-focus guard skips AF lock when `minFocusDistance <= 0`; AE precapture runs for flash `AUTO`/`ON`; `CONTROL_AF_TRIGGER_CANCEL` runs in `finally`. Dynamic `SENSOR_ORIENTATION` + `OrientationEventListener`.

## Development & Export (`DCIM/Film/`)
- **GPU + Tiled CPU (`FilmDevelopEngine`,`CpuFilmDevelopEngine`,`ColorMath`)**: Single-thread EGL/GLES 3.0 executor; 1/4-res `RGBA16F` bloom; fused single final pass (YUV -> inverse-log -> bloom -> sRGB -> vignette -> 3D `.cube` LUT + ISO-coupled grain); `width×256` `glReadPixels` strips; full GL teardown before 94% JPEG + `ExifInterface` save. Falls back to 512×512 tiled CPU engine with shared full-frame 1/4-res bloom.
- **Background Coordination (`DevelopCoordinator`,`DevelopJobService`)**: Process-wide `Mutex`; yields before every shot when `ForegroundViewfinderGuard.isViewfinderOpen` is true (viewfinder/camera-open only, never Gallery/Settings); `cancelledShotIds` tombstone prevents resurrecting shots deleted mid-develop. `MediaStoreGalleryRepository` deduplicates `FILM_<ts>_<shortId>.jpg` (`IS_PENDING=0`), cleans `IS_PENDING=1` orphans, and handles API 28 legacy rename + `MediaScannerConnection`.

## UI, E-Ink & Device Invariants
- **Hardware & Display**: `MainActivity` hides the status bar on `Viewfinder` (transient swipe, `navigationBars ∪ displayCutout` insets) and sets `MuditaDisplayMode.SPEED` there vs. user preference elsewhere; Volume Up/Down triggers shutter on Viewfinder when `CAMERA` granted and picker closed; `onPause` closes `CameraDevice`; `onStop` schedules `DevelopJobService` if pending; `MediaStore` `ContentObserver` runs only while `RESUMED` + interactive (`0 Hz` screen-off).
- **Screens**: `ViewfinderScreen` fits `320×533 dp` at `140%` scale with edge-to-edge `3:4` frame, fixed-width Flash/EV pills, `36.dp` tap-to-develop `•N` queue button, last-shot gallery thumbnail button (`46.dp`), `FilmRollCanisterGlyph` `rollCode` button (`48×46 dp`), `200ms` full-screen shutter flash, and Denied/Permanently Denied prompts. `GalleryScreen` uses paged `3×4` `1:1` square tiles (`InstantPageFlipContainer` + `EInkPagerBar`, clamped page on shrink; `EInkScrollableGrid` in tonal mode) via `MonochromeArtworkCache`. `PhotoViewerScreen` confirms Delete in 1 step and seamlessly transitions `Queued`->`Developed`. `CameraSettingsScreen` uses `EInkSettingsScaffold(showAccountSection = false)` with zero horizontal dividers. Never photo-invert viewfinder/gallery/viewer bitmaps in Night Mode.
