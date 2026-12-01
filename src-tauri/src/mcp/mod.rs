//! AI assistants (MCP, the Model Context Protocol). Desktop only, off unless
//! the user switches it on (Settings › System, `Settings::ai_access`).
//!
//! - An AI app starts `tern --mcp` ([`bridge`]), which connects to the running
//!   Tern over loopback TCP. Tern listens on `127.0.0.1:<random port>` only
//!   while AI access is on and writes port + a random secret to
//!   `<app data>/mcp-endpoint.json` (owner-only on Unix); a connection must
//!   start with that secret. Anything else running as the user could read
//!   Tern's database just as well, so this keeps out other users and other
//!   machines, not the user's own programs.
//! - The first time an app (by its `clientInfo`) connects, the main window asks
//!   the user; allowed apps are kept in setting `ai_clients` (removable).
//! - [`tools`] holds what they may do: read mail, agenda and contacts, and save
//!   drafts when `ai_drafts` is on. Never send, move or delete.
//! - Every call is logged in memory (tool + a short line, never contents),
//!   shown in Settings.

#[cfg(not(target_os = "android"))]
mod bridge;
mod protocol;
mod tools;

use std::collections::{HashMap, VecDeque};
use std::sync::Mutex;
use std::time::Duration;

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use tauri::{AppHandle, Emitter, Manager, Runtime};
use tern_sync::with_db;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::oneshot;

use crate::accounts::AccountService;
use crate::error::{CommandError, ErrorKind};

#[cfg(not(target_os = "android"))]
pub use bridge::run as bridge;

/// The argument that makes `tern` the bridge instead of the app.
pub const MCP_ARG: &str = "--mcp";
const ENDPOINT_FILE: &str = "mcp-endpoint.json";
const CLIENTS_KEY: &str = "ai_clients";
/// A line longer than this (bytes) ends the connection.
const MAX_LINE: usize = 1 << 20;
const LOG_SIZE: usize = 200;

#[derive(Debug, Serialize, Deserialize)]
struct Endpoint {
    port: u16,
    token: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LogEntry {
    /// Unix seconds.
    at: i64,
    client: String,
    tool: String,
    detail: String,
    ok: bool,
}

#[derive(Default)]
struct Inner {
    /// The listener and every connection, aborted when switched off.
    tasks: Vec<tauri::async_runtime::JoinHandle<()>>,
    running: bool,
    log: VecDeque<LogEntry>,
    asks: HashMap<u64, (String, oneshot::Sender<bool>)>,
    next_ask: u64,
    connected: Vec<String>,
}

#[derive(Default)]
pub struct Mcp(Mutex<Inner>);

impl Mcp {
    fn lock(&self) -> std::sync::MutexGuard<'_, Inner> {
        self.0.lock().unwrap_or_else(|e| e.into_inner())
    }
}

fn now() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or_default()
}

fn endpoint_path<R: Runtime>(app: &AppHandle<R>) -> Option<std::path::PathBuf> {
    Some(app.path().app_data_dir().ok()?.join(ENDPOINT_FILE))
}

fn random_token() -> Result<String, CommandError> {
    use ring::rand::SecureRandom;
    let mut bytes = [0u8; 32];
    ring::rand::SystemRandom::new()
        .fill(&mut bytes)
        .map_err(|_| CommandError::new(ErrorKind::Internal, "no random numbers"))?;
    Ok(bytes.iter().map(|b| format!("{b:02x}")).collect())
}

/// Write the endpoint file so only this user can read it.
fn write_endpoint(path: &std::path::Path, ep: &Endpoint) -> std::io::Result<()> {
    use std::io::Write;
    let tmp = path.with_extension("tmp");
    let _ = std::fs::remove_file(&tmp);
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut f = options.open(&tmp)?;
    f.write_all(serde_json::to_string(ep).unwrap_or_default().as_bytes())?;
    f.sync_all()?;
    drop(f);
    std::fs::rename(&tmp, path)
}

/// Start or stop listening to match the settings. Desktop only.
pub fn apply<R: Runtime>(app: &AppHandle<R>, settings: &tern_core::Settings) {
    if cfg!(mobile) {
        return;
    }
    let state = app.state::<Mcp>();
    let running = state.lock().running;
    if settings.ai_access && !running {
        if let Err(e) = start(app) {
            eprintln!("AI access couldn't start: {}", e.message);
        }
    } else if !settings.ai_access && running {
        stop(app);
    }
}

/// Tern quits: stop listening and remove the endpoint file.
pub fn shutdown<R: Runtime>(app: &AppHandle<R>) {
    if app.try_state::<Mcp>().is_some() {
        stop(app);
    }
}

fn stop<R: Runtime>(app: &AppHandle<R>) {
    let state = app.state::<Mcp>();
    let mut inner = state.lock();
    for t in inner.tasks.drain(..) {
        t.abort();
    }
    inner.running = false;
    inner.connected.clear();
    for (_, (_, ask)) in inner.asks.drain() {
        let _ = ask.send(false);
    }
    drop(inner);
    if let Some(p) = endpoint_path(app) {
        let _ = std::fs::remove_file(p);
    }
}

fn start<R: Runtime>(app: &AppHandle<R>) -> Result<(), CommandError> {
    let path = endpoint_path(app)
        .ok_or_else(|| CommandError::new(ErrorKind::Internal, "no data folder"))?;
    let std_listener = std::net::TcpListener::bind(("127.0.0.1", 0))
        .and_then(|l| l.set_nonblocking(true).map(|_| l))
        .map_err(|e| CommandError::new(ErrorKind::Internal, format!("can't listen: {e}")))?;
    let port = std_listener
        .local_addr()
        .map_err(|e| CommandError::new(ErrorKind::Internal, e.to_string()))?
        .port();
    let token = random_token()?;
    write_endpoint(
        &path,
        &Endpoint {
            port,
            token: token.clone(),
        },
    )
    .map_err(|e| CommandError::new(ErrorKind::Internal, format!("endpoint file: {e}")))?;
    let app2 = app.clone();
    let task = tauri::async_runtime::spawn(async move {
        let Ok(listener) = TcpListener::from_std(std_listener) else {
            return;
        };
        loop {
            let Ok((stream, peer)) = listener.accept().await else {
                continue;
            };
            if !peer.ip().is_loopback() {
                continue;
            }
            let (app3, token) = (app2.clone(), token.clone());
            let conn = tauri::async_runtime::spawn(async move {
                serve(app3, stream, token).await;
            });
            let state = app2.state::<Mcp>();
            let mut inner = state.lock();
            inner.tasks.retain(|t| !t.inner().is_finished());
            inner.tasks.push(conn);
        }
    });
    let state = app.state::<Mcp>();
    let mut inner = state.lock();
    inner.tasks.push(task);
    inner.running = true;
    Ok(())
}

fn same(a: &[u8], b: &[u8]) -> bool {
    a.len() == b.len() && a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

async fn read_line(reader: &mut BufReader<tokio::net::tcp::OwnedReadHalf>) -> Option<String> {
    let mut buf = Vec::new();
    loop {
        let chunk = reader.fill_buf().await.ok()?;
        if chunk.is_empty() {
            return (!buf.is_empty()).then(|| String::from_utf8_lossy(&buf).into_owned());
        }
        if let Some(i) = chunk.iter().position(|b| *b == b'\n') {
            buf.extend_from_slice(&chunk[..i]);
            reader.consume(i + 1);
            return Some(String::from_utf8_lossy(&buf).into_owned());
        }
        let n = chunk.len();
        buf.extend_from_slice(chunk);
        reader.consume(n);
        if buf.len() > MAX_LINE {
            return None;
        }
    }
}

async fn serve<R: Runtime>(app: AppHandle<R>, stream: TcpStream, token: String) {
    let (read, mut write) = stream.into_split();
    let mut reader = BufReader::new(read);
    // The bridge proves it read the endpoint file.
    let hello = tokio::time::timeout(Duration::from_secs(5), read_line(&mut reader)).await;
    let ok = hello.ok().flatten().is_some_and(|line| {
        serde_json::from_str::<Value>(&line).is_ok_and(|v| {
            v["tern"] == "mcp"
                && same(
                    v["token"].as_str().unwrap_or("").as_bytes(),
                    token.as_bytes(),
                )
        })
    });
    if !ok {
        return;
    }
    let mut client: Option<String> = None;
    while let Some(line) = read_line(&mut reader).await {
        if line.trim().is_empty() {
            continue;
        }
        let answer = match protocol::parse(&line) {
            protocol::Incoming::Request { id, method, params } => {
                Some(request(&app, &mut client, id, &method, &params).await)
            }
            protocol::Incoming::Invalid(e) => Some(e),
            _ => None,
        };
        if let Some(a) = answer {
            let mut text = a.to_string();
            text.push('\n');
            if write.write_all(text.as_bytes()).await.is_err() {
                break;
            }
        }
    }
    if let Some(name) = client {
        let state = app.state::<Mcp>();
        let mut inner = state.lock();
        if let Some(i) = inner.connected.iter().position(|c| *c == name) {
            inner.connected.remove(i);
        }
    }
    let _ = app.emit_to("main", "tern-ai", json!({"kind": "status"}));
}

async fn request<R: Runtime>(
    app: &AppHandle<R>,
    client: &mut Option<String>,
    id: Value,
    method: &str,
    params: &Value,
) -> Value {
    use protocol::{INVALID_PARAMS, INVALID_REQUEST, METHOD_NOT_FOUND, error, result};
    match method {
        "initialize" => {
            let name = protocol::client_name(params);
            if !allowed_client(app, &name).await && !ask(app, &name).await {
                return error(
                    id,
                    INVALID_REQUEST,
                    "The user didn't allow this app in Tern.",
                );
            }
            app.state::<Mcp>().lock().connected.push(name.clone());
            let _ = app.emit_to("main", "tern-ai", json!({"kind": "status"}));
            *client = Some(name);
            result(
                id,
                protocol::initialize_result(params, &app.package_info().version.to_string()),
            )
        }
        "ping" => result(id, json!({})),
        _ if client.is_none() => error(id, INVALID_REQUEST, "initialize first"),
        "tools/list" => {
            let drafts = settings(app).await.is_some_and(|s| s.ai_drafts);
            result(id, tools::list(drafts))
        }
        "tools/call" => {
            let Some(tool) = params["name"].as_str() else {
                return error(id, INVALID_PARAMS, "name is required");
            };
            let args = params.get("arguments").cloned().unwrap_or(json!({}));
            let name = client.clone().unwrap_or_default();
            let outcome = if settings(app).await.is_some_and(|s| s.ai_access) {
                tools::call(app, &name, tool, &args).await
            } else {
                Err("AI access to Tern is switched off.".into())
            };
            log(
                app,
                &name,
                tool,
                tools::summary(tool, &args),
                outcome.is_ok(),
            );
            result(
                id,
                match outcome {
                    Ok(data) => protocol::tool_ok(data),
                    Err(message) => protocol::tool_failed(&message),
                },
            )
        }
        "resources/list" => result(id, json!({"resources": []})),
        "prompts/list" => result(id, json!({"prompts": []})),
        _ => error(id, METHOD_NOT_FOUND, "method not found"),
    }
}

async fn settings<R: Runtime>(app: &AppHandle<R>) -> Option<tern_core::Settings> {
    crate::settings::get(&app.state::<AccountService>())
        .await
        .ok()
}

fn log<R: Runtime>(app: &AppHandle<R>, client: &str, tool: &str, detail: String, ok: bool) {
    let state = app.state::<Mcp>();
    let mut inner = state.lock();
    inner.log.push_front(LogEntry {
        at: now(),
        client: client.to_owned(),
        tool: tool.to_owned(),
        detail,
        ok,
    });
    inner.log.truncate(LOG_SIZE);
    drop(inner);
    let _ = app.emit_to("main", "tern-ai", json!({"kind": "status"}));
}

async fn clients<R: Runtime>(app: &AppHandle<R>) -> Vec<String> {
    let svc = app.state::<AccountService>();
    with_db(svc.db(), |s| s.raw_setting(CLIENTS_KEY))
        .await
        .ok()
        .flatten()
        .and_then(|v| serde_json::from_str(&v).ok())
        .unwrap_or_default()
}

async fn save_clients<R: Runtime>(app: &AppHandle<R>, list: Vec<String>) {
    let svc = app.state::<AccountService>();
    let value = serde_json::to_string(&list).unwrap_or_default();
    let _ = with_db(svc.db(), move |s| s.put_raw_setting(CLIENTS_KEY, &value)).await;
}

async fn allowed_client<R: Runtime>(app: &AppHandle<R>, name: &str) -> bool {
    clients(app).await.iter().any(|c| c == name)
}

/// Ask the user in the main window (shown and focused); no answer in two
/// minutes = no.
async fn ask<R: Runtime>(app: &AppHandle<R>, name: &str) -> bool {
    let (tx, rx) = oneshot::channel();
    let id = {
        let state = app.state::<Mcp>();
        let mut inner = state.lock();
        inner.next_ask += 1;
        let id = inner.next_ask;
        inner.asks.insert(id, (name.to_owned(), tx));
        id
    };
    #[cfg(desktop)]
    if let Some(main) = app.get_webview_window("main") {
        let _ = main.show();
        let _ = main.unminimize();
        let _ = main.set_focus();
    }
    let _ = app.emit_to(
        "main",
        "tern-ai",
        json!({"kind": "ask", "id": id, "client": name}),
    );
    let allowed = tokio::time::timeout(Duration::from_secs(120), rx)
        .await
        .ok()
        .and_then(Result::ok)
        .unwrap_or(false);
    app.state::<Mcp>().lock().asks.remove(&id);
    let _ = app.emit_to("main", "tern-ai", json!({"kind": "asked", "id": id}));
    if allowed {
        let mut list = clients(app).await;
        if !list.iter().any(|c| c == name) {
            list.push(name.to_owned());
            save_clients(app, list).await;
        }
    }
    allowed
}

/// The user's answer to "<app> wants to use Tern".
pub fn answer<R: Runtime>(app: &AppHandle<R>, id: u64, allow: bool) {
    if let Some((_, tx)) = app.state::<Mcp>().lock().asks.remove(&id) {
        let _ = tx.send(allow);
    }
}

pub async fn forget_client<R: Runtime>(app: &AppHandle<R>, name: &str) {
    let mut list = clients(app).await;
    list.retain(|c| c != name);
    save_clients(app, list).await;
}

/// How an AI app starts the bridge: this program with `--mcp` (the AppImage
/// file rather than its temporary mount; Flatpak through `flatpak run`).
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Launch {
    command: String,
    args: Vec<String>,
}

fn launch() -> Launch {
    if let Ok(id) = std::env::var("FLATPAK_ID") {
        return Launch {
            command: "flatpak".into(),
            args: vec!["run".into(), "--command=tern".into(), id, MCP_ARG.into()],
        };
    }
    let exe = std::env::var("APPIMAGE")
        .ok()
        .filter(|p| !p.is_empty())
        .or_else(|| {
            std::env::current_exe()
                .ok()
                .map(|p| p.to_string_lossy().into_owned())
        })
        .unwrap_or_else(|| "tern".into());
    Launch {
        command: exe,
        args: vec![MCP_ARG.into()],
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    running: bool,
    /// Apps the user allowed.
    clients: Vec<String>,
    /// Apps connected now.
    connected: Vec<String>,
    log: Vec<LogEntry>,
    launch: Launch,
    /// Questions waiting for an answer (id, app).
    asking: Vec<(u64, String)>,
}

pub async fn status<R: Runtime>(app: &AppHandle<R>) -> Status {
    let clients = clients(app).await;
    let state = app.state::<Mcp>();
    let inner = state.lock();
    Status {
        running: inner.running,
        clients,
        connected: inner.connected.clone(),
        log: inner.log.iter().cloned().collect(),
        launch: launch(),
        asking: inner
            .asks
            .iter()
            .map(|(id, (name, _))| (*id, name.clone()))
            .collect(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn secrets_compare_in_full() {
        assert!(same(b"abc", b"abc"));
        assert!(!same(b"abc", b"abd"));
        assert!(!same(b"abc", b"ab"));
    }

    #[cfg(unix)]
    #[test]
    fn the_endpoint_file_is_private() {
        use std::os::unix::fs::PermissionsExt;
        let dir = std::env::temp_dir().join(format!("tern-mcp-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let path = dir.join(ENDPOINT_FILE);
        write_endpoint(
            &path,
            &Endpoint {
                port: 1,
                token: "x".into(),
            },
        )
        .unwrap();
        let mode = std::fs::metadata(&path).unwrap().permissions().mode();
        assert_eq!(mode & 0o777, 0o600);
        let _ = std::fs::remove_dir_all(dir);
    }
}
