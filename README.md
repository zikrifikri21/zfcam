# <img src="app/src/main/res/drawable-nodpi/ic_camera.webp" width="64" alt=""> ZFCAM

[![build](https://github.com/zikrifikri21/zfcam/actions/workflows/build.yml/badge.svg)](https://github.com/zikrifikri21/zfcam/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/zikrifikri21/zfcam)](https://github.com/zikrifikri21/zfcam/releases)
[![license](https://img.shields.io/badge/license-MIT-blue)](LICENSE)

A film-look camera for Android, in the style of an early 2000s compact digital camera.
No login, no ads, no billing, no internet permission.

<p align="center"><img src="docs/screenshot.webp" width="300" alt="ZFCAM viewfinder with the film look applied"></p>

## Features

- Photos, video with sound, and gallery import, all at about 0.3 MP (480×640 or 360×640).
- Day and night looks, picked automatically from the scene light or chosen by hand.
- Live preview with the look applied, developed on the GPU.
- 3:4 and 9:16, zoom, tap to focus, flash, exposure, front camera.
- Optional on-screen camera readout (Settings → Screen info).
- English, Bahasa Indonesia, 日本語.

## Install

Download the APK from [Releases](https://github.com/zikrifikri21/zfcam/releases) and open it on
Android 10 or newer. Pictures go to `Pictures/ZFCam`, videos to `Movies/ZFCam`.

## Build

JDK 17 and the Android SDK (compileSdk 35), then:

    ./gradlew assembleRelease

The APK lands in `app/build/outputs/apk/release/`. Without a release key it is signed with the
debug key. To sign with your own, add a `keystore.properties` file (git-ignored) in the project root:

    storeFile=/absolute/path/to/your.jks
    alias=your-alias
    password=your-password

## How it works

| File | Role |
|---|---|
| `FilmEffect.kt` | The look on the CPU: colour polynomial, glows, detail, edge blur, grain |
| `GpuEffect.kt` | The same look as OpenGL ES 3 passes, for live frames |
| `Halo.kt` | The bluish spill around bright edges |
| `CameraScreen.kt` | UI and CameraX setup |
| `MainActivity.kt` | Capture, import and saving |
| `VideoRecorder.kt`, `GlSurface.kt` | Video with per-frame grain |

The coefficients were fitted by least squares on pairs of pictures; the fitting scripts are not
part of this repository.

## Known limits

- Tested on one phone. The front camera has had little testing.
- Phones without half-float render targets develop the preview on the CPU, which is much slower.
- Very large imported pictures may fail to save for lack of memory.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md). Changes are listed in [CHANGELOG.md](CHANGELOG.md).

## License

[MIT](LICENSE)
