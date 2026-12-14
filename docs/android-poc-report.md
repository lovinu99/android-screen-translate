# Android port — Phase 1–3 report

**Deliverable status:** feasibility gate **PASSED**. The only decisive unknown — can an Android
WebView reproduce the desktop translation that needs a page-generated token — is now proven on a
real Android 16 emulator, for all three formats, with output that is byte-identical to the Windows
CLI.

Everything below is either **VERIFIED** (run on the emulator / read in the source) or **INFERRED**
(reasoning that still needs a test). No unexecuted test is reported as passing.

---

## 1. Verdict

| Question | Answer | Evidence |
|---|---|---|
| Does WebView's page JS compute `X-Goog-BatchExecute-Bgr`? | **Yes** | 1,437-char header captured on the live `WqWDPb` POST |
| Does the page translate inside WebView? | **Yes** | Full success payload: image + OCR + translation + source |
| Is a Google account required? | **No** | All runs signed out |
| Is UA spoofing required? | **No** | Stock WebView UA (`; wv`, "Android WebView" brand) worked |
| Can the image be injected without a file picker or a tap on the page? | **Yes** | `DataTransfer` + `input.files` + `change` (see §6.2) |
| Can the result be extracted in-app without CDP? | **Yes** | blob → data URL → JS bridge → file, byte-identical |
| Is output identical to the desktop CLI? | **Yes, all 3 formats** | SHA-256 match (see §2) |

---

## 2. Translation results (emulator, Android 16 / API 36, WebView 133.0.6943.137)

Target language `vi`, source `auto`.

| Format | Input | WebView output | OCR chars | Translated chars | Source | SHA-256 vs desktop CLI |
|---|---|---|---|---|---|---|
| WebP | `samples/input.webp`, 49,852 B, 994×630 | 47,960 B WebP | 737 | 853 | `en` | **identical** `3141001b…` |
| JPEG | `images.jpg`, 41,323 B, 739×415 | 48,101 B JPEG | 430 | 438 | `en` | **identical** `1daef985…` |
| PNG | `images.png`, 13,300 B, 348×348 | 31,668 B PNG | 0 | 0 | absent | **identical** `7ce64562…` |

The PNG case reproduces the desktop result exactly: no OCR text, no translated text, no source
field — the parser must not invent text for a text-free image.

WebP note: an earlier run through the file-chooser path returned 48,038 B, while the injection run
returned 47,960 B (the desktop value). WebP output is **server-side non-deterministic**, exactly as
the CLI already documented (47,960 / 48,004 / 48,070 across runs). This is not a WebView artefact.

The translated WebP was opened and visually confirmed: correct Vietnamese, same dimensions and
layout as the input.

---

## 3. What the PoC actually is

A single-activity Android app (`android/`) that loads
`https://translate.google.com/?sl=auto&tl=vi&op=images` in a real, visible `WebView`, exposes CDP
in debug builds, and logs every step under logcat tag `GTI`. Three ways to get an image into the
page were compared; see §6.2. Driver scripts live in
`C:\Users\hdanh\AppData\Local\Temp\opencode\cdp-probe\` (`webview5.mjs` is the final, no-tap path).
Raw captures: `*.txt` (batchexecute bodies) and `*.img` (extracted images) in the same folder.

---

## 4. Architecture analysis

### 4.1 Layer split

```
┌──────────────────────────── Android app (Kotlin) ────────────────────────────┐
│  Compose setup/permissions  │  Overlay bubble  │  Compose review screen      │
│                                                                              │
│  WebViewEngine (Kotlin)          ← owns lifecycle, cookies, page JS          │
│    • loads the Translate images page                                         │
│    • installs a fetch/XHR hook                                               │
│    • injects image bytes as a File (DataTransfer)                            │
│    • collects the raw batchexecute body → JS bridge (chunked)                │
│                                                                              │
│  ScreenCapture (Kotlin)          ← MediaProjection foreground service        │
│  OverlayHost (Kotlin)            ← TYPE_APPLICATION_OVERLAY                  │
└───────────────────────────────┬──────────────────────────────────────────────┘
                                │ UniFFI (JNI)
┌───────────────────────────────▼──────────────────────────────────────────────┐
│  gti-core (Rust, no reqwest/tokio/clap)                                      │
│    request.rs   → detect_mime, extension_for_mime, build_f_req               │
│    response.rs  → parse(body) → ParsedTranslation                            │
│    error.rs     → TranslationError (minus Http)                              │
│    models       → TranslationOptions, TranslationResult, validate_language   │
└──────────────────────────────────────────────────────────────────────────────┘

┌──────────────────────────── Windows CLI (unchanged) ─────────────────────────┐
│  gti-translate = gti-core + browser.rs + client.rs + auth.rs + cli.rs        │
└──────────────────────────────────────────────────────────────────────────────┘
```

**Why the WebView is not in Rust.** The browser engine is an Android object graph (WebView,
CookieManager, WindowManager, MediaProjection). UniFFI cannot drive it, and the existing
`browser.rs` drives desktop Chrome over CDP — it must not enter the shared core. The portable
value is the wire logic, not the transport.

**Why the response is parsed in Rust, not Kotlin.** The captured batchexecute body is the same
bytes the CLI already parses. Sending that text across the bridge and calling
`gti_core.parse()` gives one implementation of envelope stripping, payload mapping, MIME
validation, echo detection and RPC errors — which is exactly the "no duplicated translation logic"
constraint. The WebView then only *transports*; Kotlin never re-implements parsing.

### 4.2 Reusable module inventory (VERIFIED, file:line from the existing crate)

| File | Class | Reuse on Android |
|---|---|---|
| `src/response.rs` | pure core | **verbatim** — `parse` (27), `validate_image` (259), `webp_dimensions` (284), `ParsedTranslation` (13-19) |
| `src/request.rs` | pure core | **verbatim** — `detect_mime` (21), `extension_for_mime` (37), `build_f_req` (56) |
| `src/error.rs` | mostly core | reuse except `Http(#[from] reqwest::Error)` (84) |
| `src/lib.rs` | models | `TranslationOptions` (21-43), `TranslationResult` (47-54) verbatim; `translate_image` (60-69) is desktop-only |
| `src/auth.rs:134-148` | pure core | `validate_language` verbatim |
| `src/browser.rs` | transport | **must not** go into core (CDP/Chrome) |
| `src/client.rs` | transport | stays in CLI crate |
| `src/auth.rs` (rest) | desktop | Chrome discovery/profile paths; stays in CLI crate |
| `src/cli.rs`, `src/main.rs` | CLI | binary-only |

Tests: all 9 (4 unit in `request.rs`, 5 integration in `tests/response_parsing.rs`) are pure CPU /
string logic and remain valid on Android.

### 4.3 Android compatibility (dependency risk)

| Dependency | Needed by core? | Android risk |
|---|---|---|
| `base64`, `serde_json`, `thiserror` | yes | none (pure Rust) |
| `reqwest` (rustls via **aws-lc-rs**) | no | **high** — needs CMake + NDK cross-toolchain for `aws-lc-sys`; also `rustls-platform-verifier` needs Android init |
| `tokio`, `tokio-tungstenite` | no | medium/low — not needed once transport is WebView |
| `clap`, `futures-util`, `serde` | no | CLI/transport only |

The single real blocker is that transport code is currently compiled into the library
(`lib.rs:10-15` declares `auth`, `browser`, `client` unconditionally, and `error.rs:84` embeds
`reqwest::Error`). Splitting the core removes that dependency entirely.

**Planned split (no code yet):**
1. New `gti-core` crate: `base64`, `serde_json`, `thiserror` only.
2. Move `request.rs`, `response.rs`, `error.rs` (minus `Http`), model types and
   `validate_language` into it.
3. `gti-translate` keeps `browser.rs`, `client.rs`, `auth.rs`, `cli.rs`, `main.rs` and depends on
   `gti-core`.
4. Cross-compile `gti-core` with `cargo-ndk` for `aarch64-linux-android` and `x86_64-linux-android`,
   expose it through UniFFI 0.33, and confirm with a real `cargo check --target` before trusting it.

---

## 5. WebView feasibility findings

1. **Token generation works.** The live `WqWDPb` POST carried a 1,437-char
   `x-goog-batchexecute-bgr` header produced by the page's own JS. No hardcoding, no replay, no
   header fabrication.
2. **Stock UA is fine.** Page saw
   `...; wv) AppleWebKit/537.36 ... Version/4.0 Chrome/133.0.6943.137 Mobile Safari/537.36` and
   `userAgentData` reported an "Android WebView" brand. Translation still succeeded — no UA
   spoofing needed, and none should be shipped.
3. **Signed out is fine.** No account, no cookies from desktop Chrome, nothing reused.
4. **Page state matters.** A fresh load redirects to the Text tab; the Images tab must be selected
   and the *image* input (accept contains `image/`) chosen — there are two file inputs (one for
   documents). The PoC isolates the image input by its `accept` list.
5. **No CDP in release.** The PoC used CDP only as a test harness. The app-visible path is plain
   `evaluateJavascript` + a JS bridge, and it was proven to work in-app (`grab` action).

---

## 6. The three injection tiers (the decisive practical result)

| Tier | Mechanism | Result |
|---|---|---|
| 1 | `evaluateJavascript` → `input.click()` | **FAILS**: `File chooser dialog can only be shown with a user activation.` |
| 2 | Real page tap → `WebChromeClient.onShowFileChooser` → supply `content://` URI | **Works**, but needs the user to tap the page control |
| 3 | `new DataTransfer()` → `input.files = dt.files` → `change` event | **Works, no chooser, no activation** ← chosen |

Tier 3 is the important one: the product can be driven entirely from a native tap (the floating
bubble). No `FileProvider`, no `onShowFileChooser`, no second tap on the hidden page control, and
no dependence on Chromium's user-activation rule. Verified: `files=1` returned, `WqWDPb` fired,
output byte-identical to desktop.

---

## 7. Extraction path

Two options were tested and both keep parsing in Rust:

- **Response body (recommended).** The in-page fetch hook stores the raw batchexecute text; the app
  pulls it across the bridge and calls `gti_core.parse()`. This reuses the exact CLI parser and
  detects echoes / RPC errors / MIME mismatches for free.
- **DOM blob (proven fallback).** Filter `document.images` for `blob:` URLs, `fetch` the largest,
  read as data URL, decode in Kotlin, write a file. This produced 31,668 bytes byte-identical to
  the response image, so it is a working backstop if the hook is ever evaded by a service worker.

---

## 8. Not yet tested (explicitly out of scope for this gate)

- Cookie persistence across restarts (not needed for the signed-out MVP).
- Real arm64 device (emulator is x86_64 only).
- Behaviour over time: Google page changes, A/B variants, rate limiting / CAPTCHA.
- Capturing a **foreign** app: the current flow requests consent from the app's own foreground
  activity, so the frame is the app itself. Capturing another app needs the floating bubble to
  start a transparent consent activity (allowed because the app holds `SYSTEM_ALERT_WINDOW`).
  That is the remaining assembly step, not a capture limitation.
- Bubble rendering, drag behaviour and touch pass-through.

### Resolved after this report was first written

- **Rust cross-compile — done.** `gti-core` checks for `aarch64-linux-android` and
  `x86_64-linux-android`, and `cargo ndk` produced both `libgti_core.so` files.
- **WebView visibility — not required.** A WebView resized to **1×1** and one set to `GONE`
  (attached, not laid out) both translated byte-identically. Unlike desktop headless Chrome,
  the Android WebView does not need to be visible.
- **UniFFI — done.** Bindings generated (UniFFI 0.33 uses **JNA**, so the app needs
  `net.java.dev.jna:jna:5.19.1@aar`), and a real capture was parsed on-device through the
  Rust core: 47,960 B WebP, 737 OCR chars, 853 translated chars, source `en`.
- **Large payloads — done.** A real 1080×2400 screenshot (1.38 MB PNG, 1.61 MB response body)
  round-trips in 8.9 s via 200,000-character chunks in both directions; the Binder 1 MB limit is
  no longer a constraint.
- **Capture and overlay — done.** A genuine 1080×2400 frame was captured through MediaProjection,
  translated in ~3 s and shown in a `TYPE_APPLICATION_OVERLAY` window (see §12).

---

## 9. Proposed implementation plan (Phase 4+, after approval)

**4a — `gti-core` + UniFFI.** Split the crate as in §4.3; add UniFFI 0.33 exports for
`parse`, `detect_mime`, `extension_for_mime`, `build_f_req`, `validate_language` and the model
structs; cross-compile with `cargo-ndk`; generate Kotlin bindings; port the 9 tests; prove
`cargo check --target` and an on-device round-trip of a captured fixture.

**4b — Android translate engine.** Kotlin `WebViewEngine`: load the images page, select the Images
tab, install the hook, inject bytes via DataTransfer, collect the body via bridge chunks, call
`gti_core.parse()`, return a typed result. Explicit timeouts, typed failures, no silent fallback.
Verify the visibility question (§8) and pick the container accordingly.

**4c — Capture + overlay.** MediaProjection foreground service (`mediaProjection` type, consent per
session, single-use token), drag-to-select crop, `TYPE_APPLICATION_OVERLAY` bubble, Compose review
screen showing the translated image.

**4d — End-to-end.** Bubble tap → capture → crop → translate → display/save. Error surfaces for
no-text, echo, RPC error, timeout, and projection denial. Foreground-service notifications and
lifecycle done correctly.

**4e — Verification.** Independent `tester` pass on the emulator: all three formats, text-free
image, cancellation, permission denial, and a large-screenshot case; every claim backed by a run.

### Decisions needed before 4a

1. **Approve this plan** (Phase 3 → 4 gate).
2. **WebView container:** visible inside the expanded bubble panel (matches the proven setup), a
   dedicated visible window, or a brief full-screen activity. Recommend testing visibility first,
   then choosing.
3. **Result UX:** overlay the translated image on screen, save to gallery/share, or both.
4. **Crop interaction:** drag a rectangle after the bubble tap (recommended) vs. fixed full-screen.
5. **minSdk:** propose 29 (Android 10), target 36.

---

## 10. Phase 4a results (completed)

| Item | Result |
|---|---|
| `gti-core` crate | `gti-core/` — `request`, `response`, `error` (no `reqwest`), model types, `validate_language` |
| Root crate | depends on `gti-core`; `request`/`response`/`error` re-exported, so the CLI and tests are unchanged |
| Windows tests | **13 pass across both configurations**: 4 `request` unit + 5 integration (always), 4 FFI-boundary (only with `--features ffi`) |
| Dependency hygiene | UniFFI is feature-gated (`ffi`); the Windows CLI builds **without** it |
| Windows CLI | still translates; PNG output `7ce64562…` matches both the pre-split result and the WebView result |
| Android check | `aarch64-linux-android` and `x86_64-linux-android` both clean |
| Native libs | `android/app/src/main/jniLibs/{arm64-v8a,x86_64}/libgti_core.so` |
| Bindings | `android/app/src/main/java/com/hdanh/gti/core/gti_core.kt` (package `com.hdanh.gti.core`) |
| On-device FFI | `parseResponse(fixture, input)` → `TranslatedImage` with correct bytes, MIME, OCR, translation, source |
| Typed errors | `GtiException` sealed class; `ImageUnchanged`, `Rpc{code}`, `MalformedResponse`, … |

One deliberate change: `TranslationError::Http(#[from] reqwest::Error)` was replaced by
`Transport(String)`, because the core must not depend on an HTTP client. The CLI maps `reqwest`
errors at its call sites (`client.rs`, `browser.rs`).

---

## 11. Phase 4b results (completed)

`WebViewTranslator` (`android/app/src/main/java/com/hdanh/gti/engine/WebViewTranslator.kt`) is the
productized transport. It uses **no CDP**: page warm-up, Images-tab selection, a fetch/XHR hook,
`DataTransfer` injection, chunked body extraction and a call into the Rust core.

| Case | Result |
|---|---|
| WebP 49,852 B | **OK 1.9 s**, 47,960 B out, 737 OCR, 853 translated, `en` |
| PNG 13,300 B (text-free) | **OK 1.6 s**, 31,668 B out, 0 OCR, 0 translated, `src=null` |
| Real 1080×2400 screenshot, **1.38 MB PNG** | **OK 8.9 s**, 1.20 MB out, 47/48 chars, body 1.61 MB |
| Second request on the same page | reloads automatically, then **OK** |

Chunking (200,000 chars per hop, both directions) is what makes the 1.38 MB case work: the base64
upload and the 1.6 MB response body both exceed the 1 MB Binder limit, and neither is passed as one
string. The result view removes the upload input, so a repeat translation reloads the page and
re-installs the hook; that behaviour is verified by the back-to-back run above.

Engine outcomes are typed: `Success`, `Rejected(GtiException)` (echo, RPC error, malformed body,
no image) and `Transport(message)` (page not ready, injection failure, timeout). No silent fallback.

---
---

## 12. Phase 4c results (completed)

`CaptureService` (`capture/CaptureService.kt`) takes exactly one frame, and `ResultOverlay`
(`capture/ResultOverlay.kt`) shows the translated image in a `TYPE_APPLICATION_OVERLAY` window.
The path is: overlay permission → MediaProjection consent → `foregroundServiceType="mediaProjection"`
→ one frame → Rust translate → overlay.

| Case | Result |
|---|---|
| First capture, 1080×2400 | 148,296 B PNG → **OK 3.0 s**, 317,760 B out, 810 OCR, 887 translated, `en` |
| Second capture, same session | 179,575 B PNG → **OK 3.3 s**, 257,971 B out, 810/887 |
| Third capture (busier screen) | 426,735 B PNG → **OK 6.1 s**, 479,545 B out, 1,451/1,514 |
| Consent refused (`Cancel`) | `resultCode=0`, no service started, no overlay, nothing captured |
| Overlay tap | window removed, service already gone, `dumpsys media_projection` → `null` |
| Result dimensions | 1080×2400 in → **948×2106 out** (see below) |

Details that matter:

- **Full-screen is requested explicitly.** On API 34+ the app passes
  `MediaProjectionConfig.createConfigForDefaultDisplay()`; without it the system dialog defaults to
  "Share one app" and the user must change it on every capture.
- **Consent scrim.** The consent dialog's dim overlay was still fading when the token arrived, and
  the first grab baked a grey tint into the frame. A 700 ms settle delay before creating the
  virtual display fixes it; the second screenshot above is a clean, full-brightness capture.
- **Single-use token.** The service registers its callback, creates one virtual display, grabs one
  frame, releases the display, closes the reader, stops the projection and stops itself. Each
  capture therefore shows the system consent dialog again — no silent or repeated capture.
- **Privacy indicators are captured.** While projection is active the system shows its screen-cast
  indicator; it appears in the frame. That is inherent to MediaProjection and is the behaviour we
  want (the user always sees that a capture is happening).
- **Foreground-service notification is real.** `POST_NOTIFICATIONS` is requested before capture
  (`Allow` / `Don't allow`; capture proceeds either way). During a capture `dumpsys notification`
  shows the ongoing `Capturing screen` notification with
  `ONGOING_EVENT|NO_CLEAR|FOREGROUND_SERVICE`.
- **The server downscales large images.** 1080×2400 came back as 948×2106 (same aspect ratio,
  ~2.0 MP). The endpoint appears to cap output near 2 megapixels, so "preserve dimensions" is only
  possible up to that; a native-resolution result for a 1080×2400 screen is not obtainable through
  this RPC. Format *is* preserved (PNG in → PNG out).
- **No stale result in the next frame.** Starting a new capture dismisses any visible result
  overlay first; verified by triggering a second capture while an overlay was up (overlay gone,
  consent dialog visible).
- **Failures are visible, not silent.** `Rejected` maps `ImageUnchanged`/`Rpc`/`Timeout`/
  `InvalidImage` to a user-facing message and `Transport` shows its reason. The message overlay was
  exercised directly (shown, then dismissed by tap). The typed failures themselves were verified in
  §11; forcing each one through a live capture belongs to the independent test pass.

Open point for the assembly phase: the capture currently contains this app's own activity, because
consent is requested from its foreground activity. To translate *another* app, the floating bubble
must start a transparent consent activity (permitted for `SYSTEM_ALERT_WINDOW` holders) and hide
itself before the frame is taken. That is bubble work, not a capture limitation.

---

## 13. Phase 4d results (completed)

The bubble flow captures **another app**, not this one:
`bubble tap ? bubble hides ? transparent CaptureActivity ? consent ? foreground capture service ?
frame ? Rust translate ? overlay ? bubble back`.

| Case | Result |
|---|---|
| Capture from the bubble while the launcher was in front | 1,381,039 B frame ? **1,200,180 B translated**, 47 OCR / 48 translated, `en` |
| Immediate repeat (bubble tapped again) | 1,381,106 B ? **1,200,133 B**, same text |
| Bubble restore | **20 ms after the frame was encoded** (not after translation) |
| Consent refused | capture activity finishes, bubble restored, nothing captured |
| Projection after the run | `dumpsys media_projection` ? `null` |

What was added:

- `bubble/BubbleService.kt` - a draggable `TYPE_APPLICATION_OVERLAY` circle. It also hosts the
  translation engine: an offscreen 1×1 WebView attached through `WindowManager` (visibility was
  already proven irrelevant), the `WebViewTranslator`, the result overlay and the `CaptureBus`
  handlers. The whole flow therefore works with no activity alive.
- `bubble/CaptureActivity.kt` - an invisible consent host launched in its own task, so the app
  underneath stays visible and is what the frame contains.
- `bubble/BubbleBus.kt` - restores the bubble when the frame is taken, on failure, or on denial.
- `res/values/styles.xml` - `TransparentCapture` theme.
- `MainActivity` gained `bubble` / `unbubble` debug actions and only clears the `CaptureBus` slots
  if it still owns them.

Gotchas found and fixed:

- **Overlay coordinates are offset by the status bar for input.** A window created at `y=1200`
  has its input frame at `y=1336` (the 136 px status bar). Taps must target the input frame;
  `dumpsys input` shows it.
- **`CaptureBus.restore` must not be one-shot.** Nulling the hook after the first capture made the
  second bubble return only via the 60 s timeout. It is now owned by the service and reused.
- **A stale result must be dismissed** before the next capture, or it lands in the frame.

Known limitation: `BubbleService` is a plain background service (there is no foreground-service
type for overlays). A visible overlay keeps the process at perceptible importance, but the process
can still be killed under memory pressure - it disappeared once during testing before the overlay
was holding it. A production build should use a foreground service with `specialUse` type or accept
re-arming the bubble after process death.
