use std::path::PathBuf;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use crate::auth;
use crate::browser::{BrowserConfig, ChromeSession};
use crate::error::TranslationError;
use crate::request;
use crate::response;
use crate::{TranslationOptions, TranslationResult};

/// Map a `reqwest` failure into the transport-agnostic core error type.
fn http<T>(result: Result<T, reqwest::Error>) -> Result<T, TranslationError> {
    result.map_err(|e| TranslationError::Transport(e.to_string()))
}

/// Browser-backed translator: one Chrome tab, many images.
///
/// This is the working engine. The page's JavaScript computes the per-request
/// `X-Goog-BatchExecute-Bgr` token, uploads the image through the real file input, and
/// we capture the resulting `WqWDPb` response over CDP.
pub struct Translator {
    session: ChromeSession,
    config: BrowserConfig,
}

impl Translator {
    pub async fn connect_or_launch(config: BrowserConfig) -> Result<Self, TranslationError> {
        let session = ChromeSession::connect_or_launch(&config).await?;
        Ok(Self { session, config })
    }

    /// Whether the controlled tab is signed in to Google (informational).
    pub async fn is_signed_in(&mut self) -> bool {
        self.session.is_signed_in().await
    }

    pub async fn translate(
        &mut self,
        image_bytes: &[u8],
        options: &TranslationOptions,
    ) -> Result<TranslationResult, TranslationError> {
        self.translate_with_raw(image_bytes, options)
            .await
            .map(|(result, _raw)| result)
    }

    /// Same as [`translate`](Self::translate), but also returns the raw batchexecute body.
    ///
    /// The raw body is unredacted server output (it contains the image base64). It exists
    /// for `--dump-raw` diagnostics and must not be logged by callers.
    pub async fn translate_with_raw(
        &mut self,
        image_bytes: &[u8],
        options: &TranslationOptions,
    ) -> Result<(TranslationResult, String), TranslationError> {
        if image_bytes.is_empty() {
            return Err(TranslationError::EmptyImage);
        }
        let mime = request::detect_mime(image_bytes).ok_or_else(|| {
            TranslationError::UnsupportedImage(
                "first bytes match neither PNG, JPEG, GIF nor WebP".into(),
            )
        })?;

        let path = write_temp_image(image_bytes, mime)?;

        let outcome = async {
            self.session
                .navigate(&options.source_language, &options.target_language)
                .await?;
            let body = self
                .session
                .upload_and_capture(&path, self.config.timeout)
                .await?;
            let parsed = response::parse(&body)?;

            if parsed.image_bytes == image_bytes {
                return Err(TranslationError::ImageUnchanged);
            }

            let result = TranslationResult {
                image_bytes: parsed.image_bytes,
                mime_type: parsed.mime_type,
                original_text: parsed.original_text.unwrap_or_default(),
                translated_text: parsed.translated_text.unwrap_or_default(),
                source_language: parsed
                    .source_language
                    .unwrap_or_else(|| options.source_language.clone()),
            };
            Ok((result, body))
        }
        .await;

        let _ = std::fs::remove_file(&path);
        outcome
    }

    pub async fn close(self) {
        self.session.close().await;
    }
}

/// Experimental direct replay (Mode B).
///
/// Reconstructs the `WqWDPb` request and posts it with `reqwest`. This *is* accepted by
/// Google (HTTP 200) once the page's `f.sid`/`bl` values are supplied, but the response
/// is an **echo of the input image**: without the page-computed
/// `X-Goog-BatchExecute-Bgr` token the server skips translation. Kept as an explicit
/// diagnostic and as the seam for a future token implementation.
pub async fn translate_direct(
    image_bytes: &[u8],
    options: &TranslationOptions,
    cookie_header: Option<&str>,
    timeout: Duration,
) -> Result<TranslationResult, TranslationError> {
    translate_direct_with_raw(image_bytes, options, cookie_header, timeout)
        .await
        .map(|(result, _raw)| result)
}

/// Mode B with the raw response body, for `--dump-raw` diagnostics.
pub async fn translate_direct_with_raw(
    image_bytes: &[u8],
    options: &TranslationOptions,
    cookie_header: Option<&str>,
    timeout: Duration,
) -> Result<(TranslationResult, String), TranslationError> {
    if image_bytes.is_empty() {
        return Err(TranslationError::EmptyImage);
    }

    let client = http(
        reqwest::Client::builder()
            .timeout(timeout)
            .cookie_store(true)
            .build(),
    )?;

    let page_url = auth::images_url(&options.source_language, &options.target_language)?;
    let mut page = client
        .get(page_url.clone())
        .header(reqwest::header::USER_AGENT, request::USER_AGENT)
        .header(reqwest::header::ACCEPT_LANGUAGE, "en-US,en;q=0.9");
    if let Some(cookie) = cookie_header {
        page = page.header(reqwest::header::COOKIE, cookie);
    }
    let page = http(page.send().await)?;
    if page.status() == reqwest::StatusCode::UNAUTHORIZED {
        return Err(TranslationError::SessionExpired);
    }
    let html = http(http(page.error_for_status())?.text().await)?;

    let f_sid = scrape_json_field(&html, "FdrFJe").ok_or_else(|| {
        TranslationError::malformed("page did not contain the f.sid (FdrFJe) value")
    })?;
    let bl = scrape_json_field(&html, "cfb2h").ok_or_else(|| {
        TranslationError::malformed("page did not contain the bl (cfb2h) value")
    })?;

    let f_req = request::build_f_req(
        image_bytes,
        &options.source_language,
        &options.target_language,
    )?;

    let mut url = reqwest::Url::parse(&format!(
        "{}{}",
        request::ORIGIN,
        request::BATCHEXECUTE_PATH
    ))
    .map_err(|e| TranslationError::browser(e.to_string()))?;
    let reqid = (SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis()
        % 900_000)
        + 100_000;
    url.query_pairs_mut()
        .append_pair("rpcids", request::RPC_ID)
        .append_pair("source-path", "/")
        .append_pair("f.sid", &f_sid)
        .append_pair("bl", &bl)
        .append_pair("hl", "en-US")
        .append_pair("soc-app", "1")
        .append_pair("soc-platform", "1")
        .append_pair("soc-device", "1")
        .append_pair("_reqid", &reqid.to_string())
        .append_pair("rt", "c");

    let referer = page_url.as_str().to_string();
    let mut post = client
        .post(url)
        .header(
            reqwest::header::CONTENT_TYPE,
            "application/x-www-form-urlencoded;charset=UTF-8",
        )
        .header(reqwest::header::USER_AGENT, request::USER_AGENT)
        .header(reqwest::header::ORIGIN, request::ORIGIN)
        .header(reqwest::header::REFERER, referer)
        .header("X-Same-Domain", "1")
        .header(
            "x-goog-ext-387202953-jspb",
            format!("[\"{}\"]", request::RPC_PATH),
        )
        .form(&[("f.req", f_req)]);
    if let Some(cookie) = cookie_header {
        post = post.header(reqwest::header::COOKIE, cookie);
    }

    let response = http(post.send().await)?;
    if response.status() == reqwest::StatusCode::UNAUTHORIZED {
        return Err(TranslationError::SessionExpired);
    }
    let body = http(http(response.error_for_status())?.text().await)?;
    let parsed = response::parse(&body)?;

    if parsed.image_bytes == image_bytes {
        // A structurally valid POST that comes back unchanged tells us the server
        // skipped translation, which is the documented Mode B limitation.
        return Err(TranslationError::DirectReplayEcho);
    }

    Ok((
        TranslationResult {
            image_bytes: parsed.image_bytes,
            mime_type: parsed.mime_type,
            original_text: parsed.original_text.unwrap_or_default(),
            translated_text: parsed.translated_text.unwrap_or_default(),
            source_language: parsed
                .source_language
                .unwrap_or_else(|| options.source_language.clone()),
        },
        body,
    ))
}

fn scrape_json_field(html: &str, field: &str) -> Option<String> {
    let needle = format!("\"{field}\":\"");
    let start = html.find(&needle)? + needle.len();
    let rest = &html[start..];
    let end = rest.find('"')?;
    let value = &rest[..end];
    (!value.is_empty()).then(|| value.to_string())
}

fn write_temp_image(image_bytes: &[u8], mime: &str) -> Result<PathBuf, TranslationError> {
    let nanos = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let path = std::env::temp_dir().join(format!(
        "gti-translate-{}-{nanos}.{}",
        std::process::id(),
        request::extension_for_mime(mime)
    ));
    std::fs::write(&path, image_bytes)?;
    Ok(path)
}
