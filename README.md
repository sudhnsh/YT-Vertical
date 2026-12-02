# YT Portrait (FOSS)

An open-source Android YouTube client that adapts horizontal (16:9) videos into a vertical (9:16) portrait viewing experience using on-device reframing, inspired by Netflix's [Multi-Ratio Video Resizing for Mobile Feed and Marketing](https://netflixtechblog.com/multi-ratio-video-resizing-for-mobile-feed-and-marketing-2e6b42810f49) architecture.

## Features (Phase 1)
- **No Google Play Services / No Official API Key:** Powered by [NewPipeExtractor](https://github.com/TeamNewPipe/NewPipeExtractor) (`v0.27.1`) with a custom `OkHttp` downloader.
- **Hardware-Accelerated Playback:** Built on AndroidX Media3 (ExoPlayer + DASH).
- **Device-Aware Performance Tiering:** Automatically profiles device RAM and thermal state:
  - `< 4 GB` RAM: **1 FPS** ML/shot processing + proactive low-end warning before playback.
  - `4–8 GB` RAM: **5 FPS** processing.
  - `> 8 GB` RAM: **10 FPS** processing (with automatic thermal step-down if needed).

## Building
```bash
./gradlew assembleDebug
```
Requires JDK 17 and Android SDK (API 36).

## License
Licensed under the **GNU General Public License v3.0 (GPLv3)** — see [LICENSE](LICENSE) for details.
