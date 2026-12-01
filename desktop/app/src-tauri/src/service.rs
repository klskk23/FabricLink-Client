//! Client of the FabricLink background service (desktop/service, IPC v1):
//! newline-delimited JSON over a named pipe (Windows) or Unix socket.
//!
//! One persistent connection subscribes to status, log and diagnostics
//! events; requests share it and are matched by id. When the service is
//! unavailable the client retries every two seconds.

use std::collections::HashMap;
use std::sync::Arc;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::Duration;

use serde::Deserialize;
use serde_json::{Value, json};
use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncWrite, AsyncWriteExt, BufReader};
use tokio::sync::{Mutex, mpsc, oneshot};

use crate::error::{AppError, Result};

pub const PROTOCOL: i64 = 1;

#[derive(Debug, Deserialize)]
struct Message {
    #[serde(default)]
    id: i64,
    result: Option<Value>,
    error: Option<WireError>,
    event: Option<String>,
    data: Option<Value>,
}

#[derive(Debug, Deserialize)]
struct WireError {
    code: String,
    message: String,
    details: Option<Value>,
}

impl From<WireError> for AppError {
    fn from(e: WireError) -> Self {
        AppError { code: e.code, message: e.message, retry_after: None, details: e.details }
    }
}

/// What the client reports to the app.
pub enum Notice {
    /// The connection to the service is up (true) or down (false, with reason).
    Available(bool, Option<AppError>),
    /// A pushed event: "status", "log" or "diag".
    Event(String, Value),
}

type Pending = HashMap<i64, oneshot::Sender<std::result::Result<Value, AppError>>>;

pub struct ServiceClient {
    tx: Mutex<Option<mpsc::UnboundedSender<String>>>,
    pending: Mutex<Pending>,
    seq: AtomicI64,
}

trait Stream: AsyncRead + AsyncWrite + Send + Unpin {}
impl<T: AsyncRead + AsyncWrite + Send + Unpin> Stream for T {}

#[cfg(unix)]
async fn dial() -> std::io::Result<Box<dyn Stream>> {
    let path = std::env::var("FABRICLINK_SOCKET").unwrap_or_else(|_| "/var/run/fabriclink-service.sock".into());
    Ok(Box::new(tokio::net::UnixStream::connect(path).await?))
}

#[cfg(windows)]
async fn dial() -> std::io::Result<Box<dyn Stream>> {
    use tokio::net::windows::named_pipe::ClientOptions;
    const PIPE: &str = r"\\.\pipe\fabriclink-service";
    const ERROR_PIPE_BUSY: i32 = 231;
    for _ in 0..20 {
        // SECURITY_IDENTIFICATION: the service reads our token to identify us.
        const SECURITY_IDENTIFICATION: u32 = 0x0001_0000;
        match ClientOptions::new().security_qos_flags(SECURITY_IDENTIFICATION).open(PIPE) {
            Ok(c) => return Ok(Box::new(c)),
            Err(e) if e.raw_os_error() == Some(ERROR_PIPE_BUSY) => tokio::time::sleep(Duration::from_millis(50)).await,
            Err(e) => return Err(e),
        }
    }
    Err(std::io::Error::other("service pipe busy"))
}

impl ServiceClient {
    pub fn new() -> Arc<ServiceClient> {
        Arc::new(ServiceClient { tx: Mutex::new(None), pending: Mutex::new(HashMap::new()), seq: AtomicI64::new(0) })
    }

    /// Starts the connection loop; `notify` receives availability and events.
    /// Call once the app state that `notify` uses is in place.
    pub fn start(self: &Arc<Self>, notify: impl Fn(Notice) + Send + Sync + 'static) {
        let me = self.clone();
        let notify = Arc::new(notify);
        tauri::async_runtime::spawn(async move {
            // The app deduplicates repeated "unavailable" notices.
            loop {
                let reason = match dial().await {
                    Ok(stream) => me.serve(stream, notify.clone()).await,
                    Err(e) => AppError::new("service_unavailable", e.to_string()),
                };
                notify(Notice::Available(false, Some(reason)));
                tokio::time::sleep(Duration::from_secs(2)).await;
            }
        });
    }

    /// Runs one connection until it ends; returns why it ended.
    async fn serve(self: &Arc<Self>, stream: Box<dyn Stream>, notify: Arc<impl Fn(Notice) + Send + Sync + 'static>) -> AppError {
        let (r, mut w) = tokio::io::split(stream);
        let (tx, mut rx) = mpsc::unbounded_channel::<String>();
        let writer = tauri::async_runtime::spawn(async move {
            while let Some(line) = rx.recv().await {
                if w.write_all(line.as_bytes()).await.is_err() || w.write_all(b"\n").await.is_err() {
                    break;
                }
            }
        });
        *self.tx.lock().await = Some(tx);

        // Subscribe and check the protocol before announcing availability.
        let me = self.clone();
        let n = notify.clone();
        tauri::async_runtime::spawn(async move {
            match me.call("hello", Value::Null).await {
                Ok(h) if h.get("protocol").and_then(Value::as_i64) == Some(PROTOCOL) => {
                    if me.call("subscribe", json!({"logs": true, "diag": true})).await.is_ok() {
                        n(Notice::Available(true, None));
                    }
                }
                Ok(_) => n(Notice::Available(false, Some(AppError::new("service_version", "the service speaks another protocol version; reinstall FabricLink")))),
                Err(_) => {}
            }
        });

        let mut lines = BufReader::new(r).lines();
        let mut reason = AppError::new("service_unavailable", "connection to the service closed");
        while let Ok(Some(line)) = lines.next_line().await {
            let Ok(m) = serde_json::from_str::<Message>(&line) else { continue };
            if let Some(ev) = m.event {
                notify(Notice::Event(ev, m.data.unwrap_or(Value::Null)));
                continue;
            }
            if m.id == 0 {
                // Rejected before any request matched (e.g. not the console user).
                if let Some(e) = m.error {
                    reason = e.into();
                }
                continue;
            }
            if let Some(tx) = self.pending.lock().await.remove(&m.id) {
                let _ = tx.send(match m.error {
                    Some(e) => Err(e.into()),
                    None => Ok(m.result.unwrap_or(Value::Null)),
                });
            }
        }
        *self.tx.lock().await = None;
        writer.abort();
        for (_, tx) in self.pending.lock().await.drain() {
            let _ = tx.send(Err(reason.clone()));
        }
        reason
    }

    /// Calls a service method.
    pub async fn call(&self, method: &str, params: Value) -> Result<Value> {
        let id = self.seq.fetch_add(1, Ordering::Relaxed) + 1;
        let mut req = json!({"id": id, "method": method});
        if !params.is_null() {
            req["params"] = params;
        }
        let (tx, rx) = oneshot::channel();
        self.pending.lock().await.insert(id, tx);
        let sent = match &*self.tx.lock().await {
            Some(w) => w.send(req.to_string()).is_ok(),
            None => false,
        };
        if !sent {
            self.pending.lock().await.remove(&id);
            return Err(AppError::new("service_unavailable", "the FabricLink service is not running"));
        }
        match tokio::time::timeout(Duration::from_secs(90), rx).await {
            Ok(Ok(r)) => r,
            Ok(Err(_)) => Err(AppError::new("service_unavailable", "connection to the service closed")),
            Err(_) => {
                self.pending.lock().await.remove(&id);
                Err(AppError::new("service_timeout", format!("{method} timed out")))
            }
        }
    }
}
