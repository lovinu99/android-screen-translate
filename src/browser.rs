use std::collections::VecDeque;
use std::path::{Path, PathBuf};
use std::process::Stdio;
use std::time::{Duration, Instant};

use base64::engine::general_purpose::STANDARD;
use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use serde_json::{json, Value};
use tokio::net::TcpStream;
use tokio::process::{Child, Command};
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::{connect_async, MaybeTlsStream, WebSocketStream};

use crate::auth;
use crate::error::TranslationError;

type Ws = WebSocketStream<MaybeTlsStream<TcpStream>>;

/// Configuration for the dedicated Chrome instance.
#[derive(Debug, Clone)]
pub struct BrowserConfig {
    pub chrome_path: Option<PathBuf>,
    pub profile_dir: PathBuf,
    pub port: u16,
    pub timeout: Duration,
    pub keep_browser_open: bool,
}

impl Default for BrowserConfig {
    fn default() -> Self {
        Self {
            chrome_path: None,
            profile_dir: auth::default_profile_dir(),
            port: auth::DEFAULT_PORT,
            timeout: Duration::from_secs(auth::DEFAULT_TIMEOUT_SECS),
            keep_browser_open: false,
        }
    }
}

/// A Chrome instance we drive over the DevTools Protocol.
///
/// The request itself is issued by the page's own JavaScript. That is deliberate:
/// Google's `X-Goog-BatchExecute-Bgr` header is computed per request by the page and
/// cannot be reproduced from Rust, so replaying a hand-built HTTP request is rejected
/// with RPC error 3.
pub struct ChromeSession {
    pub cdp: Cdp,
    child: Option<Child>,
    launched_here: bool,
    keep_open: bool,
}

impl ChromeSession {
    /// Attach to an existing DevTools endpoint, or launch a dedicated Chrome profile.
    pub async fn connect_or_launch(config: &BrowserConfig) -> Result<Self, TranslationError> {
        // Attach first: repeated CLI runs should not open a browser every time.
        if let Ok(cdp) = Cdp::connect(config.port).await {
            let mut session = Self {
                cdp,
                child: None,
                launched_here: false,
                keep_open: true,
            };
            session.enable_domains().await?;
            return Ok(session);
        }

        let chrome = auth::find_chrome(config.chrome_path.as_deref())?;
        std::fs::create_dir_all(&config.profile_dir).map_err(|e| {
            TranslationError::BrowserLaunch(format!(
                "could not create Chrome profile directory {}: {e}",
                config.profile_dir.display()
            ))
        })?;

        let initial_url = auth::images_url("auto", "vi")?;
        let child = launch_chrome(&chrome, config, &initial_url)?;
        wait_for_devtools(config.port, Duration::from_secs(40)).await?;
        let cdp = Cdp::connect(config.port).await?;

        let mut session = Self {
            cdp,
            child: Some(child),
            launched_here: true,
            keep_open: config.keep_browser_open,
        };
        session.enable_domains().await?;
        Ok(session)
    }

    async fn enable_domains(&mut self) -> Result<(), TranslationError> {
        self.cdp.call("Network.enable", json!({})).await?;
        self.cdp.call("DOM.enable", json!({})).await?;
        self.cdp.call("Page.enable", json!({})).await?;
        self.cdp.call("Runtime.enable", json!({})).await?;
        Ok(())
    }

    /// Navigate the controlled tab to the Images page for the requested languages.
    pub async fn navigate(&mut self, source: &str, target: &str) -> Result<(), TranslationError> {
        let url = auth::images_url(source, target)?;
        self.cdp.clear_events();
        self.cdp
            .call("Page.navigate", json!({ "url": url.as_str() }))
            .await?;
        Ok(())
    }

    /// Wait until the Images UI exposes a file input, then return its DOM node id.
    ///
    /// Bounded poll: the page is client-rendered, so the input does not exist at
    /// navigation time.
    pub async fn wait_for_file_input(
        &mut self,
        timeout: Duration,
    ) -> Result<i64, TranslationError> {
        let deadline = Instant::now() + timeout;
        loop {
            match self.find_file_input().await {
                Ok(Some(node)) => return Ok(node),
                Ok(None) => {}
                Err(error) => {
                    // A navigation can invalidate the document mid-query; keep polling
                    // until the deadline instead of failing the whole run.
                    if Instant::now() >= deadline {
                        return Err(error);
                    }
                }
            }

            if Instant::now() >= deadline {
                return Err(TranslationError::Timeout(
                    timeout,
                    "the Images page file input".into(),
                ));
            }
            tokio::time::sleep(Duration::from_millis(300)).await;
        }
    }

    async fn find_file_input(&mut self) -> Result<Option<i64>, TranslationError> {
        let document = self.cdp.call("DOM.getDocument", json!({ "depth": 0 })).await?;
        let root = match document.get("root").and_then(|r| r.get("nodeId")).and_then(Value::as_i64)
        {
            Some(root) => root,
            None => return Ok(None),
        };

        let found = self
            .cdp
            .call(
                "DOM.querySelectorAll",
                json!({ "nodeId": root, "selector": "input[type=file]" }),
            )
            .await?;

        Ok(found
            .get("nodeIds")
            .and_then(Value::as_array)
            .and_then(|ids| ids.last())
            .and_then(Value::as_i64))
    }

    /// Give the page a local file and wait for its `WqWDPb` response body.
    ///
    /// Returns the raw batchexecute body; parsing lives in [`crate::response`].
    pub async fn upload_and_capture(
        &mut self,
        image_path: &Path,
        timeout: Duration,
    ) -> Result<String, TranslationError> {
        let node = self.wait_for_file_input(timeout).await?;
        let path = image_path.to_string_lossy().to_string();

        self.cdp.clear_events();
        self.cdp
            .call(
                "DOM.setFileInputFiles",
                json!({ "files": [path], "nodeId": node }),
            )
            .await?;

        let deadline = Instant::now() + timeout;
        let mut request_id: Option<String> = None;

        loop {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                return Err(TranslationError::Timeout(
                    timeout,
                    "the WqWDPb response".into(),
                ));
            }

            let event = tokio::time::timeout(remaining, self.cdp.next_event())
                .await
                .map_err(|_| TranslationError::Timeout(timeout, "the WqWDPb response".into()))??;

            let method = event.get("method").and_then(Value::as_str).unwrap_or("");
            let params = event.get("params").cloned().unwrap_or(Value::Null);

            match method {
                "Network.requestWillBeSent" => {
                    let url = params
                        .get("request")
                        .and_then(|r| r.get("url"))
                        .and_then(Value::as_str)
                        .unwrap_or("");
                    if url.contains("rpcids=WqWDPb") {
                        request_id = params
                            .get("requestId")
                            .and_then(Value::as_str)
                            .map(str::to_owned);
                    }
                }
                "Network.loadingFinished" => {
                    let id = params.get("requestId").and_then(Value::as_str);
                    if let (Some(expected), Some(id)) = (request_id.as_deref(), id) {
                        if expected == id {
                            return self.response_body(id).await;
                        }
                    }
                }
                "Network.loadingFailed" => {
                    let id = params.get("requestId").and_then(Value::as_str);
                    if let (Some(expected), Some(id)) = (request_id.as_deref(), id) {
                        if expected == id {
                            let error = params
                                .get("errorText")
                                .and_then(Value::as_str)
                                .unwrap_or("unknown network error");
                            return Err(TranslationError::browser(format!(
                                "the page's WqWDPb request failed: {error}"
                            )));
                        }
                    }
                }
                _ => {}
            }
        }
    }

    async fn response_body(&mut self, request_id: &str) -> Result<String, TranslationError> {
        let result = self
            .cdp
            .call(
                "Network.getResponseBody",
                json!({ "requestId": request_id }),
            )
            .await?;

        let encoded = result
            .get("base64Encoded")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let body = result
            .get("body")
            .and_then(Value::as_str)
            .ok_or_else(|| TranslationError::browser("CDP returned no response body"))?;

        if encoded {
            let bytes = STANDARD
                .decode(body)
                .map_err(|e| TranslationError::browser(format!("response body base64: {e}")))?;
            String::from_utf8(bytes)
                .map_err(|e| TranslationError::browser(format!("response body UTF-8: {e}")))
        } else {
            Ok(body.to_string())
        }
    }

    /// Whether the tab is currently signed in (informational only; not required).
    pub async fn is_signed_in(&mut self) -> bool {
        let expression = "Boolean(document.body && document.body.innerText.includes('Sign out'))";
        match self
            .cdp
            .call(
                "Runtime.evaluate",
                json!({ "expression": expression, "returnByValue": true }),
            )
            .await
        {
            Ok(value) => value
                .get("result")
                .and_then(|r| r.get("value"))
                .and_then(Value::as_bool)
                .unwrap_or(false),
            Err(_) => false,
        }
    }

    /// Close the browser only if this process started it and the caller did not opt out.
    pub async fn close(mut self) {
        if self.launched_here && !self.keep_open {
            let _ = self.cdp.call("Browser.close", json!({})).await;
            if let Some(mut child) = self.child.take() {
                let _ = child.start_kill();
                let _ = child.wait().await;
            }
        }
    }
}

fn launch_chrome(
    chrome: &Path,
    config: &BrowserConfig,
    url: &reqwest::Url,
) -> Result<Child, TranslationError> {
    let mut command = Command::new(chrome);
    command
        .arg(format!("--remote-debugging-port={}", config.port))
        .arg(format!(
            "--user-data-dir={}",
            config.profile_dir.display()
        ))
        .arg("--no-first-run")
        .arg("--no-default-browser-check")
        .arg("--window-size=1280,1000")
        .arg(url.as_str())
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    command.spawn().map_err(|e| {
        TranslationError::BrowserLaunch(format!(
            "failed to launch {}: {e}. If this profile is already open, close that \
             Chrome window or pass a different --port.",
            chrome.display()
        ))
    })
}

async fn wait_for_devtools(port: u16, limit: Duration) -> Result<(), TranslationError> {
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(2))
        .build()
        .map_err(|e| TranslationError::transport(e.to_string()))?;
    let endpoint = format!("http://127.0.0.1:{port}/json/version");
    let deadline = Instant::now() + limit;

    loop {
        let reachable = client
            .get(&endpoint)
            .send()
            .await
            .map(|response| response.status().is_success())
            .unwrap_or(false);
        if reachable {
            return Ok(());
        }
        if Instant::now() >= deadline {
            return Err(TranslationError::BrowserLaunch(format!(
                "Chrome did not expose the DevTools endpoint on port {port} within {:?}. \
                 If a Chrome window is already using this dedicated profile, close it first, \
                 or choose another --port.",
                limit
            )));
        }
        tokio::time::sleep(Duration::from_millis(250)).await;
    }
}

/// Minimal DevTools Protocol client.
pub struct Cdp {
    ws: Ws,
    next_id: u64,
    events: VecDeque<Value>,
}

impl Cdp {
    pub async fn connect(port: u16) -> Result<Self, TranslationError> {
        let ws_url = page_websocket_url(port).await?;
        let (ws, _) = connect_async(ws_url.as_str())
            .await
            .map_err(|e| TranslationError::WebSocket(e.to_string()))?;
        Ok(Self {
            ws,
            next_id: 1,
            events: VecDeque::new(),
        })
    }

    pub async fn call(&mut self, method: &str, params: Value) -> Result<Value, TranslationError> {
        let id = self.next_id;
        self.next_id += 1;
        let message = json!({ "id": id, "method": method, "params": params });
        self.ws
            .send(Message::text(message.to_string()))
            .await
            .map_err(|e| TranslationError::WebSocket(e.to_string()))?;

        loop {
            let message = self.read_message().await?;
            if message.get("id").and_then(Value::as_u64) == Some(id) {
                if let Some(error) = message.get("error") {
                    return Err(TranslationError::browser(format!(
                        "CDP {method} failed: {error}"
                    )));
                }
                return Ok(message.get("result").cloned().unwrap_or(Value::Null));
            }
            if message.get("method").is_some() {
                self.events.push_back(message);
            }
        }
    }

    pub async fn next_event(&mut self) -> Result<Value, TranslationError> {
        if let Some(event) = self.events.pop_front() {
            return Ok(event);
        }
        loop {
            let message = self.read_message().await?;
            if message.get("method").is_some() {
                return Ok(message);
            }
        }
    }

    pub fn clear_events(&mut self) {
        self.events.clear();
    }

    async fn read_message(&mut self) -> Result<Value, TranslationError> {
        loop {
            let frame = self
                .ws
                .next()
                .await
                .ok_or_else(|| TranslationError::WebSocket("DevTools socket closed".into()))?
                .map_err(|e| TranslationError::WebSocket(e.to_string()))?;

            match frame {
                Message::Text(text) => {
                    return serde_json::from_str(text.as_str())
                        .map_err(|e| TranslationError::WebSocket(format!("CDP JSON: {e}")));
                }
                Message::Binary(bytes) => {
                    return serde_json::from_slice(&bytes)
                        .map_err(|e| TranslationError::WebSocket(format!("CDP JSON: {e}")));
                }
                Message::Ping(payload) => {
                    let _ = self.ws.send(Message::Pong(payload)).await;
                }
                Message::Pong(_) | Message::Frame(_) => {}
                Message::Close(_) => {
                    return Err(TranslationError::WebSocket(
                        "DevTools socket closed by Chrome".into(),
                    ));
                }
            }
        }
    }
}

async fn page_websocket_url(port: u16) -> Result<String, TranslationError> {
    let client = reqwest::Client::builder()
        .timeout(Duration::from_secs(5))
        .build()
        .map_err(|e| TranslationError::transport(e.to_string()))?;
    let targets: Vec<Value> = client
        .get(format!("http://127.0.0.1:{port}/json/list"))
        .send()
        .await
        .map_err(|e| TranslationError::transport(e.to_string()))?
        .error_for_status()
        .map_err(|e| TranslationError::transport(e.to_string()))?
        .json()
        .await
        .map_err(|e| TranslationError::transport(e.to_string()))?;

    targets
        .iter()
        .find(|target| {
            target.get("type").and_then(Value::as_str) == Some("page")
                && target
                    .get("url")
                    .and_then(Value::as_str)
                    .map(|url| url.contains("translate.google.com"))
                    .unwrap_or(false)
        })
        .or_else(|| {
            targets
                .iter()
                .find(|target| target.get("type").and_then(Value::as_str) == Some("page"))
        })
        .and_then(|target| target.get("webSocketDebuggerUrl"))
        .and_then(Value::as_str)
        .map(str::to_owned)
        .ok_or_else(|| {
            TranslationError::browser(
                "Chrome is running but exposes no page target. Close the dedicated profile \
                 window and retry.",
            )
        })
}
