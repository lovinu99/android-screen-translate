use gti_translate::error::TranslationError;
use gti_translate::response::{parse, webp_dimensions};

const SUCCESS: &str = include_str!("fixtures/wqwdpb_success.txt");
const ECHO: &str = include_str!("fixtures/wqwdpb_echo.txt");
const RPC_ERROR: &str = include_str!("fixtures/wqwdpb_rpc_error.txt");
const INPUT: &[u8] = include_bytes!("../samples/input.webp");

#[test]
fn parses_a_real_successful_capture() {
    let parsed = parse(SUCCESS).expect("live capture must parse");

    assert_eq!(parsed.mime_type, "image/webp");
    assert_eq!(parsed.image_bytes.len(), 47_960);
    assert_eq!(webp_dimensions(&parsed.image_bytes), Some((994, 630)));
    assert_ne!(
        parsed.image_bytes, INPUT,
        "a translated image must not be the input bytes"
    );

    let original = parsed.original_text.expect("OCR text present");
    let translated = parsed.translated_text.expect("translated text present");
    assert!(original.contains("Graveyard Keeper 2 Calendar"));
    assert!(translated.contains("Lịch Graveyard Keeper 2"));
    assert_eq!(parsed.source_language.as_deref(), Some("en"));
}

#[test]
fn parses_the_echo_response_without_inventing_text() {
    let parsed = parse(ECHO).expect("echo capture must parse");
    assert_eq!(parsed.mime_type, "image/webp");
    assert_eq!(parsed.image_bytes.len(), INPUT.len());
    assert_eq!(parsed.image_bytes, INPUT, "echo is byte-identical to input");
    assert!(parsed.original_text.is_none());
    assert!(parsed.translated_text.is_none());
    assert!(parsed.source_language.is_none());
}

#[test]
fn surfaces_rpc_error_3() {
    match parse(RPC_ERROR) {
        Err(TranslationError::Rpc { code, .. }) => assert_eq!(code, 3),
        other => panic!("expected Rpc error, got {other:?}"),
    }
}

#[test]
fn a_text_free_image_yields_no_text_and_no_source() {
    // Verified shape for an image containing no text: `[[base64, "image/png"]]` — the
    // same shape as the echo, with no text fields at all.
    let payload = "[[\"iVBORw0KGgo=\",\"image/png\"]]";
    let envelope = serde_json::json!([[
        "wrb.fr",
        "WqWDPb",
        payload,
        serde_json::Value::Null,
        serde_json::Value::Null,
        serde_json::Value::Null,
        "generic"
    ]]);
    let prefix = ")]}'\n\n";
    let body = format!("{prefix}{}\n{}\n", envelope.to_string().len(), envelope);

    let parsed = parse(&body).expect("text-free payload must parse");
    assert_eq!(parsed.mime_type, "image/png");
    assert_eq!(parsed.image_bytes, b"\x89PNG\r\n\x1a\n");
    assert!(parsed.original_text.is_none());
    assert!(parsed.translated_text.is_none());
    assert!(parsed.source_language.is_none(), "no source must be invented");
}

#[test]
fn rejects_garbage_and_truncated_bodies() {
    assert!(matches!(
        parse("this is not batchexecute"),
        Err(TranslationError::MalformedResponse(_))
    ));
    assert!(matches!(
        parse(")]}'\n\n10\n[[\"wrb.fr\""),
        Err(TranslationError::MalformedResponse(_))
    ));
}
