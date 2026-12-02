# OM Tracker

**An open-source camera app for the DJI Osmo Mobile 7, with AI subject tracking.** Talks to the gimbal directly over Bluetooth, no DJI Mimo needed.

<!-- Add a demo GIF or screenshots here: ![demo](docs/demo.gif) -->

- 4K30 HEVC video and photos, with all your phone's lenses
- Tracks people, faces and objects (YOLO on the GPU, NanoTrack), 25-30 fps
- Drag a box on screen to track anything, or type a name ("red mug") with Mirage
- Gimbal joystick, trigger, switch and zoom slider all work; the joystick sets framing while tracking
- Live view on another phone or laptop over Wi-Fi, with a QR code, a web joystick and remote controls
- Webcam output: the tracked picture as a plain 1080p H.264 stream for a computer, over USB or Wi-Fi
- Glass-style UI, MIT licensed

Built and tested on a **Nothing Phone (3a)**; other Android phones may work. It reuses the community's protocol research (see Credits).

A camera app for the **DJI Osmo Mobile 7** on a **Nothing Phone (3a)**: 4K recording with subject tracking, plus most of what DJI Mimo's camera does. It talks to the gimbal directly over Bluetooth using DJI's DUML protocol, as reverse-engineered by the community (see Credits).

> Unofficial. Not made or supported by DJI. Only motion commands are ever sent; calibration, settings writes, resets and firmware commands are blocked in code (`GimbalCmd.check`).

## Get the app

**Easiest: download it from GitHub.** Every push builds an APK with GitHub Actions. Open the repo's **Releases → latest → om7-tracker.apk** on your phone, then install it (allow "install unknown apps" for your browser when asked). Updates install over the old version.

**Or build it yourself:** open the folder in Android Studio (Ladybug or newer) and press Run. The first build downloads the three MediaPipe models into `app/src/main/assets/models/`.

## First run (about 10 minutes)

1. **Close DJI Mimo** (swipe it away). Only one app can control the gimbal at a time.
2. Open OM Tracker and allow camera, microphone and Bluetooth.
3. Tap the **Build (spanner) icon → Gimbal Lab**.
   1. **Connect:** tap Scan, then Connect on the device marked "likely the gimbal". The app reconnects automatically after that.
   2. **Test moves:** point the camera at something with detail and tap **Auto direction check**. The gimbal moves a little right, left, up and down while the camera watches, and the app sets the directions itself (when the camera turns right, the scene slides left). The first time you tap Track it runs this check automatically. The manual `10°/s ▶` buttons are still there if you want to see it for yourself.
   3. **Gimbal buttons:** on an **Osmo Mobile 7** they work straight away (its layout is built in). Record button = photo / start-stop recording, trigger once = tracking on/off, switch once = front/back camera, switch three times = photo/video, zoom slider like in DJI Mimo (a quick push = next zoom stop, e.g. 1× ↔ 2×; hold = smooth zoom that speeds up the longer you hold; the OM 7 reports holds and quick pushes itself, and a light and a full push look the same). Double/triple trigger presses and holds (recentre, turn around, lock), a double switch press (portrait/landscape), and the M button are handled by the gimbal itself. While tracking, the joystick also slides where the subject sits in the frame (stick right = subject drifts left, up = down; Settings → Joystick framing). The Lens button cycles the lenses the phone offers to apps. Other gimbals: tap **Set up buttons** and do what the card says (about a minute) so the app learns what each control sends.
   4. **STOP** (top right) halts all motion at any time. The gimbal's own power button always works too.
4. Back on the camera screen: tap **Track** (or long-press a subject), then record.

**Gimbal connects but doesn't move?** Gimbal Lab card 0 walks through it: force-stop DJI Mimo (it can stay
connected in the background and share the link), forget the gimbal in the phone's Bluetooth settings, reset the
gimbal's Bluetooth (switch + shutter + trigger for 1 s), reconnect, then run *Test 1* (does the gimbal answer a
read-only version question?) and *Test 2* (one big 60°/s pan, sent exactly like
[shaun-xenon/osmo-remote](https://github.com/shaun-xenon/osmo-remote), which reports working pan/tilt on an OM 7P).

If anything misbehaves: Gimbal Lab → **Export & share log**, and send the file. It includes the packet table, camera capabilities and any crash.

## Features

| Mimo feature | Here | Notes |
| --- | --- | --- |
| ActiveTrack (person, face, pet, any object) | Yes | MediaPipe detector + OpenCV NanoTrack; long-press any subject |
| Gimbal buttons (record, trigger, switch, zoom slider) | Yes | After **Set up buttons** in Gimbal Lab |
| Gesture control (palm = track, V = record) | Yes | Settings → Gesture control |
| Framing position | Yes | **Frame** button, drag the crosshair |
| Tracking speed / deadzone | Yes | Slow / Normal / Fast, deadzone slider |
| 4K 30 / 1080p 30 / 1080p 60 video | Yes | Phone EIS is turned off (the gimbal stabilises) |
| Photo, countdown | Yes | |
| Timelapse, Hyperlapse | Yes | Own encoder, up to 4K |
| Motionlapse | Yes | Pans slowly across a set angle and time |
| Panorama | Partly | Gimbal shoots the sequence; stitch in Google Photos, Snapseed or Hugin |
| DynamicZoom (dolly zoom) | Yes | Keeps the subject's size while you walk; 1×–1.95× |
| Pro mode (ISO, shutter, WB, focus, EV) | Yes | **Pro** button |
| Zoom presets and zoom slider | Yes | Slider after setting up the buttons |
| On-screen joystick | Yes | **Stick** button |
| Recentre | Yes | After the direction check; double-pressing the trigger also works (gimbal firmware) |
| Portrait / landscape | Yes | Gimbal's switch button rotates the phone; the app follows |
| Teleprompter, grid, histogram | Yes | Settings |
| Story templates, LightCut editing, DJI cloud, Apple Watch | No | DJI services |

## Webcam output

Settings → **Webcam output** serves the camera picture as a plain H.264 stream (Annex B, no container) on TCP port 8081:
always landscape, 1920×1080 at 12 Mbps (or 1280×720 with "Webcam in 1080p" off), and only encoded while a computer is
connected. A phone held upright gets black bars left and right.

- Over USB: `adb forward tcp:8081 tcp:8081`, then `ffplay -fflags nobuffer -f h264 tcp://127.0.0.1:8081`
- Over Wi-Fi: `ffplay -fflags nobuffer -f h264 tcp://PHONE-IP:8081`
- As a Linux webcam (v4l2loopback): `ffmpeg -f h264 -i tcp://127.0.0.1:8081 -pix_fmt yuv420p -f v4l2 /dev/videoN`

Like the live view, the stream has no password: anyone on the same network can watch while the setting is on.

## How it works

```
Camera ──► GPU renderer (CameraX effect) ──► preview on screen
   │                    └──► 640×360 upright copy ──► tracker (detector + NanoTrack)
   │                                                        │
   └──► 4K recorder (CameraX, direct)          aim point + frame time
                                                            ▼
                         control loop, 25 Hz: latency fix → deadzone → PD → accel limit
                                                            ▼
                         DUML speed command (04/0C) over BLE → OM 7
```

Detection runs on the CPU (MediaPipe + XNNPACK, int8 EfficientDet-Lite0). The int8 model can't run on
MediaPipe's GPU delegate, and on the CPU it's as fast while leaving the GPU to the camera.

Safety net: if tracking ever turns *away* from the subject (a reversed axis), the app stops tracking and re-runs
the direction check the next time you tap Track.

Source layout (`app/src/main/java/com/lochan/omtracker/`):

- `gimbal/`: DUML codec, safe command builder, BLE link, 25 Hz controller, packet monitor, button learning
- `camera/`: CameraX bindings per mode, GL frame processor, timelapse encoder
- `tracking/`: MediaPipe detectors and gestures, NanoTrack, subject tracker
- `control/`: tracking control loop, joystick/script sources, DynamicZoom
- `ui/`: Compose screens (camera, settings, pro controls, Gimbal Lab)

Unit tests (`app/src/test/`) check the DUML frames byte-for-byte against the reference, the CRCs, packet reassembly, the safety list and the control maths.

## Known unknowns

These come from other Osmo models and may differ on the OM 7 (non-P). Gimbal Lab exists to check them:

- Status message layout (attitude, motor angles) — used for Recentre
- Follow-mode numbers (command 4C) — only in Gimbal Lab's experimental section, 0–2 only
- Button and zoom-slider messages — learned per unit instead of hard-coded

## Credits

Protocol work by [alkersan/om-research](https://github.com/alkersan/om-research), [shaun-xenon/osmo-remote](https://github.com/shaun-xenon/osmo-remote), [reallycrazy/OsmoMobileControlPC](https://github.com/reallycrazy/OsmoMobileControlPC), [yigitkonur/lib-osmo-ble](https://github.com/yigitkonur/lib-osmo-ble) and [xaionaro/reverse-engineering-dji](https://github.com/xaionaro/reverse-engineering-dji). Tracker models: [NanoTrack](https://github.com/HonglinChu/SiamTrackers) (Apache-2.0) and [MediaPipe](https://developers.google.com/mediapipe).

## License

Own code: MIT (`LICENSE`). Third-party components and models, including the
Apache-2.0 and AGPL-3.0 ones, are listed in `THIRD_PARTY_NOTICES.md`.
