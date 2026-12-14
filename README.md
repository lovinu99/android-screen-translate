# Android Screen Translate (Dịch Nhanh)

> **Note:** This project **reuses Google Image Translate** (`translate.google.com/?op=images`, internal RPC `WqWDPb`). It does not bundle its own OCR or translation model.

On-demand Android screen translator (**Dịch Nhanh**, `com.hdanh.gti`) powered by an offscreen Android `WebView` + shared Rust core (`gti-core` via UniFFI), plus a desktop CLI (`gti-translate`). Works signed out — no Google account required.

<!-- Add your demo GIF at docs/demo.gif and uncomment:
![Demo](docs/demo.gif)
-->

## Download

Get the prebuilt `app-release.apk` from [GitHub Releases](https://github.com/lovinu99/android-screen-translate/releases) (Android 8.0 / API 26+).

## Usage Flow

1. **Start:** Open **Dịch Nhanh** → choose source/target language, trigger mode (**Bubble** or **Notification**), and capture scope (**Full screen** or **Region**) → tap the power button.
2. **Trigger:** Tap the floating bubble (or notification action) on any app.
   - *Region mode:* drag to select the area to translate.
3. **Capture:** Captures a single frame via `AccessibilityService.takeScreenshot()` (Android 11+, one-tap, no screen-content reading) or `MediaProjection` fallback.
4. **Translate:** Injects the image into an offscreen `WebView` running Google Image Translate (`DataTransfer` → `WqWDPb`), then parses & validates the response in Rust (`gti-core`).
5. **Show overlay:** Displays the translated image directly over the screen → **tap anywhere to dismiss**.

```text
Tap bubble / notification ─► Capture (Full / Region) ─► Google Image Translate (WebView + Rust core) ─► Show overlay ─► Tap to dismiss
```

## Build

### 1. Android APK (prebuilt Rust `.so` included)

**Requirements:** JDK 17, Android SDK API 36 (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`), `ANDROID_HOME` (or `android/local.properties`).

```bash
cd android
./gradlew assembleDebug      # android/app/build/outputs/apk/debug/app-debug.apk
./gradlew assembleRelease    # android/app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

*(Windows: use `.\gradlew.bat`. Release builds currently sign with the local debug keystore for sideloading — configure a custom `signingConfig` in `android/app/build.gradle.kts` if distributing publicly.)*

### 2. Rebuild Rust Core (`gti-core`) & UniFFI Bindings *(optional)*

Only needed if you edit `gti-core/`. **Requirements:** Rust stable, Android NDK (`ANDROID_NDK_HOME`), `cargo-ndk`.

```bash
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk

# Build libgti_core.so (arm64-v8a & x86_64)
cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build -p gti-core --features ffi --release

# Regenerate Kotlin bindings (if FFI signatures changed)
cargo run -p gti-core --features cli --bin uniffi-bindgen -- generate \
  --library android/app/src/main/jniLibs/arm64-v8a/libgti_core.so \
  --language kotlin --out-dir android/app/src/main/java --config gti-core/uniffi.toml
```

### 3. Desktop CLI (`gti-translate`) & Tests

Requires Rust stable + local Chrome/Chromium on a visible desktop session:

```bash
cargo run --release -- translate -i samples/input.webp --source auto --target vi -o output
cargo test && cargo test -p gti-core --features ffi
```

## Notes & Limitations

- **Unofficial endpoint:** Relies on Google Translate's internal `WqWDPb` web endpoint (no SLA; subject to Google changes & ToS; screenshots are sent to `translate.google.com`).
- **Output cap:** Google downscales large images to ~2 MP while preserving aspect ratio and format.
- **License:** MIT.
