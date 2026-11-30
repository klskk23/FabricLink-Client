//! Minimal Tauri shell for the M0 spike. The unprivileged UI process talks to
//! the privileged Go service over the local IPC endpoint.
//!
//! `fabriclink-spike-ui --spike-cmd whoami|status|disconnect`
//! `fabriclink-spike-ui --spike-cmd connect <profile> <creds>` (headless, for CI)

use std::io::{BufRead, BufReader, Write};

#[cfg(windows)]
const ENDPOINT: &str = r"\\.\pipe\fabriclink-service";

#[cfg(windows)]
fn request(body: &serde_json::Value) -> Result<String, String> {
    let mut pipe = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(ENDPOINT)
        .map_err(|e| format!("open {ENDPOINT}: {e}"))?;
    let mut line = serde_json::to_vec(body).map_err(|e| e.to_string())?;
    line.push(b'\n');
    pipe.write_all(&line).map_err(|e| format!("write: {e}"))?;
    let mut resp = String::new();
    BufReader::new(pipe).read_line(&mut resp).map_err(|e| format!("read: {e}"))?;
    Ok(resp)
}

#[cfg(not(windows))]
fn request(body: &serde_json::Value) -> Result<String, String> {
    let mut sock = std::os::unix::net::UnixStream::connect("/var/run/fabriclink-service.sock")
        .map_err(|e| format!("connect: {e}"))?;
    let mut line = serde_json::to_vec(body).map_err(|e| e.to_string())?;
    line.push(b'\n');
    sock.write_all(&line).map_err(|e| format!("write: {e}"))?;
    let mut resp = String::new();
    BufReader::new(sock).read_line(&mut resp).map_err(|e| format!("read: {e}"))?;
    Ok(resp)
}

#[tauri::command]
fn service_request(cmd: String) -> Result<String, String> {
    request(&serde_json::json!({ "cmd": cmd }))
}

fn headless(args: &[String]) -> i32 {
    let cmd = args.get(0).cloned().unwrap_or_default();
    let mut body = serde_json::json!({ "cmd": cmd });
    if cmd == "connect" {
        let (Some(p), Some(c)) = (args.get(1), args.get(2)) else {
            eprintln!("connect needs <profile> <creds>");
            return 2;
        };
        let profile = std::fs::read_to_string(p).unwrap_or_default();
        let creds = std::fs::read_to_string(c).unwrap_or_default().replace('\r', "");
        let mut it = creds.lines();
        body["profile"] = profile.into();
        body["username"] = it.next().unwrap_or_default().into();
        body["password"] = it.next().unwrap_or_default().into();
    }
    match request(&body) {
        Ok(resp) => {
            print!("{resp}");
            let ok = serde_json::from_str::<serde_json::Value>(&resp)
                .ok()
                .and_then(|v| v["ok"].as_bool())
                .unwrap_or(false);
            if ok { 0 } else { 3 }
        }
        Err(e) => {
            println!("{}", serde_json::json!({ "ok": false, "error": e }));
            4
        }
    }
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if let Some(i) = args.iter().position(|a| a == "--spike-cmd") {
        std::process::exit(headless(&args[i + 1..]));
    }
    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![service_request])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
