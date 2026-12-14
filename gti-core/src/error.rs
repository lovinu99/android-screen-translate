use std::time::Duration;

use thiserror::Error;

/// Every failure mode of the translation core.
///
/// The variants are intentionally explicit so callers (CLI now, Kotlin/UniFFI later) can
/// distinguish "bad input" from "Google rejected us" from "the browser broke".
#[derive(Debug, Error)]
pub enum TranslationError {
    #[error("input image is empty")]
    EmptyImage,

    #[error("unsupported image format (expected PNG, JPEG or WebP): {0}")]
    UnsupportedImage(String),

    #[error("invalid language tag for {0}: {1}")]
    InvalidLanguage(String, String),

    #[error("browser automation failed: {0}")]
    Browser(String),

    #[error("could not start Chrome: {0}")]
    BrowserLaunch(String),

    #[error("timed out after {0:?} while waiting for {1}")]
    Timeout(Duration, String),

    /// Google's batchexecute envelope carried an RPC-level error.
    #[error("Google rejected the request (RPC error {code}). {hint}")]
    Rpc { code: i64, hint: String },

    /// `wrb.fr` was returned but its payload was null: the request had no result.
    #[error("Google returned an empty WqWDPb payload (request rejected). {0}")]
    EmptyRpcPayload(String),

    #[error("malformed batchexecute response: {0}")]
    MalformedResponse(String),

    #[error("response did not contain a translated image")]
    MissingImage,

    #[error("returned image is not a valid WebP: {0}")]
    InvalidImage(String),

    /// Guard against the "same image back" failure mode publicly reported for this RPC.
    #[error(
        "Google returned the original image unchanged, so translation did not run. \
         Use a visible Chrome window (headless Chrome echoes the input) and retry. \
         If the window was already visible, the image may legitimately contain no text \
         — an image with no text is returned verbatim and has nothing to translate. \
         If it does contain text, the session may be rate-limited or blocked."
    )]
    ImageUnchanged,

    /// The direct replay was accepted (HTTP 200) but Google echoed the input image.
    ///
    /// This is the observed behaviour of a hand-built `WqWDPb` POST: the request is
    /// structurally valid, yet without the page-computed `X-Goog-BatchExecute-Bgr`
    /// token the server skips translation and returns the uploaded image verbatim.
    #[error(
        "direct replay was accepted (HTTP 200) but Google echoed the input image. \
         The request is structurally valid, so the missing piece is the page-computed \
         X-Goog-BatchExecute-Bgr token; use --auth browser instead"
    )]
    DirectReplayEcho,

    #[error("no usable session cookie was provided; set GOOGLE_TRANSLATE_COOKIE or use --session-file")]
    MissingSession,

    #[error("could not read input image {0}: {1}")]
    InputRead(String, String),

    #[error("could not write output {0}: {1}")]
    OutputWrite(String, String),

    #[error("authentication session was rejected; the cookies are expired or invalid")]
    SessionExpired,

    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),

    /// Transport-level failure (HTTP, WebSocket, WebView). Held as text so the core
    /// depends on no specific transport crate and stays Android-portable.
    #[error("transport error: {0}")]
    Transport(String),

    #[error("JSON error: {0}")]
    Json(#[from] serde_json::Error),

    #[error("WebSocket error: {0}")]
    WebSocket(String),
}

impl TranslationError {
    pub fn browser(msg: impl Into<String>) -> Self {
        Self::Browser(msg.into())
    }

    pub fn malformed(msg: impl Into<String>) -> Self {
        Self::MalformedResponse(msg.into())
    }

    pub fn transport(msg: impl Into<String>) -> Self {
        Self::Transport(msg.into())
    }
}
