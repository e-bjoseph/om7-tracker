# Third-party notices

OM Tracker's own source code is MIT-licensed (see `LICENSE`). It uses the
components below, each under its own license. The full Apache-2.0 text is in
`licenses/Apache-2.0.txt`.

| Component | License |
|---|---|
| AndroidX (core, activity, lifecycle, CameraX), Jetpack Compose | Apache-2.0 |
| Kotlin coroutines | Apache-2.0 |
| MediaPipe Tasks Vision | Apache-2.0 |
| LiteRT (TensorFlow Lite successor) and LiteRT GPU | Apache-2.0 |
| stream-webrtc-android (WebRTC) | Apache-2.0 (WebRTC itself: BSD-3-Clause) |
| ZXing core (QR codes) | Apache-2.0 |
| OpenCV 4.10 | Apache-2.0 |
| NanoTrack (SiamTrackers by HonglinChu) | Apache-2.0 |
| Cactus engine (used for Mirage) | Apache-2.0 |

## Models downloaded at build time (not stored in this repo)

- **YOLO11n** (Ultralytics), exported by the CI workflow: **AGPL-3.0**. APKs
  built with it include this model and are subject to AGPL-3.0 for that part.
  See https://github.com/ultralytics/ultralytics/blob/main/LICENSE
- **Mirage** weights (Cactus Compute): see their model page for terms.

## Protocol research

The DJI gimbal protocol work builds on community research credited in
`README.md`. This project is not affiliated with or endorsed by DJI.
