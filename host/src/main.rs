use std::io::{BufRead, Write};
use std::process::ExitCode;

fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--echo") {
        return run_echo();
    }
    let area = if args.len() >= 2 {
        args[1].clone()
    } else {
        std::env::var("YORUPRISM_AREA").unwrap_or_default()
    };
    match yoruprism_host::run_stdio(&area) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("yoruprism-host: {e}");
            ExitCode::FAILURE
        }
    }
}

fn run_echo() -> ExitCode {
    let stdin = std::io::stdin();
    let mut out = std::io::stdout().lock();
    for line in stdin.lock().lines() {
        let Ok(l) = line else { break };
        let _ = writeln!(out, "echo:{l}");
        let _ = out.flush();
    }
    ExitCode::SUCCESS
}
