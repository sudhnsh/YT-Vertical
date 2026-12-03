# YT Portrait (FOSS)

An open-source Android YouTube client that adapts horizontal (16:9) videos into a vertical (9:16) portrait viewing experience using on-device reframing, inspired by Netflix's [Multi-Ratio Video Resizing for Mobile Feed and Marketing](https://netflixtechblog.com/multi-ratio-video-resizing-for-mobile-feed-and-marketing-2e6b42810f49) architecture.

## Current Progress

### Phase 1 — Core Playback & Device Profiling
- **No Google Play Services / No Official API Key:** Powered by [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) (`v0.27.1`) with a custom `OkHttp` downloader.
- **Hardware-Accelerated Playback:** Built on AndroidX Media3 (`1.5.1`) ExoPlayer.
- **Device & Thermal Profiling:** `DeviceCapabilityProfiler` classifies RAM tiers (`< 4 GB`, `4–8 GB`, `> 8 GB`), triggers a proactive warning on `< 4 GB` devices, reads live battery temperature (`BatteryManager.EXTRA_TEMPERATURE`), and steps down FPS or switches to `16:9 Ambient Fit` under thermal throttling. Currently targets **10 FPS** frame analysis across tiers during normal thermal state.

### Phase 2 — Virtual Camera, Separate Player & Stabilization
- **Dedicated Player Screen:** `MainActivity` handles search and URL input and launches an immersive full-screen `PlayerActivity` with transport controls (play/pause, ±10s seek, scrubber), live temperature/FPS overlay, framing mode switcher, and touch overrides (tap HUD, double-tap reset, pan & pinch-to-zoom).
- **OpenGL ES 2.0 Virtual Camera (`VirtualCameraGLSurfaceView`):** Renders at 60 FPS with **Smart 9:16** portrait cropping and **16:9 Ambient Fit** letterboxing, backed by an offscreen `480x270` FBO for throttled `10 FPS` frame analysis.
- **Shot Detection & Smoothing:** `ShotBoundaryDetector` (luma MAD + histogram cut detection) paired with a `OneEuroFilter` for low-latency 60 FPS camera interpolation.
- **Anchor-Point Hysteresis (`AnchorStabilizer`):** Locks the virtual camera onto 5 horizontal framing points (`0.18`, `0.34`, `0.50`, `0.66`, `0.82`) and suppresses drift when target changes are below a configurable threshold (`5%`, `10%`, `15%`, `20%`, or `Free`).
- **Look-Ahead Scaffolding:** `LookAheadAnalyzer` (offscreen `160x90` `EGL14` pbuffer) and `ReframeTimeline` implemented for `1.5s` look-ahead trajectory buffering.

### Phase 3 (In Progress) — Face & Lip-Movement Detection
- **Offline Face Detection (`FaceBoxDetector`):** Uses open-source MediaPipe `tasks-vision` (`1.2.3`, Apache 2.0) with `blaze_face_short_range.tflite` (no Google Play Services) to detect faces on vertically flipped FBO frames.
- **Model-Free Lip Movement Tracking (`LipMovementTracker`):** Centers a mouth ROI on BlazeFace's mouth keypoint, compensates for rigid face translation and upper-face/cheek motion, and identifies the active speaker with a `1.2s` speaker-hold window.
- **Active Debug Mode (`PlayerActivity`):** Temporarily plays video-only at **`0.25x` speed (audio removed)** with live **yellow face bounding boxes** and **smaller pink lip-movement boxes** (bright pink when speaking) to tune face and active-speaker tracking before re-enabling synced audio and look-ahead playback.

### Phase 4 (Planned) — Optimization & Production Playback
- **Full `1.0x` Synced A/V Look-Ahead:** Re-enable adaptive audio (`MergingMediaSource`) and `1.0x` playback speed with `LookAheadAnalyzer` + `ReframeTimeline` running face/lip detection `1.5s` ahead of both video and audio, and gate the yellow/pink debug boxes behind an optional debug overlay toggle.
- **Single-Pass Frame Analysis & Hardware Acceleration:** Share one luma/RGBA extraction pass across `ShotBoundaryDetector`, `FaceBoxDetector`, and `LipMovementTracker`, minimize CPU-GPU `glReadPixels` overhead, and enable MediaPipe GPU/NNAPI delegation where supported.
- **Motion-Gated Adaptive Sampling:** Skip redundant BlazeFace inference during completely static shots and burst back to `10 FPS` on shot cuts or motion energy spikes to cut battery drain and heat on `< 4 GB` RAM devices.
- **Multi-Speaker & Wide-Shot Reframing:** Adaptive framing for rapid two-speaker conversations and graceful single-decoder fallback.
- **UI/UX Polish:** Video thumbnails, durations, and channel details in search results; cleaner home feed layout, search history/suggestions, animated framing transitions, clearer gesture feedback (seek/zoom/lock indicators), and responsive controls.
- **Testing & Release Hardening:** Add unit tests for `AnchorStabilizer`, `OneEuroFilter`, `ShotBoundaryDetector`, `LipMovementTracker`, and `ReframeTimeline`, and verify R8/ProGuard rules for release builds.

## Building
```bash
./gradlew assembleDebug
```
Requires JDK 17 and Android SDK (API 36).

## License
Licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE) for details.
