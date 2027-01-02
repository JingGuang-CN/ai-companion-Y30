pub mod chat;
pub mod config;
pub mod device;
pub mod filesystem;
pub mod hardware;
pub mod home;
pub mod hotreload;
pub mod json;
pub mod log;
pub mod network;
pub mod plugin_runtime;
pub mod plugins;
pub mod screen;
pub mod session;
pub mod shell;
pub mod state;
pub mod tools;

use std::io::{self, BufRead, Write};
use std::sync::mpsc;
use std::thread;

use session::Session;

pub const MAX_LINE_BYTES: usize = 4 * 1024 * 1024;

pub fn run_stdio(area: &str) -> io::Result<()> {
    let stdin = io::stdin();
    let stdout = io::stdout();
    let area = area.to_owned();

    let (work_tx, work_rx) = mpsc::channel();
    let (result_tx, result_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();

    let reader = thread::spawn(move || {
        for line in stdin.lock().lines() {
            let line = match line {
                Ok(line) => line,
                Err(_) => break,
            };
            if work_tx.send(Ok(line)).is_err() {
                break;
            }
        }
        let _ = work_tx.send(Err(()));
    });

    let worker = thread::spawn(move || {
        let mut session = Session::new(&area);
        let mut shutdown = false;
        while let Ok(msg) = work_rx.recv() {
            let line = match msg {
                Err(()) => break, // EOF
                Ok(line) => line,
            };
            if line.len() > MAX_LINE_BYTES {
                let _ = result_tx.send(session::err_line("line too large"));
                continue;
            }
            let input = session.handle_line(&line);
            let outputs = session.dispatch(&input);
            for output in outputs {
                if output.line.contains("\"shutdown\":true")
                    && output.line.contains("\"status\":\"ok\"")
                {
                    shutdown = true;
                }
                if output.line.contains("\"exit\":true")
                    && output.line.contains("\"status\":\"ok\"")
                {
                    shutdown = true;
                }
                let _ = result_tx.send(output.line);
            }
            if shutdown {
                break;
            }
        }
        session.terminate_plugins();
        session.log_shutdown("shutdown requested / stdin closed");
    });

    let writer = thread::spawn(move || {
        let mut out_lock = stdout.lock();
        for line in result_rx {
            let _ = writeln!(out_lock, "{}", line);
        }
        let _ = out_lock.flush();
    });

    let _ = reader.join();
    let _ = worker.join();
    let _ = writer.join();
    Ok(())
}
