//! Tests for the UniFFI boundary: the mapping from a parsed payload to `TranslatedImage`
//! and the typed `GtiError` surface. These run exactly what Kotlin calls.

#![cfg(feature = "ffi")]

use base64::engine::general_purpose::STANDARD;
use base64::Engine;

use gti_core::ffi::{parse_response, GtiError};

const PNG: &[u8] = b"\x89PNG\r\n\x1a\nSOME-PNG-BODY";

fn envelope(image: &[u8], mime: &str, text: Option<(&str, &str, &str)>) -> String {
    let mut payload = serde_json::json!([[STANDARD.encode(image), mime]]);
    if let Some((original, translated, source)) = text {
        payload = serde_json::json!([
            [STANDARD.encode(image), mime],
            original,
            translated,
            source
        ]);
    }
    let payload = payload.to_string();
    let envelope = serde_json::json!([[
        "wrb.fr",
        "WqWDPb",
        payload,
        serde_json::Value::Null,
        serde_json::Value::Null,
        serde_json::Value::Null,
        "generic"
    ]]);
    format!("{}{}\n{}\n", ")]}'\n\n", envelope.to_string().len(), envelope)
}

#[test]
fn maps_a_successful_payload_to_the_ffi_record() {
    let body = envelope(PNG, "image/png", Some(("Hello", "Xin chào", "en")));
    let result = parse_response(body, b"a different input image".to_vec())
        .expect("successful payload must map");
    assert_eq!(result.image_bytes, PNG);
    assert_eq!(result.mime_type, "image/png");
    assert_eq!(result.original_text, "Hello");
    assert_eq!(result.translated_text, "Xin chào");
    assert_eq!(result.source_language.as_deref(), Some("en"));
}

#[test]
fn reports_an_echo_as_image_unchanged() {
    let body = envelope(PNG, "image/png", None);
    match parse_response(body, PNG.to_vec()) {
        Err(GtiError::ImageUnchanged) => {}
        other => panic!("expected ImageUnchanged, got {other:?}"),
    }
}

#[test]
fn a_text_free_payload_keeps_source_absent() {
    let body = envelope(PNG, "image/png", None);
    let result = parse_response(body, b"unrelated".to_vec()).expect("text-free payload must map");
    assert!(result.original_text.is_empty());
    assert!(result.translated_text.is_empty());
    assert!(result.source_language.is_none(), "no source must be invented");
}

#[test]
fn maps_rpc_errors_to_a_typed_variant() {
    // Verified shape from fixtures/wqwdpb_rpc_error.txt:
    // ["er",null,null,null,null,400,null,null,null,3]
    let envelope = serde_json::json!([[
        "er",
        serde_json::Value::Null,
        serde_json::Value::Null,
        serde_json::Value::Null,
        serde_json::Value::Null,
        400,
        serde_json::Value::Null,
        serde_json::Value::Null,
        serde_json::Value::Null,
        3
    ]]);
    let body = format!("{}{}\n{}\n", ")]}'\n\n", envelope.to_string().len(), envelope);
    match parse_response(body, b"input".to_vec()) {
        Err(GtiError::Rpc { code, .. }) => assert_eq!(code, 3),
        other => panic!("expected Rpc, got {other:?}"),
    }
}
