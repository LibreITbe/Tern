//! `tern --mcp`: what an AI app (Claude Desktop, Copilot in VS Code, …) starts
//! to talk to Tern. It finds the running Tern through the endpoint file in
//! Tern's data folder (port + secret, readable by this user only), proves it
//! knows the secret, then passes MCP lines between its stdin/stdout and Tern.
//! It never opens the database or the keyring itself. When Tern isn't running
//! (or AI access is off) it answers every request with an explanation.

use std::io::{BufRead, BufReader, Write};
use std::net::TcpStream;
use std::path::PathBuf;
use std::time::Duration;

use serde_json::{Value, json};

use super::protocol::{self, Incoming};
use super::{ENDPOINT_FILE, Endpoint};

const NOT_RUNNING: &str = "Tern isn't running, or AI access is off. Open Tern and \
switch on Settings › System › AI assistants.";

/// Tern's data folder, the way Tauri computes it (`<data dir>/dev.tern.app`).
fn data_dir() -> Option<PathBuf> {
    let base = if cfg!(windows) {
        std::env::var_os("APPDATA").map(PathBuf::from)
    } else if cfg!(target_os = "macos") {
        std::env::var_os("HOME").map(|h| PathBuf::from(h).join("Library/Application Support"))
    } else {
        std::env::var_os("XDG_DATA_HOME")
            .map(PathBuf::from)
            .filter(|p| p.is_absolute())
            .or_else(|| std::env::var_os("HOME").map(|h| PathBuf::from(h).join(".local/share")))
    }?;
    Some(base.join("dev.tern.app"))
}

fn connect() -> Option<TcpStream> {
    let text = std::fs::read_to_string(data_dir()?.join(ENDPOINT_FILE)).ok()?;
    let ep: Endpoint = serde_json::from_str(&text).ok()?;
    let addr = std::net::SocketAddr::from(([127, 0, 0, 1], ep.port));
    let mut stream = TcpStream::connect_timeout(&addr, Duration::from_secs(3)).ok()?;
    let hello = json!({"tern": "mcp", "token": ep.token});
    writeln!(stream, "{hello}").ok()?;
    Some(stream)
}

pub fn run() -> ! {
    let code = match connect() {
        Some(stream) => relay(stream),
        None => {
            explain();
            0
        }
    };
    std::process::exit(code)
}

/// stdin → Tern, Tern → stdout, until either side closes.
fn relay(stream: TcpStream) -> i32 {
    let Ok(reader) = stream.try_clone() else {
        return 1;
    };
    let from_tern = std::thread::spawn(move || {
        let mut out = std::io::stdout().lock();
        for line in BufReader::new(reader).lines() {
            let Ok(line) = line else { break };
            if writeln!(out, "{line}").and_then(|_| out.flush()).is_err() {
                break;
            }
        }
    });
    let mut to_tern = stream;
    for line in std::io::stdin().lock().lines() {
        let Ok(line) = line else { break };
        if line.trim().is_empty() {
            continue;
        }
        if writeln!(to_tern, "{line}").is_err() {
            break;
        }
    }
    let _ = to_tern.shutdown(std::net::Shutdown::Write);
    let _ = from_tern.join();
    0
}

/// No Tern to talk to: say so to every request until the app gives up.
fn explain() {
    let mut out = std::io::stdout().lock();
    for line in std::io::stdin().lock().lines() {
        let Ok(line) = line else { break };
        let answer: Value = match protocol::parse(&line) {
            Incoming::Request { id, .. } => {
                protocol::error(id, protocol::INVALID_REQUEST, NOT_RUNNING)
            }
            Incoming::Invalid(e) => e,
            _ => continue,
        };
        if writeln!(out, "{answer}").and_then(|_| out.flush()).is_err() {
            break;
        }
    }
}
