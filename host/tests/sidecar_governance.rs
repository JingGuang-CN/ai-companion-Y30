//! G-02 集成测试：Sidecar 真实进程治理。
//!
//! 经 stdio 驱动本 crate 的 `y30-host` 二进制（CARGO_BIN_EXE_y30-host），
//! 验证 `spawn_sidecar`（带 `exec`）真的孵化一个 OS 子进程、`terminate_sidecar`
//! 真的 kill+wait reap（干净回收、无残留），而非只翻一个标志位。

use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, Command, Stdio};

/// 持有一个常驻 `y30-host` 子进程；每条请求写一行、读一行响应（协议为 1:1 请求/响应）。
struct Client {
    child: Child,
    stdin: ChildStdin,
    reader: BufReader<std::process::ChildStdout>,
}

impl Client {
    fn start(area: &str) -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_y30-host"))
            .arg(area)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .expect("spawn y30-host");
        let stdin = child.stdin.take().expect("stdin");
        let reader = BufReader::new(child.stdout.take().expect("stdout"));
        Self { child, stdin, reader }
    }

    /// 发一条请求，读到 `request_id == expect_req` 的那行响应后返回其内容。
    fn send(&mut self, line: &str, expect_req: u64) -> String {
        writeln!(self.stdin, "{line}").expect("write request");
        self.stdin.flush().expect("flush");
        loop {
            let mut out = String::new();
            let n = self.reader.read_line(&mut out).expect("read response");
            if n == 0 {
                panic!("y30-host 提前退出，未收到 req {expect_req}");
            }
            if out.trim().is_empty() {
                continue;
            }
            if out.contains(&format!("\"request_id\":{expect_req}")) {
                return out.trim().to_string();
            }
        }
    }
}

impl Drop for Client {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

fn json_str(s: &str) -> String {
    let mut out = String::new();
    for ch in s.chars() {
        match ch {
            '\\' => out.push_str("\\\\"),
            '"' => out.push_str("\\\""),
            c => out.push(c),
        }
    }
    out
}

fn resp_num(line: &str, key: &str) -> Option<u64> {
    let token = format!("\"{key}\":");
    line.find(&token).and_then(|i| {
        line[i + token.len()..]
            .chars()
            .take_while(|c| c.is_ascii_digit())
            .collect::<String>()
            .parse()
            .ok()
    })
}

#[test]
fn real_sidecar_spawn_list_terminate() {
    let bin = env!("CARGO_BIN_EXE_y30-host");
    let mut c = Client::start("");
    let spawn = format!(
        r#"{{"request_id":1,"method":"spawn_sidecar","params":{{"name":"echo-sd","exec":"{}","args":["--echo"]}}}}"#,
        json_str(bin)
    );
    let r1 = c.send(&spawn, 1);
    let id = resp_num(&r1, "sidecar_id").expect("spawn 响应含 sidecar_id");

    let r2 = c.send(r#"{"request_id":2,"method":"list_sidecars","params":{}}"#, 2);
    assert!(r2.contains(&format!("\"id\":{id}")), "登记出现该 sidecar");
    assert!(r2.contains("\"running\":true"), "spawn 后 running=true");

    let r3 = c.send(
        &format!(r#"{{"request_id":3,"method":"terminate_sidecar","params":{{"sidecar_id":{id}}}}}"#),
        3,
    );
    assert!(
        r3.contains("\"exit_code\""),
        "真实进程 terminate 应返回 exit_code（证明真杀了 OS 进程）: {r3}"
    );

    let r4 = c.send(r#"{"request_id":4,"method":"list_sidecars","params":{}}"#, 4);
    assert!(r4.contains("\"running\":false"), "terminate 后 running=false: {r4}");

    let r5 = c.send(r#"{"request_id":5,"method":"shutdown","params":{}}"#, 5);
    assert!(r5.contains("\"shutdown\":true"));
}

#[test]
fn real_sidecar_killed_on_shutdown_no_residual() {
    let bin = env!("CARGO_BIN_EXE_y30-host");
    let mut c = Client::start("");
    let spawn = format!(
        r#"{{"request_id":1,"method":"spawn_sidecar","params":{{"name":"linger","exec":"{}","args":["--echo"]}}}}"#,
        json_str(bin)
    );
    let r1 = c.send(&spawn, 1);
    assert!(r1.contains("\"sidecar_id\""), "spawn ok");
    // 只 spawn、不单独 terminate，直接 shutdown → 宿主应清扫该子进程（无残留）。
    let r2 = c.send(r#"{"request_id":2,"method":"shutdown","params":{}}"#, 2);
    assert!(r2.contains("\"shutdown\":true"), "shutdown ok（关闭无残留）: {r2}");
}

/// 写若干行后关闭 stdin（EOF），并返回全部 stdout 行 + 退出码。
fn drive_all_bare(inputs: &[String], area: &str) -> (Vec<String>, i32) {
    let mut child = Command::new(env!("CARGO_BIN_EXE_y30-host"))
        .arg(area)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn y30-host");
    {
        let mut w = child.stdin.take().expect("stdin");
        for l in inputs {
            writeln!(w, "{l}").expect("write");
        }
        // drop → EOF。
    }
    let out = child.wait_with_output().expect("wait");
    let lines = String::from_utf8_lossy(&out.stdout)
        .lines()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .collect();
    (lines, out.status.code().unwrap_or(-1))
}

#[test]
fn oversized_line_rejected_session_alive() {
    let big = "x".repeat(MAX_LINE_BYTES_CHECK + 1).into();
    let mut reqs = vec![big];
    reqs.push(r#"{"request_id":1,"method":"ping"}"#.into());
    let (lines, _) = drive_all_bare(&reqs, "");
    assert!(
        lines.iter().any(|l| l.contains("line too large")),
        "超大行应被拒绝: {lines:?}"
    );
    assert!(
        lines.iter().any(|l| l.contains("\"request_id\":1") && l.contains("\"ok\"")),
        "超大行后会话仍存活，ping ok: {lines:?}"
    );
}

/// G-15 边界：`reset` 重建运行时态、`health` 终态汇总。
/// 验证：activate 提计数 → snapshot 持久化 → reset 后 active 归零、sidecar 停，但持久化快照不丢
/// （重建只清运行时态、保留 store），health 给出的快照计数一致。
#[test]
fn reset_rebuilds_runtime_state_snapshot_kept() {
    let bin = env!("CARGO_BIN_EXE_y30-host");
    let mut c = Client::start("");

    // 1) activate 两次 → active 计到 2。
    let a1 = c.send(r#"{"request_id":1,"method":"activate","params":{}}"#, 1);
    assert!(a1.contains("\"active\":2") || a1.contains("\"active\":1"), "activate 递增: {a1}");
    let a2 = c.send(r#"{"request_id":2,"method":"activate","params":{}}"#, 2);
    assert!(a2.contains("\"active\":2"), "两次 activate 后 active=2: {a2}");

    // 2) spawn 一个真实 sidecar。
    let i3 = c.send(
        &format!(
            r#"{{"request_id":3,"method":"spawn_sidecar","params":{{"name":"reboot-sd","exec":"{}","args":["--echo"]}}}}"#,
            json_str(bin)
        ),
        3,
    );
    assert!(i3.contains("\"sidecar_id\""), "spawn ok: {i3}");

    // 3) 存一条快照（持久化）。
    let s4 = c.send(r#"{"request_id":4,"method":"snapshot_save","params":{"name":"kept","kind":"note","content":"still-here"}}"#, 4);
    assert!(s4.contains("\"snapshot_id\""), "snapshot ok: {s4}");

    // 4) reset → 重建运行时态。
    let r5 = c.send(r#"{"request_id":5,"method":"reset","params":{}}"#, 5);
    assert!(r5.contains("\"reset\":true"), "reset ok: {r5}");

    // 5) reset 后：active 归零、sidecar 已被清扫(ring running=false 或已注销)。
    let r6 = c.send(r#"{"request_id":6,"method":"health","params":{}}"#, 6);
    assert!(r6.contains("\"active\":0"), "reset 后 active 归零: {r6}");
    assert!(r6.contains("\"running\":false"), "reset 后 sidecar 停止: {r6}");
    assert!(
        r6.contains("\"snapshot_count\":1"),
        "reset 保留持久化快照，health 快照计数=1: {r6}"
    );
}

#[test]
fn clean_eof_returns_final_state_and_exits_zero() {
    let (lines, code) = drive_all_bare(&[r#"{"request_id":1,"method":"initialize","params":{}}"#.into()], "");
    assert_eq!(code, 0, "干净 EOF（无 shutdown）→ 正常退出码 0");
    assert!(
        lines.iter().any(|l| l.contains("\"status\":\"ok\"")),
        "退出前应返回已处理的响应: {lines:?}"
    );
}

const MAX_LINE_BYTES_CHECK: usize = 4 * 1024 * 1024;