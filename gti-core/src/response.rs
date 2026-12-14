use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use serde_json::Value;

use crate::error::TranslationError;
use crate::request::{detect_mime, RPC_ID};

/// Fields actually present in a successful `WqWDPb` payload.
///
/// Verified shape (live capture, headed Chrome):
/// `[ [base64_image, "image/webp"], original_text, translated_text, "en" ]`
#[derive(Debug, Clone)]
pub struct ParsedTranslation {
    pub image_bytes: Vec<u8>,
    pub mime_type: String,
    pub original_text: Option<String>,
    pub translated_text: Option<String>,
    pub source_language: Option<String>,
}

/// Parse a batchexecute response body for the `WqWDPb` envelope.
///
/// The parser never relies on fixed character offsets or naive substring matching:
/// it strips the anti-XSSI prefix, tolerates the length-prefix lines (which can desync
/// on multibyte text), extracts complete JSON values with a string-aware scanner, then
/// walks the envelope structure.
pub fn parse(body: &str) -> Result<ParsedTranslation, TranslationError> {
    let body = strip_xssi(body);
    let chunks = extract_json_values(body)?;
    if chunks.is_empty() {
        return Err(TranslationError::malformed(
            "response contained no JSON values after the anti-XSSI prefix",
        ));
    }

    let mut payload: Option<String> = None;
    let mut rpc_error: Option<(i64, String)> = None;

    for chunk in chunks {
        let value: Value = serde_json::from_str(chunk).map_err(|e| {
            TranslationError::malformed(format!("chunk is not valid JSON: {e}"))
        })?;
        let envelopes = match value.as_array() {
            Some(envelopes) => envelopes,
            None => continue,
        };

        for envelope in envelopes {
            let fields = match envelope.as_array() {
                Some(fields) => fields,
                None => continue,
            };
            match fields.first().and_then(Value::as_str) {
                Some("er") => {
                    let rpc_code = fields
                        .get(9)
                        .and_then(Value::as_i64)
                        .or_else(|| fields.get(5).and_then(Value::as_i64))
                        .unwrap_or(0);
                    let http = fields.get(5).and_then(Value::as_i64).unwrap_or(0);
                    rpc_error = Some((rpc_code, format!("HTTP status {http}")));
                }
                Some("wrb.fr") => {
                    if fields.get(1).and_then(Value::as_str) != Some(RPC_ID) {
                        continue;
                    }
                    match fields.get(2) {
                        Some(Value::Null) | None => {
                            let code = fields
                                .get(5)
                                .and_then(Value::as_array)
                                .and_then(|a| a.first())
                                .and_then(Value::as_i64)
                                .unwrap_or(0);
                            rpc_error = Some((code, "empty WqWDPb payload".into()));
                        }
                        Some(Value::String(text)) => payload = Some(text.clone()),
                        Some(other @ Value::Array(_)) => {
                            payload = Some(serde_json::to_string(other)?);
                        }
                        _ => {}
                    }
                }
                _ => {}
            }
        }
    }

    if let Some(payload) = payload {
        return parse_payload(&payload);
    }
    if let Some((code, extra)) = rpc_error {
        return Err(TranslationError::Rpc {
            code,
            hint: hint_for(code, &extra),
        });
    }
    Err(TranslationError::malformed(
        "no `wrb.fr` envelope for WqWDPb was found",
    ))
}

fn hint_for(code: i64, extra: &str) -> String {
    match code {
        3 => format!(
            "Google reported an invalid request ({extra}). A replay made outside the real \
             page lacks the page-computed X-Goog-BatchExecute-Bgr token. Use browser mode \
             (drives the live Images page) or refresh the dedicated Chrome profile."
        ),
        7 | 16 => format!(
            "Google reported an authentication/permission failure ({extra}). Sign in to the \
             dedicated Chrome profile and retry."
        ),
        8 => format!("Google reported resource exhaustion ({extra}); wait and retry once."),
        _ => format!(
            "Google reported {extra}. The response did not include a usable payload."
        ),
    }
}

fn parse_payload(payload: &str) -> Result<ParsedTranslation, TranslationError> {
    let mut value: Value = serde_json::from_str(payload)
        .map_err(|e| TranslationError::malformed(format!("payload is not JSON: {e}")))?;

    // Defensive: some batchexecute payloads are JSON encoded twice.
    if let Some(inner) = value.as_str() {
        value = serde_json::from_str(inner)
            .map_err(|e| TranslationError::malformed(format!("double-encoded payload: {e}")))?;
    }

    let fields = value
        .as_array()
        .ok_or_else(|| TranslationError::malformed("payload is not an array"))?;

    let image = fields
        .first()
        .and_then(Value::as_array)
        .ok_or(TranslationError::MissingImage)?;
    let encoded = image
        .first()
        .and_then(Value::as_str)
        .ok_or(TranslationError::MissingImage)?;

    let compact: String = encoded.chars().filter(|c| !c.is_whitespace()).collect();
    if compact.is_empty() {
        return Err(TranslationError::MissingImage);
    }
    let image_bytes = STANDARD
        .decode(compact.as_bytes())
        .map_err(|e| TranslationError::InvalidImage(format!("base64 decode failed: {e}")))?;
    if image_bytes.is_empty() {
        return Err(TranslationError::MissingImage);
    }

    let declared = image.get(1).and_then(Value::as_str).unwrap_or("");
    let mime_type = if declared.starts_with("image/") {
        declared.to_string()
    } else {
        detect_mime(&image_bytes)
            .unwrap_or("application/octet-stream")
            .to_string()
    };

    validate_image(&image_bytes, &mime_type)?;

    let text_at = |index: usize| {
        fields
            .get(index)
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|text| !text.is_empty())
            .map(str::to_owned)
    };

    Ok(ParsedTranslation {
        image_bytes,
        mime_type,
        original_text: text_at(1),
        translated_text: text_at(2),
        source_language: text_at(3),
    })
}

fn strip_xssi(body: &str) -> &str {
    let trimmed = body.trim_start_matches('\u{feff}').trim_start();
    if let Some(rest) = trimmed.strip_prefix(")]}'") {
        rest.trim_start_matches(|c| c == '\r' || c == '\n')
    } else {
        trimmed
    }
}

/// Extract every complete top-level JSON value, skipping `rt=c` length lines.
fn extract_json_values(input: &str) -> Result<Vec<&str>, TranslationError> {
    let bytes = input.as_bytes();
    let mut values = Vec::new();
    let mut i = 0usize;

    while i < bytes.len() {
        while i < bytes.len() && bytes[i].is_ascii_whitespace() {
            i += 1;
        }
        if i >= bytes.len() {
            break;
        }
        if bytes[i] != b'[' && bytes[i] != b'{' {
            while i < bytes.len() && bytes[i] != b'\n' {
                i += 1;
            }
            continue;
        }

        let start = i;
        let mut depth = 0i32;
        let mut in_string = false;
        let mut escaped = false;
        let mut closed = false;

        while i < bytes.len() {
            let byte = bytes[i];
            if in_string {
                if escaped {
                    escaped = false;
                } else if byte == b'\\' {
                    escaped = true;
                } else if byte == b'"' {
                    in_string = false;
                }
            } else {
                match byte {
                    b'"' => in_string = true,
                    b'[' | b'{' => depth += 1,
                    b']' | b'}' => {
                        depth -= 1;
                        if depth == 0 {
                            i += 1;
                            closed = true;
                            break;
                        }
                    }
                    _ => {}
                }
            }
            i += 1;
        }

        if !closed {
            return Err(TranslationError::malformed(
                "unterminated JSON value in batchexecute body",
            ));
        }
        values.push(&input[start..i]);
    }

    Ok(values)
}

/// Validate an image before it is written to disk.
pub fn validate_image(bytes: &[u8], declared_mime: &str) -> Result<(), TranslationError> {
    let detected = detect_mime(bytes)
        .ok_or_else(|| TranslationError::InvalidImage("unrecognised image signature".into()))?;

    if !declared_mime.starts_with("image/") {
        return Err(TranslationError::InvalidImage(format!(
            "declared MIME type {declared_mime:?} is not an image"
        )));
    }

    if detected == "image/webp" {
        let (width, height) = webp_dimensions(bytes).ok_or_else(|| {
            TranslationError::InvalidImage("WebP header/chunk is truncated or invalid".into())
        })?;
        if width == 0 || height == 0 || width > 20_000 || height > 20_000 {
            return Err(TranslationError::InvalidImage(format!(
                "implausible WebP dimensions {width}x{height}"
            )));
        }
    }

    Ok(())
}

/// Parse the canvas dimensions of a WebP container (VP8, VP8L or VP8X).
pub fn webp_dimensions(bytes: &[u8]) -> Option<(u32, u32)> {
    if bytes.len() < 16 || &bytes[0..4] != b"RIFF" || &bytes[8..12] != b"WEBP" {
        return None;
    }

    let mut offset = 12usize;
    while offset + 8 <= bytes.len() {
        let fourcc = &bytes[offset..offset + 4];
        let size = u32::from_le_bytes(bytes[offset + 4..offset + 8].try_into().ok()?) as usize;
        let data = offset + 8;
        if size > bytes.len() || data + size > bytes.len() {
            return None;
        }

        match fourcc {
            b"VP8X" if size >= 10 => {
                let width = 1 + u32::from_le_bytes([bytes[data + 4], bytes[data + 5], bytes[data + 6], 0]);
                let height = 1 + u32::from_le_bytes([bytes[data + 7], bytes[data + 8], bytes[data + 9], 0]);
                return Some((width, height));
            }
            b"VP8 " if size >= 10 => {
                if bytes[data + 3] != 0x9d || bytes[data + 4] != 0x01 || bytes[data + 5] != 0x2a {
                    return None;
                }
                let width = (u16::from_le_bytes([bytes[data + 6], bytes[data + 7]]) & 0x3fff) as u32;
                let height = (u16::from_le_bytes([bytes[data + 8], bytes[data + 9]]) & 0x3fff) as u32;
                return Some((width, height));
            }
            b"VP8L" if size >= 5 && bytes[data] == 0x2f => {
                let b1 = bytes[data + 1] as u32;
                let b2 = bytes[data + 2] as u32;
                let b3 = bytes[data + 3] as u32;
                let b4 = bytes[data + 4] as u32;
                let width = 1 + (((b2 & 0x3f) << 8) | b1);
                let height = 1 + (((b4 & 0x0f) << 10) | (b3 << 2) | ((b2 & 0xc0) >> 6));
                return Some((width, height));
            }
            _ => {}
        }

        offset = data + size + (size & 1);
    }

    None
}
