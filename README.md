# FindRoom Android

> 這個 app 的程式完全由 AI 寫成，使用的第三方套件除外。
>
> 非 AI 撰寫的部分包括：AndroidX（`core-ktx`、`appcompat`）、Material Components、OkHttp、ZXing core、測試套件（JUnit、`org.json`），以及 Kotlin、Android Gradle Plugin 與 Gradle／Gradle Wrapper 建置工具（`gradlew`、`gradlew.bat`、`gradle/wrapper/gradle-wrapper.jar`）。

Native Android client for [find-room](https://github.com/b4284/find-room) (`1.9.3-rendezvous`), designed to help travel companions reunite or strangers find each other quickly — even when the other person only opens a web link.

## Key Features

- **Unified GPS → Close-Range Acoustic Radar (`RadarView`)**:
  - Far / mid range: displays true-North GPS direction wedge, arrow, and distance (falling back to a dashed ring inside the GPS accuracy circle or when compass stability degrades).
  - Close range: seamlessly switches to a drift-free 100 Hz gyro-anchored acoustic direction arrow once dual-mic TDOA locks.
- **One-Way Silent Acoustic Beacon (`mode: "beacon"`, default `15–19 kHz` `ultra`)**:
  - Web emits chirps only (zero mic permission on Web); Android listens silently using 96 kHz `CAMCORDER` stereo dual mics (`RangingEngine` + `BeaconReceiver` 3-state clock tracker).
  - Symmetric direct-path CIR window (`[-0.60 ms .. +0.65 ms]`), 2D elevation-marginalized Bayesian solver with directional evidence cap and 8° error floor (`DualMicDirectionSolver`).
  - Auto-triggers when the selected web peer enters 50 m (or ≤ 15 m after subtracting combined GPS accuracy indoors), auto-silences on lock with 10 s keepalive, and wakes on walking steps (`SoundLockController` + `StepMonitor`).
- **Encrypted Position & Direction Sharing (`sound-dir`)**:
  - E2E-encrypted room WebSocket (`SecureRoom` / `RoomClient`, protocol v2) sharing live `pos` while in foreground and immediately clearing location (`away: true, pos: null`) when backgrounded.
  - Broadcasts locked true-North Peer-to-App bearing (`sound-dir`) back to the web peer whenever the 5-second `(compass - gyro)` stability check passes, upgrading web-only peers with App-computed acoustic direction.
- **Hardware Probe Mode (`ProbeActivity`)**: Built-in dual-mic HAL / stereo TDOA self-test diagnostic screen.

## Build & Test

Requires JDK 17+ and Android SDK (`local.properties` pointing to `sdk.dir`).

```bash
# Run unit tests (41 tests)
./gradlew testDebugUnitTest

# Build debug APK and install to a connected device
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
