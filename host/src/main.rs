//! Y30 C 档 backend 可执行入口：NDJSON-RPC over stdio。
//!
//! 用法：
//! - `y30-host [area=持久化目录]`：NDJSON-RPC 主进程（不传 area 时持久化到内存 `""`）。
//!   前端/插件以子进程方式 spawn 本程序，逐行发 JSON 请求、读 JSON 响应（NDJSON）。
//! - `y30-host --echo`：以「占用受控侧车（sidecar）」身份运行——逐行读 stdin 并回显，
//!   直到 stdin 关闭退出。用于验证宿主对 sidecar 的真实进程孵化 / 终止治理（G-02）。

use std::io::{BufRead, Write};
use std::process::ExitCode;

/// 从命令行解析持久化目录（首参），缺省为空 = 仅内存态持久化。
fn main() -> ExitCode {
    let args: Vec<String> = std::env::args().collect();
    if args.iter().any(|a| a == "--echo") {
        return run_echo();
    }
    let area = if args.len() >= 2 {
        args[1].clone()
    } else {
        // 允许极简的 `AREA` 环境变量兜底。
        std::env::var("Y30_AREA").unwrap_or_default()
    };
    match y30_host::run_stdio(&area) {
        Ok(()) => ExitCode::SUCCESS,
        Err(e) => {
            eprintln!("y30-host: {e}");
            ExitCode::FAILURE
        }
    }
}

/// 侧车回显模式：逐行读 stdin 并在 stdout 回显，直到 EOF。停用/关闭由宿主 `kill` 终止。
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