# KineTrace

Offline subject tracking for Android with optional video reframing and a Linux
CLI for replay and export.

![KineTrace tracks a dark square as the Android emulator camera pans across a test pattern.](docs/tracking.gif)

```sh
cargo build --release --locked                         # Linux
(cd kinetrace-android && ./gradlew :app:assembleSilent) # Android
```

![Live Vision showing Color Pop on the Android emulator camera test pattern.](docs/live-vision.png)

![KineTrace Android image pipeline from camera capture through tracking and segmentation to live preview and optional video export.](docs/pipeline.svg)
