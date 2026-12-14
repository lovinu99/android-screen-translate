//! Core translation engine for Google Translate's internal image translation RPC.
//!
//! The portable half — MIME sniffing, `f.req` construction and batchexecute parsing —
//! lives in the [`gti_core`] crate so it can be compiled for Android and exported
//! through UniFFI. This crate adds the desktop transport (a visible Chrome window
//! driven over the DevTools Protocol) and the CLI.
//!
//! Important verified constraint: Google computes `X-Goog-BatchExecute-Bgr` per request
//! inside the page. A hand-built HTTP replay is rejected (RPC error 3), so the working
//! implementation drives a real, visible Chrome window over the DevTools Protocol.

pub mod auth;
pub mod browser;
pub mod client;

pub use gti_core::error;
pub use gti_core::request;
pub use gti_core::response;

pub use client::Translator;
pub use gti_core::{validate_language, TranslationError, TranslationOptions, TranslationResult};

/// Translate one image with the default browser configuration.
///
/// This launches (or attaches to) the dedicated Chrome profile, performs one round trip,
/// and closes a browser it started itself. For batches use [`Translator`] directly.
pub async fn translate_image(
    image_bytes: Vec<u8>,
    options: TranslationOptions,
) -> Result<TranslationResult, TranslationError> {
    let config = browser::BrowserConfig::default();
    let mut translator = Translator::connect_or_launch(config).await?;
    let result = translator.translate(&image_bytes, &options).await;
    translator.close().await;
    result
}
