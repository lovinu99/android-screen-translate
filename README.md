# Android Screen Translate (Dịch Nhanh)

> **Important Notice — Reuses Google Image Translate:**
> This project **reuses Google Translate's built-in Image Translation service** (`translate.google.com/?op=images`, internal RPC `WqWDPb` / `DataService.GetImageTranslation`). It does **not** include its own OCR engine, translation model, or image inpainting model — all image OCR, translation, and text rendering are performed by Google Image Translate.

An Android screen-translation app (**Dịch Nhanh**, `com.hdanh.gti`) backed by a shared Rust core (`gti-core`, bridged via UniFFI) and accompanied by a desktop Rust CLI (`gti-translate`).

## Download (Prebuilt Release)

Prebuilt Android APK builds are attached directly to [GitHub Releases](https://github.com/lovinu99/android-screen-translate/releases).

1. Download the latest `app-release.apk` from the **Releases** page.
2. Enable **Install unknown apps** on your Android device (Android 8.0 / API 26+).
3. Install the APK and grant the requested permissions:
   - **Display over other apps** (`SYSTEM_ALERT_WINDOW`) — for the floating translate bubble and result overlay.
   - **Notifications** (`POST_NOTIFICATIONS`) — for the ongoing capture / notification trigger.
   - **Screen capture** (`MediaProjection`) — per-capture consent, **or** enable the optional **Accessibility screenshot service** (Android 11 / API 30+, `canRetrieveWindowContent="false"`) for one-tap capture without repeating the consent dialog.

## How It Works (Reused Google Image Translate)

Google Translate's web client signs each `batchexecute` `WqWDPb` POST request with a page-computed `X-Goog-BatchExecute-Bgr` header. Pure-HTTP requests without that token return an unchanged echo of the input image.

- **Android app (`android/`):**
  1. Captures the full screen or a user-selected region via `MediaProjection` (`CaptureService`) or `AccessibilityService.takeScreenshot()` (`ScreenshotAccessibilityService`).
  2. Hosts an offscreen Android `WebView` (`WebViewTranslator`) loaded on `https://translate.google.com/?sl=...&tl=...&op=images`.
  3. Injects the captured image into the page's file input via `DataTransfer` (no file picker, no user activation needed), allowing Google's own page JavaScript to compute `X-Goog-BatchExecute-Bgr` and call `WqWDPb`.
  4. Intercepts the raw `batchexecute` response via a fetch/XHR hook, streams it in 200 KB chunks across the JS bridge (avoiding the 1 MB Android Binder limit), and passes it to Rust `gti-core` via UniFFI/JNA.
  5. `gti-core` strips the anti-XSSI prefix, parses the nested JSON envelope, validates image signatures, detects silent echoes and RPC errors, and returns the translated image + OCR/translated text to `ResultOverlay`.
  6. Works **signed out** (no Google account required).

- **Desktop CLI (`src/`):**
  - Shares the same `gti-core` parsing/request crate and drives a visible Chrome/Chromium window over Chrome DevTools Protocol (CDP).

## Features (Android)

- **Floating Bubble & Notification Modes:** Trigger translation from a draggable floating bubble (configurable size and opacity) or an ongoing notification.
- **Full-Screen or Region Capture:** Translate the entire screen or drag to select a specific region.
- **Language Selection:** Source (`auto` + 12 languages) and target language picker (default `auto` → `vi`).
- **Resolution Cap:** Configurable longest-edge downscale (`480p`, `720p`, `1080p`, `1440p`, `1920p`, `Full`) before upload for faster translation.
- **Direct Screen Overlay:** Displays the translated image directly over the screen; tap to dismiss.

## Project Structure

```text
.
├── android/                  # Android app (Kotlin, Jetpack Compose, Gradle 9.5)
│   ├── app/
│   │   ├── build.gradle.kts  # compileSdk 36, minSdk 26, targetSdk 36, Java 17
│   │   └── src/main/
│   │       ├── java/com/hdanh/gti/
│   │       │   ├── bubble/   # BubbleService, CaptureActivity, BubbleBus
│   │       │   ├── capture/  # CaptureService (MediaProjection), AccessibilityScreenshot,
│   │       │   │             # RegionSelectorOverlay, ResultOverlay
│   │       │   ├── core/     # Generated UniFFI Kotlin bindings (gti_core.kt)
│   │       │   ├── engine/   # WebViewTranslator (Google Image Translate transport)
│   │       │   ├── settings/ # AppSettings (languages, bubble, scope, resolution)
│   │       │   └── ui/       # Jetpack Compose screens & theme
│   │       └── jniLibs/      # Prebuilt libgti_core.so (arm64-v8a, x86_64)
├── gti-core/                 # Platform-independent Rust core (request/response/error/UniFFI)
├── src/                      # Desktop Rust CLI (gti-translate via Chrome CDP)
├── tests/                    # Integration tests & real WqWDPb response fixtures
├── samples/                  # Sample input image
└── docs/                     # PoC reports & accessibility screenshot experiment notes
```

## Build Instructions

### Prerequisites

#### For building the Android APK (using included prebuilt Rust `.so` libs)
- **JDK 17** (`JAVA_HOME` pointing to JDK 17)
- **Android SDK** with **Android API 36** (`compileSdk = 36`, `targetSdk = 36`, `minSdk = 26`)
  - Set `ANDROID_HOME` (or `ANDROID_SDK_ROOT`), or create `android/local.properties` with `sdk.dir=<path-to-android-sdk>`.
- Gradle `9.5.0` is automatically downloaded by the included wrapper (`gradlew` / `gradlew.bat`).

#### Additional prerequisites if rebuilding the Rust core (`gti-core`) for Android
- **Rust stable** (edition 2021) with Android targets:
  ```bash
  rustup target add aarch64-linux-android x86_64-linux-android
  ```
- **Android NDK** (`ANDROID_NDK_HOME` configured)
- **`cargo-ndk`**:
  ```bash
  cargo install cargo-ndk
  ```

---

### 1. Build the Android App (APK)

Prebuilt native libraries (`android/app/src/main/jniLibs/{arm64-v8a,x86_64}/libgti_core.so`) and generated UniFFI Kotlin bindings (`android/app/src/main/java/com/hdanh/gti/core/gti_core.kt`) are already included, so you can build the APK directly:

**Linux / macOS:**
```bash
cd android
./gradlew assembleDebug
./gradlew assembleRelease
```

**Windows (PowerShell / CMD):**
```powershell
cd android
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease
```

**Output APKs:**
- Debug: `android/app/build/outputs/apk/debug/app-debug.apk`
- Release: `android/app/build/outputs/apk/release/app-release.apk`

**Install on a connected device/emulator:**
```bash
adb install -r android/app/build/outputs/apk/release/app-release.apk
```

> **Signing note:** In `android/app/build.gradle.kts`, `buildTypes.release` currently signs with the local debug keystore (`signingConfigs.getByName("debug")`) so sideloaded updates preserve granted permissions. If you want to distribute builds signed with your own key, configure a custom `signingConfigs.create("release")` in `android/app/build.gradle.kts` (keep `.keystore` / `.jks` files out of git).

---

### 2. Rebuild Rust Native Core (`gti-core`) & UniFFI Bindings (Optional)

Run these commands from the repository root whenever you modify code inside `gti-core/`:

**1) Cross-compile `libgti_core.so` for `arm64-v8a` and `x86_64`:**
```bash
cargo ndk -t arm64-v8a -t x86_64 -o android/app/src/main/jniLibs build -p gti-core --features ffi --release
```

**2) Regenerate Kotlin UniFFI bindings (only needed if exported FFI signatures in `gti-core/src/ffi.rs` changed):**
```bash
cargo run -p gti-core --features cli --bin uniffi-bindgen -- generate \
  --library android/app/src/main/jniLibs/arm64-v8a/libgti_core.so \
  --language kotlin \
  --out-dir android/app/src/main/java \
  --config gti-core/uniffi.toml
```

Then rebuild the Android APK with Gradle (Step 1).

---

### 3. Build & Run the Desktop CLI (`gti-translate`)

Requires Rust stable and a local Google Chrome / Chromium installation on a visible desktop session:

```bash
cargo build --release

cargo run --release -- translate \
  --input samples/input.webp \
  --source auto \
  --target vi \
  --output output
```

Key CLI flags:
- `-i, --input <PATH>...` — One or more input images (PNG, JPEG, WebP, GIF)
- `--source <TAG>` — Source language (default: `auto`)
- `--target <TAG>` — Target language (default: `vi`)
- `-o, --output <DIR>` — Output directory (default: `./output`)
- `--chrome <PATH>` / `--profile <PATH>` / `--port <PORT>` — Browser launch overrides
- `--keep-browser-open` — Keep Chrome running after translation

Outputs `translated.<ext>` (mirroring the input image format) and `result.json` (`source_language`, `target_language`, `original_text`, `translated_text`, `image_format`, `image_path`).

---

### 4. Run Tests

```bash
# Root crate unit & integration tests (request builder + real WqWDPb response fixtures)
cargo test

# gti-core FFI boundary tests
cargo test -p gti-core --features ffi
```

## Limitations & Disclaimer

- **Reuses an unofficial Google endpoint:** This project relies on Google Translate's internal `WqWDPb` web image-translation endpoint. There is no SLA, versioning, or guarantee of stability — Google may change the page structure, token mechanism, or rate limits at any time.
- **Terms of Service:** Review Google's Terms of Service before shipping or distributing anything built on this endpoint.
- **Privacy:** Captured screenshots are uploaded directly to `translate.google.com` for OCR and translation. Avoid capturing sensitive information.
- **Output resolution cap:** Google's image translation endpoint caps large outputs around ~2 megapixels (aspect ratio and image format are preserved).
- **PoC / Debug receiver note:** `android/app/src/main/AndroidManifest.xml` currently includes an exported debug broadcast receiver (`ScreenshotTriggerReceiver`) used for `adb`-driven testing. Remove it before any production release.

## License

MIT (see `Cargo.toml`).
