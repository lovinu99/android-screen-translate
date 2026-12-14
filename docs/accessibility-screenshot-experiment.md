# Experiment: AccessibilityService.takeScreenshot() as a MediaProjection replacement

Status: PoC complete, **not** integrated into the production capture path. `CaptureService`
(MediaProjection) is unchanged.

## 0. Test device (important)

The only device attached to this machine was the emulator:

| Property | Value |
|---|---|
| Device | `sdk_gphone64_x86_64` (Google emulator) |
| Android | 16 / API 36 |
| Manufacturer | Google |

**No Samsung device was attached, so nothing in this report was tested on Samsung or One UI.**
Section 4 separates what was measured from what is analysis only. Everything marked "measured"
was run on the emulator above.

## 1. What was inspected

- Existing capture: `capture/CaptureService.kt` - MediaProjection, one virtual display, one frame,
  single-use token, consent dialog per capture.
- `AccessibilityService` docs (developer.android.com): `takeScreenshot(int displayId,
  Executor, TakeScreenshotCallback)` and `takeScreenshotOfWindow(int, Executor, callback)`.
- `AccessibilityService.ScreenshotResult`: `getHardwareBuffer()`, `getColorSpace()`,
  `getTimestamp()`; the buffer must be closed by the caller.
- `AccessibilityServiceInfo`: in the public SDK the capability is **not** a
  `canTakeScreenshot()` method - it is the `android:canTakeScreenshot` XML attribute surfaced as
  `CAPABILITY_CAN_TAKE_SCREENSHOT` through `getCapabilities()`.
- Error constants: `INTERNAL_ERROR=1`, `NO_ACCESSIBILITY_ACCESS=2`, `INTERVAL_TIME_SHORT=3`,
  `INVALID_DISPLAY=4`, `INVALID_WINDOW=5`, `SECURE_WINDOW=6`.
- Google Play "Use of the AccessibilityService API" policy.

## 2. PoC implementation

Isolated, in the PoC app only:

| File | Purpose |
|---|---|
| `capture/ScreenshotAccessibilityService.kt` | Accessibility service. No event handling, no window content; exposes the instance for screenshot requests. |
| `res/xml/accessibility_service_config.xml` | `canTakeScreenshot="true"`, `canRetrieveWindowContent="false"`, only `typeWindowStateChanged` events. |
| `capture/AccessibilityScreenshot.kt` | Typed bridge: `takeScreenshot` → `Bitmap.wrapHardwareBuffer` → software copy → PNG bytes, plus `ScreenshotException(code)`. |
| `capture/ScreenshotTriggerReceiver.kt` | adb-triggered capture for tests that cannot tap the bubble (single/burst). Debug only. |
| `capture/SecureTestActivity.kt` | FLAG_SECURE test surface. |
| `MainActivity` | `a11y` (capture → existing translate → existing overlay), `burst`, settings shortcut, secure test. |
| `bubble/BubbleService.kt` | When the accessibility service is connected, the bubble captures through it instead of showing the MediaProjection consent dialog. |

The user enables the service exactly as any accessibility service:
Settings → Accessibility → Downloaded apps → "GTI screen translation" → toggle → Allow.
This was done once through the real UI (`Allow GTI screen translation to have full control of
your device?` → Allow) and `canTakeScreenshot=true` was logged on connect.

No UI hierarchy scraping, no automatic text reading. `onAccessibilityEvent` is empty and
`canRetrieveWindowContent` is false.

## 3. Test results (measured on the emulator, API 36)

| Case | Result | Size | Capture latency | Notes |
|---|---|---|---|---|
| Home screen (bubble) | OK | 1080×2400 | 14 ms | Translated and shown in the overlay |
| Settings | OK | 1080×2400 | 15 ms | Bubble is hidden by the system over Settings, so the trigger was used |
| Chrome webpage | OK | 1080×2400 | 13 ms | 321 OCR chars translated through the bubble |
| Third-party app (VideoTemplate) | OK | 1080×2400 | 23 ms | Normal app UI |
| Small text (8-10 px page) | OK | 1080×2400 | 13 ms | Capture fine; OCR quality is the existing engine limitation |
| FLAG_SECURE activity | OK at API level, **frame fully black** | 1080×2400 | 14 ms | Sampled pixels are (0,0,0) everywhere; no error code is returned |
| Rotation (landscape) | OK | **2400×1080** | 15 ms | Dimensions follow the display |
| Rapid consecutive (5 at once) | **1 of 5 OK**, 4 × code 3 | - | 22 ms (the one) | `INTERVAL_TIME_SHORT`; window is about 1 s |
| Locked screen | OK, dark frame | 1080×2400 | 16 ms | 15,638 B while locked vs 1.28 MB unlocked; no error |
| Service disabled while running | `onUnbind` + `onDestroy` | - | - | Next request fails with "accessibility service not connected" (app-level typed failure) |
| Re-enabled | OK | 1080×2400 | 11 ms | Service reconnects without restarting the app |

Latency details: the hardware capture itself is **11-26 ms**. The callback total is
**144-200 ms** in steady state and up to **~880 ms** for the first request after an idle period.
For comparison, the MediaProjection path needs a consent dialog every time plus ~1.5-2 s to the
first frame (700 ms settle delay + virtual display creation).

Memory (measured with `dumpsys meminfo`): each shot needs a transient hardware buffer plus an
ARGB_8888 copy, 1080×2400×4 ≈ **10.4 MB each**. Java heap used went from 10.8 MB to 15.8 MB after
a burst, native heap stayed at ~20 MB. Buffers are closed and bitmaps recycled in the PoC.

Translation: the existing Rust core and WebView engine handled the accessibility frames without
changes (~3 s for an in-app frame, ~4-6 s for full launcher frames), and the existing overlay
displayed the result.

## 4. API compatibility analysis

Measured on Android 16:
- `takeScreenshot` works on the default display, respects rotation, and returns a
  `ScreenshotResult` that converts cleanly to a Bitmap.
- Rate limit: one shot per about a second; extra requests fail immediately with code 3.
- FLAG_SECURE: the frame is blanked to black; the API still reports success for a display
  screenshot. A caller cannot distinguish "secure" from "black screen" by the error code, so a
  product must treat black output as a possible failure.
- Locked/off screen: succeeds with a dark frame.
- Disabling the service unbinds it; the app must handle "not connected" and re-arm.

Not measured (no device): Samsung One UI behaviour. Analysis only:
- `takeScreenshot` is a standard AOSP framework API (API 30+), so it exists on Samsung phones
  running One UI 3 (Android 11) or newer. Samsung does not remove platform APIs.
- Samsung's accessibility settings live in its own layout and One UI adds battery optimisation
  that may kill background services. Whether the service survives is untested.
- Older devices below Android 11 have no `takeScreenshot` at all; the app must fall back.

Compatibility with the current app: `minSdk` is 26, so all calls are guarded by
`Build.VERSION.SDK_INT >= 30` and the feature simply reports unsupported below 11.

## 5. Permission and privacy implications

- The only manifest permission is `BIND_ACCESSIBILITY_SERVICE` (system bind). The user grant is
  the Settings toggle, not a runtime dialog.
- An enabled accessibility service is a **persistent, broad grant**: it survives reboots and app
  restarts until the user turns it off, unlike MediaProjection's per-session consent.
- The system warning shown to the user is the generic "full control of your device" one. Our
  service declares no window-content access, but users cannot see that detail.
- Captures include everything visible except secure windows (status bar, notifications, other
  apps, keyboards). The per-capture consent that MediaProjection provides does not exist here.
- Google Play: apps using the Accessibility API must complete the Accessibility declaration in
  Play Console and show a prominent in-app disclosure with affirmative consent, unless they are
  accessibility tools (`isAccessibilityTool=true`), which a translation app is not. Misuse or
  undeclared use can suspend the app and the developer account. The service's `description`
  string is not a substitute for the in-app disclosure.
- Debug hook: `ScreenshotTriggerReceiver` is exported. It only logs and saves to app cache, but it
  must not ship in a release build.

## 6. Recommendation

**C. Hybrid** for a Play-distributed product; **B. Accessibility only** if the app is sideloaded
or enterprise-only.

- Keep MediaProjection as the default, always-available path: per-session consent, no Play
  accessibility declaration, works below Android 11.
- Offer the accessibility screenshot as an **opt-in "no dialog each time" mode**, with the
  required prominent disclosure and a one-tap path to Settings. Use it when the user has enabled
  it; otherwise fall back to MediaProjection automatically.
- Both paths already produce PNG bytes that go through the same Rust core and WebView engine, so
  the hybrid costs one branch, not two pipelines.
- Treat a black/empty frame as a possible secure-window capture and surface it, since the API
  does not report an error.
- Before claiming Samsung support, run the same matrix on a real One UI device: service
  survival under battery optimisation, rotation, secure apps (banking), and the Settings-based
  enable flow.

Why not B alone: measured results are excellent (11-26 ms, no dialog), but the persistent
device-wide grant and Play policy exposure are real costs for a general consumer app. Why not A
alone: the consent dialog on every capture is the exact friction this experiment was meant to
remove.
