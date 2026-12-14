//! Platform-independent core of the Google Translate image translation client.
//!
//! Everything here is pure CPU/string work: MIME sniffing, `f.req` construction and
//! batchexecute response parsing. It has no HTTP client, no browser automation and no
//! CLI dependencies, so it compiles unchanged for Android (see `docs/android-poc-report.md`).
//!
//! The transport is deliberately not part of this crate: on Windows a visible Chrome
//! window drives the page, on Android a WebView does. Both hand the raw batchexecute
//! body to [`response::parse`].

pub mod error;
#[cfg(feature = "ffi")]
pub mod ffi;
pub mod request;
pub mod response;

mod model;

#[cfg(feature = "ffi")]
uniffi::setup_scaffolding!();

pub use error::TranslationError;
pub use model::{validate_language, TranslationOptions, TranslationResult};
pub use response::{parse, validate_image, webp_dimensions, ParsedTranslation};
