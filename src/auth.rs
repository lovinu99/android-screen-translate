use std::env;
use std::path::{Path, PathBuf};

use crate::error::TranslationError;
use crate::request;

/// Environment variable holding a raw `Cookie:` header value (Mode B fallback).
///
/// The value is a credential. It is never logged, never written to disk by this crate,
/// and never embedded in `result.json`.
pub const SESSION_ENV: &str = "GOOGLE_TRANSLATE_COOKIE";

/// Default debugging port for the dedicated Chrome profile.
pub const DEFAULT_PORT: u16 = 9222;

/// Default timeout for one translation round trip.
pub const DEFAULT_TIMEOUT_SECS: u64 = 120;

/// Locate a Chrome/Chromium executable without touching any Windows-only API.
///
/// Order: explicit CLI path -> `GTI_CHROME` -> `CHROME_PATH` -> well-known locations.
pub fn find_chrome(explicit: Option<&Path>) -> Result<PathBuf, TranslationError> {
    if let Some(path) = explicit {
        return executable(path).ok_or_else(|| {
            TranslationError::BrowserLaunch(format!(
                "Chrome path does not exist or is not executable: {}",
                path.display()
            ))
        });
    }

    for var in ["GTI_CHROME", "CHROME_PATH"] {
        if let Ok(value) = env::var(var) {
            if !value.trim().is_empty() {
                let path = PathBuf::from(value);
                if let Some(found) = executable(&path) {
                    return Ok(found);
                }
            }
        }
    }

    for candidate in chrome_candidates() {
        if let Some(found) = executable(&candidate) {
            return Ok(found);
        }
    }

    Err(TranslationError::BrowserLaunch(
        "Google Chrome was not found. Pass --chrome <path> or set GTI_CHROME.".into(),
    ))
}

fn executable(path: &Path) -> Option<PathBuf> {
    if path.is_file() {
        Some(path.to_path_buf())
    } else {
        None
    }
}

fn chrome_candidates() -> Vec<PathBuf> {
    let mut paths = Vec::new();

    if cfg!(target_os = "windows") {
        for base in ["PROGRAMFILES", "PROGRAMFILES(X86)", "LOCALAPPDATA"] {
            if let Ok(root) = env::var(base) {
                paths.push(
                    PathBuf::from(root)
                        .join("Google")
                        .join("Chrome")
                        .join("Application")
                        .join("chrome.exe"),
                );
            }
        }
    }

    if cfg!(target_os = "macos") {
        paths.push(PathBuf::from(
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        ));
        paths.push(PathBuf::from(
            "/Applications/Chromium.app/Contents/MacOS/Chromium",
        ));
    }

    if cfg!(target_os = "linux") {
        for name in ["google-chrome", "google-chrome-stable", "chromium", "chromium-browser"] {
            paths.push(PathBuf::from("/usr/bin").join(name));
            paths.push(PathBuf::from("/usr/local/bin").join(name));
        }
    }

    paths
}

/// Default directory for the dedicated (non-default) Chrome profile.
///
/// A dedicated profile is mandatory: Chrome 136+ refuses remote debugging on the default
/// profile, and we must never touch the user's everyday browser data.
pub fn default_profile_dir() -> PathBuf {
    if cfg!(target_os = "windows") {
        if let Ok(local) = env::var("LOCALAPPDATA") {
            return PathBuf::from(local)
                .join("gti-translate")
                .join("chrome-profile");
        }
    }
    if cfg!(target_os = "macos") {
        if let Ok(home) = env::var("HOME") {
            return PathBuf::from(home)
                .join("Library")
                .join("Application Support")
                .join("gti-translate")
                .join("chrome-profile");
        }
    }
    if let Ok(cache) = env::var("XDG_CACHE_HOME") {
        return PathBuf::from(cache)
            .join("gti-translate")
            .join("chrome-profile");
    }
    if let Ok(home) = env::var("HOME") {
        return PathBuf::from(home)
            .join(".cache")
            .join("gti-translate")
            .join("chrome-profile");
    }
    env::temp_dir().join("gti-translate").join("chrome-profile")
}

/// Validate a language tag before it is placed into the page URL.
///
/// The implementation is shared with the Android core, which is why it lives there.
pub use gti_core::validate_language;

/// Build the Images-tab URL used to drive the real web client.
pub fn images_url(source: &str, target: &str) -> Result<reqwest::Url, TranslationError> {
    validate_language(source, "source")?;
    validate_language(target, "target")?;
    let mut url = reqwest::Url::parse("https://translate.google.com/")
        .map_err(|e| TranslationError::Browser(e.to_string()))?;
    url.query_pairs_mut()
        .append_pair("sl", source)
        .append_pair("tl", target)
        .append_pair("op", "images");
    Ok(url)
}

/// Load a cookie header for the experimental direct-replay mode.
///
/// Order: explicit file -> `--session-file` caller path -> `GOOGLE_TRANSLATE_COOKIE`.
/// The returned string must never be printed.
pub fn load_session(session_file: Option<&Path>) -> Result<String, TranslationError> {
    let path = session_file.map(|p| p.to_path_buf()).or_else(|| {
        let default = PathBuf::from(".session");
        default.is_file().then_some(default)
    });

    let raw = match path {
        Some(path) => std::fs::read_to_string(&path).map_err(|e| {
            TranslationError::Browser(format!(
                "could not read session file {}: {e}",
                path.display()
            ))
        })?,
        None => env::var(SESSION_ENV).map_err(|_| TranslationError::MissingSession)?,
    };

    let value = raw.trim().to_string();
    if value.is_empty() {
        return Err(TranslationError::MissingSession);
    }
    if value.contains('\r') || value.contains('\n') {
        return Err(TranslationError::Browser(
            "session cookie must be a single line without CR/LF".into(),
        ));
    }
    // Tolerate a pasted "Cookie: ..." prefix.
    let value = value
        .strip_prefix("Cookie:")
        .or_else(|| value.strip_prefix("cookie:"))
        .unwrap_or(&value)
        .trim()
        .to_string();

    if value.is_empty() {
        return Err(TranslationError::MissingSession);
    }
    Ok(value)
}

/// Best-effort description of a cookie header that never reveals its contents.
pub fn describe_cookie_header(header: &str) -> String {
    let names: Vec<&str> = header
        .split(';')
        .filter_map(|part| part.split('=').next())
        .map(str::trim)
        .filter(|name| !name.is_empty())
        .collect();
    format!("{} cookie pair(s): {}", names.len(), names.join(", "))
}

/// Convenience: the page URL's origin, used for `Origin`/`Referer` headers.
pub fn origin() -> &'static str {
    request::ORIGIN
}
