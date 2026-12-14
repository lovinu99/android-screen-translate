use crate::error::TranslationError;

/// Languages for one translation.
#[derive(Debug, Clone)]
pub struct TranslationOptions {
    pub source_language: String,
    pub target_language: String,
}

impl TranslationOptions {
    pub fn new(source: impl Into<String>, target: impl Into<String>) -> Self {
        Self {
            source_language: source.into(),
            target_language: target.into(),
        }
    }
}

impl Default for TranslationOptions {
    fn default() -> Self {
        Self {
            source_language: "auto".into(),
            target_language: "vi".into(),
        }
    }
}

/// What Google actually returned. Text fields may be empty when the payload did not
/// include them; they are never invented.
#[derive(Debug, Clone)]
pub struct TranslationResult {
    pub image_bytes: Vec<u8>,
    pub mime_type: String,
    pub original_text: String,
    pub translated_text: String,
    pub source_language: String,
}

/// Validate a language tag before it is placed into the page URL.
pub fn validate_language(tag: &str, what: &str) -> Result<(), TranslationError> {
    let ok = !tag.is_empty()
        && tag.len() <= 16
        && tag
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '-' || c == '_');
    if ok {
        Ok(())
    } else {
        Err(TranslationError::InvalidLanguage(
            what.to_string(),
            tag.to_string(),
        ))
    }
}
