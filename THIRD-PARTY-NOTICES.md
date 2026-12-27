# Third-party libraries

The MIT licence in `LICENSE` covers this project's own code. The libraries below are downloaded
by Gradle when the app is built, are included in the built APK, and keep their own licences.

| Library | Licence |
|---|---|
| [FFmpegKit Maintained](https://github.com/ffmpegkit-maintained/ffmpeg) (`ffmpeg-kit-full` 8.1.7), which includes [FFmpeg](https://ffmpeg.org) | LGPL v3 |
| [smart-exception](https://github.com/tanersener/smart-exception) | BSD 3-Clause |
| [NanoHTTPD](https://github.com/NanoHttpd/nanohttpd) | BSD 3-Clause |
| AndroidX (Compose, CameraX, Media3, Lifecycle), Kotlin and kotlinx.coroutines | Apache 2.0 |

If you share a built APK, you also need to meet the LGPL's terms for FFmpeg, such as including its
licence text and offering its source code.
