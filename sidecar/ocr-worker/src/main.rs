#![cfg_attr(windows, windows_subsystem = "windows")]

use gamanga_ai_core::upscale::mark_upscale_task_cancelled;
use gamanga_ai_core::worker::{handle_json_command_locked, inspect_model, WorkerState};
use serde::Deserialize;
use std::io::{self, BufRead, Write};
use std::sync::{mpsc, Arc, Mutex};
use std::thread;

#[derive(Deserialize)]
struct ControlHint {
    cmd: String,
    #[serde(default)]
    task_id: u64,
}

fn try_handle_cancel_control(line: &str) -> bool {
    if !line.contains("\"cancel_upscale\"") {
        return false;
    }
    if let Ok(hint) = serde_json::from_str::<ControlHint>(line) {
        if hint.cmd == "cancel_upscale" {
            mark_upscale_task_cancelled(hint.task_id);
            return true;
        }
    }
    false
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    if args.len() >= 3 && args[1] == "--inspect" {
        let use_gpu = args.get(3).map(|s| s != "cpu").unwrap_or(true);
        if let Err(e) = inspect_model(&args[2], use_gpu) {
            eprintln!("INSPECT_ERR: {:#}", e);
            std::process::exit(1);
        }
        return;
    }

    // CONSTRAINT: Keep stdin reading on a dedicated thread so out-of-band `cancel_upscale`
    // commands bypass the inference mutex immediately and never emit a response line on stdout.
    let (tx, rx) = mpsc::channel::<String>();
    let state = Arc::new(Mutex::new(WorkerState::default()));
    let worker_state = Arc::clone(&state);
    let worker = thread::spawn(move || {
        let stdout = io::stdout();
        let mut out = stdout.lock();
        while let Ok(line) = rx.recv() {
            let (resp_json, should_exit) = handle_json_command_locked(&worker_state, &line);
            let _ = writeln!(out, "{}", resp_json);
            let _ = out.flush();
            if should_exit {
                break;
            }
        }
    });

    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        let raw = match line {
            Ok(v) => v,
            Err(_) => break,
        };
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        if try_handle_cancel_control(trimmed) {
            continue;
        }
        let is_shutdown = trimmed.contains("\"shutdown\"")
            && serde_json::from_str::<ControlHint>(trimmed)
                .is_ok_and(|h| h.cmd == "shutdown");
        if tx.send(trimmed.to_string()).is_err() {
            break;
        }
        if is_shutdown {
            break;
        }
    }
    drop(tx);
    let _ = worker.join();
}
