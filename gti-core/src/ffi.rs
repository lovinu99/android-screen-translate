//! UniFFI boundary for the Android (and any non-Rust) client.
//!
//! Only pure core work crosses this boundary: MIME sniffing, `f.req` construction and
//! batchexecute parsing. The transport (WebView / Chrome) never does — it only hands
//! the raw response body to [`parse_response`].

use crate::error::TranslationError;
use crate::request;
use crate::response::{self, ParsedTranslation};

/// Record returned to Kotlin. `source_language` is `None` when the payload carried no
/// source field (for example a text-free image), matching the CLI's `result.json`.
#[derive(Debug, Clone, uniffi::Record)]
pub struct TranslatedImage {
    pub image_bytes: Vec<u8>,
    pub mime_type: String,
    pub original_text: String,
    pub translated_text: String,
    pub source_language: Option<String>,
}

/// Typed error surface. Deliberately flat-ish so Kotlin can match on variants; the
/// detailed message is carried in the payload where it matters.
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum GtiError {
    #[error("input image is empty")]
    EmptyImage,

    #[error("unsupported image format: {detail}")]
    UnsupportedImage { detail: String },

    #[error("invalid language tag for {what}: {tag}")]
    InvalidLanguage { what: String, tag: String },

    #[error("Google rejected the request (RPC error {code}). {hint}")]
    Rpc { code: i64, hint: String },

    #[error("Google returned an empty payload: {detail}")]
    EmptyRpcPayload { detail: String },

    #[error("malformed batchexecute response: {detail}")]
    MalformedResponse { detail: String },

    #[error("response did not contain a translated image")]
    MissingImage,

    #[error("returned image failed validation: {detail}")]
    InvalidImage { detail: String },

    #[error("Google returned the original image unchanged; translation did not run")]
    ImageUnchanged,

    #[error("timed out after {millis} ms while waiting for {waiting_for}")]
    Timeout { millis: u64, waiting_for: String },

    #[error("{detail}")]
    Other { detail: String },
}

impl From<TranslationError> for GtiError {
    fn from(error: TranslationError) -> Self {
        match error {
            TranslationError::EmptyImage => GtiError::EmptyImage,
            TranslationError::UnsupportedImage(detail) => GtiError::UnsupportedImage { detail },
            TranslationError::InvalidLanguage(what, tag) => GtiError::InvalidLanguage { what, tag },
            TranslationError::Rpc { code, hint } => GtiError::Rpc { code, hint },
            TranslationError::EmptyRpcPayload(detail) => GtiError::EmptyRpcPayload { detail },
            TranslationError::MalformedResponse(detail) => GtiError::MalformedResponse { detail },
            TranslationError::MissingImage => GtiError::MissingImage,
            TranslationError::InvalidImage(detail) => GtiError::InvalidImage { detail },
            TranslationError::ImageUnchanged => GtiError::ImageUnchanged,
            TranslationError::Timeout(limit, waiting_for) => GtiError::Timeout {
                millis: limit.as_millis() as u64,
                waiting_for,
            },
            other => GtiError::Other {
                detail: other.to_string(),
            },
        }
    }
}

impl ParsedTranslation {
    /// Map a parsed payload to the FFI record, preserving "field absent" semantics.
    fn into_translated(self) -> TranslatedImage {
        TranslatedImage {
            image_bytes: self.image_bytes,
            mime_type: self.mime_type,
            original_text: self.original_text.unwrap_or_default(),
            translated_text: self.translated_text.unwrap_or_default(),
            source_language: self.source_language,
        }
    }
}

/// Parse the raw batchexecute body captured from the page.
///
/// Returns [`GtiError::ImageUnchanged`] when Google echoed the input verbatim, which is
/// the failure mode of a request made without the page-computed token.
#[uniffi::export]
pub fn parse_response(
    body: String,
    input_image: Vec<u8>,
) -> Result<TranslatedImage, GtiError> {
    let parsed = response::parse(&body)?;
    if parsed.image_bytes == input_image {
        return Err(GtiError::ImageUnchanged);
    }
    response::validate_image(&parsed.image_bytes, &parsed.mime_type)?;
    Ok(parsed.into_translated())
}

/// Sniff the container from the first bytes; `None` means unsupported.
#[uniffi::export]
pub fn detect_mime(bytes: Vec<u8>) -> Option<String> {
    request::detect_mime(&bytes).map(str::to_string)
}

/// File extension for a returned MIME type.
#[uniffi::export]
pub fn extension_for_mime(mime: String) -> String {
    request::extension_for_mime(&mime).to_string()
}

/// Build the `f.req` body. Kept for parity with the CLI and for tests; the WebView
/// transport lets the page build its own request.
#[uniffi::export]
pub fn build_f_req(
    image_bytes: Vec<u8>,
    source_language: String,
    target_language: String,
) -> Result<String, GtiError> {
    Ok(request::build_f_req(
        &image_bytes,
        &source_language,
        &target_language,
    )?)
}

/// Validate a language tag before using it in a URL.
#[uniffi::export]
pub fn validate_language_tag(tag: String, what: String) -> Result<(), GtiError> {
    Ok(crate::model::validate_language(&tag, &what)?)
}
