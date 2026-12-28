#![cfg_attr(windows, windows_subsystem = "windows")]

use gamanga_ai_core::worker::{handle_json_command_locked, inspect_model, WorkerState};
use std::io::{self, BufRead, Write};
use std::sync::Mutex;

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

    let stdin = io::stdin();
    let stdout = io::stdout();
    let mut out = stdout.lock();
    let state = Mutex::new(WorkerState::default());

    for line in stdin.lock().lines() {
        let raw = match line {
            Ok(v) => v,
            Err(_) => break,
        };
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        let (resp_json, should_exit) = handle_json_command_locked(&state, trimmed);
        let _ = writeln!(out, "{}", resp_json);
        let _ = out.flush();
        if should_exit {
            break;
        }
    }
}
