//! Y30 C 档 backend 库。
//!
//! 提供 NDJSON-RPC over stdio 的消息会话（[`session`]）与持久化快照/回收站（[`state`]）。
//! `main`（可执行文件）驱动 [`run_stdio`] 从 stdin 逐行读、经 [`Session`] 处理、写 stdout。
//!
//! 边界：本层是**跨层后端**，补 G-15（RPC/NDJSON 消息层）与 G-16（持久化/回收站/重启恢复）；
//! core 的 seams 装配（HostAssembly）归内核工作区副本，backend 此处不重复持有装配。

pub mod json;
pub mod session;
pub mod state;
pub mod plugins;
pub mod config;
pub mod log;
pub mod plugin_runtime;
// host 层服务模块
pub mod filesystem;
pub mod shell;
pub mod screen;
pub mod device;
pub mod hardware;
pub mod home;
pub mod tools;
pub mod network;
pub mod chat;
pub mod hotreload;

use std::io::{self, BufRead, Write};
use std::sync::mpsc;
use std::thread;

use session::Session;

/// 单行（一条请求）最大长度：超过即判为异常输入，回 `error` 并跳过，不读取进内存、不毁会话。
pub const MAX_LINE_BYTES: usize = 4 * 1024 * 1024;

/// 驱动一个 stdio NDJSON-RPC 循环：逐行读入 → 处理 → 写响应。
/// `area` 为持久化目录；收到 `shutdown` 或 `app_exit` 后返回。
///
/// 线程化改造（根治「插件冷启动卡死整窗」）：
/// - **Reader线程**：只读 app stdin，把行投递给 worker；绝不等待任何 RPC 回执。
/// - **Worker 线程**：独占 `Session`，逐条 handle_line+dispatch。对插件的同步 RPC 等待
///   （最多 5s，如 Python sidecar 冷启动）发生在 worker 上 → 不再阻塞读取/写出。
/// - **Writer 线程**：从结果通道取出 Out 顺序写 stdout。
///
/// 效果：任一款插件冷启动/首 RPC 慢，主泵仍持续吞吐，其它命令不被拖住，整窗不再假死。
pub fn run_stdio(area: &str) -> io::Result<()> {
    let stdin = io::stdin();
    let stdout = io::stdout();
    // 把 area 升格为自有 String，供 worker 线程捕获（闭包需 'static）。
    let area = area.to_owned();

    // work_q: 行载荷（Ok=正文, Err=EOF/读错）。reader 产、worker 销。
    let (work_tx, work_rx): (mpsc::Sender<Result<String, ()>>, mpsc::Receiver<Result<String, ()>>) =
        mpsc::channel();
    // result_q: 出站行。worker 产、writer 销。
    let (result_tx, result_rx): (mpsc::Sender<String>, mpsc::Receiver<String>) = mpsc::channel();

    // ── Reader：仅读+投递，永不阻塞在 RPC 上 ─────────────────────
    let reader = thread::spawn(move || {
        for line in stdin.lock().lines() {
            let l = match line {
                Ok(l) => l,
                Err(_) => break,
            };
            if work_tx.send(Ok(l)).is_err() {
                break; // worker 已退出
            }
        }
        // 用 Err 标记 EOF，让 worker 结束。
        let _ = work_tx.send(Err(()));
    });

    // ── Worker：独占 Session，慢 RPC 等待发生在这里 ───────────────
    let worker = thread::spawn(move || {
        let mut session = Session::new(&area);
        let mut shutdown = false;
        while let Ok(msg) = work_rx.recv() {
            let line = match msg {
                Err(()) => break, // EOF
                Ok(l) => l,
            };
            // G-15 边界：超大行护栏，拒绝并回错，避免后续解析吞内存。
            if line.len() > MAX_LINE_BYTES {
                let _ = result_tx.send(session::err_line("line too large"));
                continue;
            }
            let in_msg = session.handle_line(&line);
            let outs = session.dispatch(&in_msg);
            for o in outs {
                if o.line.contains("\"shutdown\":true") && o.line.contains("\"status\":\"ok\"") {
                    shutdown = true;
                }
                if o.line.contains("\"exit\":true") && o.line.contains("\"status\":\"ok\"") {
                    shutdown = true;
                }
                let _ = result_tx.send(o.line);
            }
            if shutdown {
                break;
            }
        }
        session.terminate_plugins();
        session.log_shutdown("shutdown requested / stdin closed");
    });

    // ── Writer：顺序写出结果 ──────────────────────────────────────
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
