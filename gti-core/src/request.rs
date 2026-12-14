use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use serde_json::json;

use crate::error::TranslationError;

/// batchexecute RPC id for `/DataService.GetImageTranslation`.
pub const RPC_ID: &str = "WqWDPb";

/// Server method the RPC id maps to (sent by the web client as `x-goog-ext-...-jspb`).
pub const RPC_PATH: &str = "/DataService.GetImageTranslation";

pub const ORIGIN: &str = "https://translate.google.com";
pub const BATCHEXECUTE_PATH: &str = "/_/TranslateWebserverUi/data/batchexecute";

/// Browser user agent used for the experimental direct-replay mode.
pub const USER_AGENT: &str = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) \
    AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

/// Sniff the small set of image formats Google accepts on the Images tab.
pub fn detect_mime(bytes: &[u8]) -> Option<&'static str> {
    if bytes.starts_with(b"\x89PNG\r\n\x1a\n") {
        return Some("image/png");
    }
    if bytes.starts_with(&[0xFF, 0xD8, 0xFF]) {
        return Some("image/jpeg");
    }
    if bytes.len() >= 12 && &bytes[0..4] == b"RIFF" && &bytes[8..12] == b"WEBP" {
        return Some("image/webp");
    }
    if bytes.starts_with(b"GIF87a") || bytes.starts_with(b"GIF89a") {
        return Some("image/gif");
    }
    None
}

pub fn extension_for_mime(mime: &str) -> &'static str {
    match mime {
        "image/png" => "png",
        "image/jpeg" => "jpg",
        "image/gif" => "gif",
        _ => "webp",
    }
}

/// Build the exact `f.req` body used by `DataService.GetImageTranslation`.
///
/// Shape (verified against the live web client):
///
/// ```text
/// [[["WqWDPb","[[\"<base64>\",\"image/webp\"],\"auto\",\"vi\"]",null,"generic"]]]
/// ```
///
/// The image tuple is a *JSON string* nested inside the outer JSON array. Newline-free
/// compact serialization is used, matching what the page sends.
pub fn build_f_req(
    image_bytes: &[u8],
    source_language: &str,
    target_language: &str,
) -> Result<String, TranslationError> {
    if image_bytes.is_empty() {
        return Err(TranslationError::EmptyImage);
    }
    let mime = detect_mime(image_bytes).ok_or_else(|| {
        TranslationError::UnsupportedImage(
            "first bytes match neither PNG, JPEG, GIF nor WebP".into(),
        )
    })?;

    let image = json!([STANDARD.encode(image_bytes), mime]);
    let inner = serde_json::to_string(&json!([
        image,
        source_language,
        target_language
    ]))?;

    let outer = json!([[[
        RPC_ID,
        inner,
        serde_json::Value::Null,
        "generic"
    ]]]);

    Ok(serde_json::to_string(&outer)?)
}

#[cfg(test)]
mod tests {
    use super::*;

    const PNG: &[u8] = b"\x89PNG\r\n\x1a\nrest";

    #[test]
    fn f_req_matches_the_observed_payload_shape() {
        let body = build_f_req(PNG, "auto", "vi").unwrap();
        let outer: serde_json::Value = serde_json::from_str(&body).unwrap();
        assert_eq!(outer[0][0][0], RPC_ID);
        assert_eq!(outer[0][0][3], "generic");
        assert!(outer[0][0][2].is_null());

        let inner = outer[0][0][1].as_str().expect("inner payload is a JSON string");
        let inner: serde_json::Value = serde_json::from_str(inner).unwrap();
        assert_eq!(inner[0][1], "image/png");
        assert_eq!(inner[1], "auto");
        assert_eq!(inner[2], "vi");
        assert_eq!(
            inner[0][0].as_str().unwrap(),
            STANDARD.encode(PNG),
            "base64 must be standard, padded base64"
        );
    }

    #[test]
    fn rejects_unknown_bytes() {
        assert!(matches!(
            build_f_req(b"not an image", "auto", "vi"),
            Err(TranslationError::UnsupportedImage(_))
        ));
    }

    #[test]
    fn detects_webp() {
        let header = b"RIFF\x24\x00\x00\x00WEBPVP8 ";
        assert_eq!(detect_mime(header), Some("image/webp"));
    }

    #[test]
    fn detects_every_supported_container() {
        assert_eq!(
            detect_mime(&[0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10]),
            Some("image/jpeg")
        );
        assert_eq!(detect_mime(b"GIF89a...."), Some("image/gif"));
        assert_eq!(detect_mime(PNG), Some("image/png"));
        // The output extension must follow what Google returns, not a fixed ".webp".
        assert_eq!(extension_for_mime("image/jpeg"), "jpg");
        assert_eq!(extension_for_mime("image/png"), "png");
        assert_eq!(extension_for_mime("image/webp"), "webp");
    }
}
