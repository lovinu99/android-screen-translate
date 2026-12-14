use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::time::{Duration, Instant};

use clap::{Args, Parser, Subcommand, ValueEnum};
use serde::Serialize;

use gti_translate::auth;
use gti_translate::browser::BrowserConfig;
use gti_translate::client::{translate_direct_with_raw, Translator};
use gti_translate::error::TranslationError;
use gti_translate::request;
use gti_translate::response;
use gti_translate::{TranslationOptions, TranslationResult};

#[derive(Debug, Parser)]
#[command(
    name = "gti-translate",
    version,
    about = "Translate an image through Google Translate's internal WqWDPb RPC"
)]
pub struct Cli {
    #[command(subcommand)]
    command: Command,
}

#[derive(Debug, Subcommand)]
enum Command {
    /// Translate one or more images into WebP + result.json
    Translate(TranslateArgs),
}

#[derive(Clone, Copy, Debug, ValueEnum)]
pub enum AuthMode {
    /// Drive the real Images page in a dedicated Chrome profile (works).
    Browser,
    /// Experimental: replay the request with reqwest (currently rejected by Google).
    Direct,
}

#[derive(Debug, Args)]
pub struct TranslateArgs {
    /// Input image(s). Repeat the flag or pass several paths.
    #[arg(short, long, value_name = "PATH", required = true, num_args = 1..)]
    pub input: Vec<PathBuf>,

    /// Source language tag, or `auto`.
    #[arg(long, default_value = "auto")]
    pub source: String,

    /// Target language tag.
    #[arg(long, default_value = "vi")]
    pub target: String,

    /// Output directory.
    #[arg(short, long, default_value = "./output")]
    pub output: PathBuf,

    /// Authentication strategy.
    #[arg(long, value_enum, default_value_t = AuthMode::Browser)]
    pub auth: AuthMode,

    /// Session file for --auth direct (raw Cookie header, one line). Never logged.
    #[arg(long, value_name = "PATH")]
    pub session_file: Option<PathBuf>,

    /// Chrome profile directory (defaults to a dedicated per-user profile).
    #[arg(long, value_name = "PATH")]
    pub profile: Option<PathBuf>,

    /// Explicit Chrome/Chromium executable.
    #[arg(long, value_name = "PATH")]
    pub chrome: Option<PathBuf>,

    /// DevTools port for the dedicated browser.
    #[arg(long, default_value_t = auth::DEFAULT_PORT)]
    pub port: u16,

    /// Per-image timeout in seconds.
    #[arg(long, default_value_t = auth::DEFAULT_TIMEOUT_SECS)]
    pub timeout: u64,

    /// Keep the Chrome window open after the run.
    #[arg(long)]
    pub keep_browser_open: bool,

    /// Write the raw batchexecute response body to this path (diagnostics).
    ///
    /// The body contains the translated image as base64. Treat it as private data.
    #[arg(long, value_name = "PATH")]
    pub dump_raw: Option<PathBuf>,
}

#[derive(Serialize)]
struct ResultJson<'a> {
    /// `null` when the response carried no source language (e.g. an image with no text).
    source_language: Option<&'a str>,
    target_language: &'a str,
    original_text: &'a str,
    translated_text: &'a str,
    image_format: &'a str,
    image_path: &'a str,
}

pub async fn run(cli: Cli) -> Result<(), TranslationError> {
    match cli.command {
        Command::Translate(args) => translate(args).await,
    }
}

async fn translate(args: TranslateArgs) -> Result<(), TranslationError> {
    auth::validate_language(&args.source, "source")?;
    auth::validate_language(&args.target, "target")?;
    if args.input.is_empty() {
        return Err(TranslationError::InputRead("<none>".into(), "no input images".into()));
    }

    let timeout = Duration::from_secs(args.timeout);
    let options = TranslationOptions::new(args.source.clone(), args.target.clone());

    // Read all inputs up front so a typo fails before a browser is launched.
    let mut images = Vec::with_capacity(args.input.len());
    for path in &args.input {
        let bytes = std::fs::read(path).map_err(|e| {
            TranslationError::InputRead(path.display().to_string(), e.to_string())
        })?;
        if bytes.is_empty() {
            return Err(TranslationError::InputRead(
                path.display().to_string(),
                "file is empty".into(),
            ));
        }
        // Validate the format before any browser is launched: a typo should cost
        // milliseconds, not a Chrome start-up.
        if request::detect_mime(&bytes).is_none() {
            return Err(TranslationError::UnsupportedImage(format!(
                "{}: first bytes match neither PNG, JPEG, GIF nor WebP",
                path.display()
            )));
        }
        images.push((path.clone(), bytes));
    }

    std::fs::create_dir_all(&args.output).map_err(|e| {
        TranslationError::OutputWrite(args.output.display().to_string(), e.to_string())
    })?;

    match args.auth {
        AuthMode::Browser => {
            let config = BrowserConfig {
                chrome_path: args.chrome.clone(),
                profile_dir: args
                    .profile
                    .clone()
                    .unwrap_or_else(auth::default_profile_dir),
                port: args.port,
                timeout,
                keep_browser_open: args.keep_browser_open,
            };
            let mut translator = Translator::connect_or_launch(config).await?;
            let signed_in = translator.is_signed_in().await;
            println!(
                "browser: dedicated Chrome profile (port {}), signed in: {} (sign-in not required)",
                args.port,
                if signed_in { "yes" } else { "no" }
            );

            let mut used_names = HashSet::new();
            let mut failures = 0usize;
            for (index, (path, bytes)) in images.iter().enumerate() {
                println!("\n[{}/{}] {}", index + 1, images.len(), path.display());
                let started = Instant::now();
                match translator.translate_with_raw(bytes, &options).await {
                    Ok((result, raw)) => {
                        let destination = output_dir_for(&args.output, path, index, images.len(), &mut used_names);
                        if let Some(raw_path) = args.dump_raw.as_deref() {
                            write_raw(raw_path, &raw, index, images.len())?;
                        }
                        report_success(&result, &args, &destination, started.elapsed())?;
                    }
                    Err(error) => {
                        eprintln!("  failed: {error}");
                        failures += 1;
                    }
                }
            }
            translator.close().await;

            if failures > 0 {
                return Err(TranslationError::browser(format!(
                    "{failures} of {} image(s) failed",
                    images.len()
                )));
            }
        }
        AuthMode::Direct => {
            let cookie = match auth::load_session(args.session_file.as_deref()) {
                Ok(cookie) => Some(cookie),
                Err(TranslationError::MissingSession) => {
                    println!(
                        "direct: no session supplied; sending an anonymous request \
                         (expected to return an echo of the input, not a translation)"
                    );
                    None
                }
                Err(error) => return Err(error),
            };

            let mut used_names = HashSet::new();
            for (index, (path, bytes)) in images.iter().enumerate() {
                println!("\n[{}/{}] {}", index + 1, images.len(), path.display());
                let started = Instant::now();
                let result = translate_direct_with_raw(bytes, &options, cookie.as_deref(), timeout).await?;
                let destination = output_dir_for(&args.output, path, index, images.len(), &mut used_names);
                if let Some(raw_path) = args.dump_raw.as_deref() {
                    write_raw(raw_path, &result.1, index, images.len())?;
                }
                report_success(&result.0, &args, &destination, started.elapsed())?;
            }
        }
    }

    Ok(())
}

fn output_dir_for(
    root: &Path,
    input: &Path,
    index: usize,
    total: usize,
    used: &mut HashSet<String>,
) -> PathBuf {
    if total == 1 {
        return root.to_path_buf();
    }

    let stem = input
        .file_stem()
        .and_then(|s| s.to_str())
        .unwrap_or("image");
    let stem: String = stem
        .chars()
        .map(|c| if c.is_ascii_alphanumeric() || c == '-' || c == '_' { c } else { '_' })
        .collect();
    let stem = if stem.is_empty() { format!("image-{index}") } else { stem };

    let mut name = stem.clone();
    let mut suffix = 2;
    while !used.insert(name.clone()) {
        name = format!("{stem}-{suffix}");
        suffix += 1;
    }
    root.join(name)
}

fn write_raw(dest: &Path, body: &str, index: usize, total: usize) -> Result<(), TranslationError> {
    let path = if total == 1 {
        dest.to_path_buf()
    } else {
        let stem = dest.file_stem().and_then(|s| s.to_str()).unwrap_or("raw");
        let ext = dest.extension().and_then(|s| s.to_str()).unwrap_or("txt");
        dest.with_file_name(format!("{stem}-{}.{ext}", index + 1))
    };

    if let Some(parent) = path.parent() {
        if !parent.as_os_str().is_empty() {
            std::fs::create_dir_all(parent).map_err(|e| {
                TranslationError::OutputWrite(parent.display().to_string(), e.to_string())
            })?;
        }
    }

    std::fs::write(&path, body).map_err(|e| {
        TranslationError::OutputWrite(path.display().to_string(), e.to_string())
    })?;
    println!("  wrote raw: {}", path.display());
    Ok(())
}

fn report_success(
    result: &TranslationResult,
    args: &TranslateArgs,
    destination: &Path,
    elapsed: Duration,
) -> Result<(), TranslationError> {
    std::fs::create_dir_all(destination).map_err(|e| {
        TranslationError::OutputWrite(destination.display().to_string(), e.to_string())
    })?;

    let extension = request::extension_for_mime(&result.mime_type);
    let image_name = format!("translated.{extension}");
    let image_path = destination.join(&image_name);
    std::fs::write(&image_path, &result.image_bytes).map_err(|e| {
        TranslationError::OutputWrite(image_path.display().to_string(), e.to_string())
    })?;

    // Report only what Google sent. A text-free image yields no source field at all,
    // and echoing the requested value back would be an invented answer.
    let reported = result.source_language.trim();
    let detected = (!reported.is_empty() && reported != "auto").then_some(reported);

    let json = ResultJson {
        source_language: detected,
        target_language: args.target.as_str(),
        original_text: &result.original_text,
        translated_text: &result.translated_text,
        image_format: &result.mime_type,
        image_path: &image_name,
    };
    let json_path = destination.join("result.json");
    let json_text = serde_json::to_string_pretty(&json)?;
    std::fs::write(&json_path, format!("{json_text}\n")).map_err(|e| {
        TranslationError::OutputWrite(json_path.display().to_string(), e.to_string())
    })?;

    let dimensions = response::webp_dimensions(&result.image_bytes)
        .map(|(w, h)| format!(" {w}x{h}"))
        .unwrap_or_default();
    println!(
        "  languages: {} -> {}",
        detected.unwrap_or("not detected"),
        args.target
    );
    println!(
        "  text: {} OCR chars, {} translated chars",
        result.original_text.chars().count(),
        result.translated_text.chars().count()
    );
    println!(
        "  image: {} bytes, {}{}",
        result.image_bytes.len(),
        result.mime_type,
        dimensions
    );
    println!("  latency: {:.2}s", elapsed.as_secs_f64());
    println!("  wrote: {}", image_path.display());
    println!("  wrote: {}", json_path.display());
    Ok(())
}
