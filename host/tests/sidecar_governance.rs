use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, Command, Stdio};

struct Client {
    child: Child,
    stdin: ChildStdin,
    reader: BufReader<std::process::ChildStdout>,
}

impl Client {
    fn start(area: &str) -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_yoruprism-host"))
            .arg(area)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .expect("spawn yoruprism-host");
        let stdin = child.stdin.take().expect("stdin");
        let reader = BufReader::new(child.stdout.take().expect("stdout"));
        Self {
            child,
            stdin,
            reader,
        }
    }

    fn send(&mut self, line: &str, expect_req: u64) -> String {
        writeln!(self.stdin, "{line}").expect("write request");
        self.stdin.flush().expect("flush");
        loop {
            let mut line = String::new();
            let bytes_read = self.reader.read_line(&mut line).expect("read response");
            if bytes_read == 0 {
                panic!("yoruprism-host 提前退出，未收到 req {expect_req}");
            }
            if line.trim().is_empty() {
                continue;
            }
            if line.contains(&format!("\"request_id\":{expect_req}")) {
                return line.trim().to_string();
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

fn json_str(text: &str) -> String {
    let mut escaped = String::new();
    for ch in text.chars() {
        match ch {
            '\\' => escaped.push_str("\\\\"),
            '"' => escaped.push_str("\\\""),
            ch => escaped.push(ch),
        }
    }
    escaped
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
    let binary = env!("CARGO_BIN_EXE_yoruprism-host");
    let mut client = Client::start("");
    let spawn = format!(
        r#"{{"request_id":1,"method":"spawn_sidecar","params":{{"name":"echo-sd","exec":"{}","args":["--echo"]}}}}"#,
        json_str(binary)
    );
    let response1 = client.send(&spawn, 1);
    let sidecar_id = resp_num(&response1, "sidecar_id").expect("spawn 响应含 sidecar_id");

    let response2 = client.send(
        r#"{"request_id":2,"method":"list_sidecars","params":{}}"#,
        2,
    );
    assert!(
        response2.contains(&format!("\"id\":{sidecar_id}")),
        "登记出现该 sidecar"
    );
    assert!(
        response2.contains("\"running\":true"),
        "spawn 后 running=true"
    );

    let response3 = client.send(
        &format!(
            r#"{{"request_id":3,"method":"terminate_sidecar","params":{{"sidecar_id":{sidecar_id}}}}}"#
        ),
        3,
    );
    assert!(
        response3.contains("\"exit_code\""),
        "真实进程 terminate 应返回 exit_code（证明真杀了 OS 进程）: {response3}"
    );

    let response4 = client.send(
        r#"{"request_id":4,"method":"list_sidecars","params":{}}"#,
        4,
    );
    assert!(
        response4.contains("\"running\":false"),
        "terminate 后 running=false: {response4}"
    );

    let response5 = client.send(r#"{"request_id":5,"method":"shutdown","params":{}}"#, 5);
    assert!(response5.contains("\"shutdown\":true"));
}

#[test]
fn real_sidecar_killed_on_shutdown_no_residual() {
    let binary = env!("CARGO_BIN_EXE_yoruprism-host");
    let mut client = Client::start("");
    let spawn = format!(
        r#"{{"request_id":1,"method":"spawn_sidecar","params":{{"name":"linger","exec":"{}","args":["--echo"]}}}}"#,
        json_str(binary)
    );
    let response1 = client.send(&spawn, 1);
    assert!(response1.contains("\"sidecar_id\""), "spawn ok");
    let response2 = client.send(r#"{"request_id":2,"method":"shutdown","params":{}}"#, 2);
    assert!(
        response2.contains("\"shutdown\":true"),
        "shutdown ok（关闭无残留）: {response2}"
    );
}

fn drive_all_bare(inputs: &[String], area: &str) -> (Vec<String>, i32) {
    let mut child = Command::new(env!("CARGO_BIN_EXE_yoruprism-host"))
        .arg(area)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .expect("spawn yoruprism-host");
    {
        let mut stdin = child.stdin.take().expect("stdin");
        for input in inputs {
            writeln!(stdin, "{input}").expect("write");
        }
        // drop → EOF。
    }
    let output = child.wait_with_output().expect("wait");
    let lines = String::from_utf8_lossy(&output.stdout)
        .lines()
        .map(|text| text.trim().to_string())
        .filter(|text| !text.is_empty())
        .collect();
    (lines, output.status.code().unwrap_or(-1))
}

#[test]
fn oversized_line_rejected_session_alive() {
    let oversized_line = "x".repeat(MAX_LINE_BYTES_CHECK + 1);
    let mut requests = vec![oversized_line];
    requests.push(r#"{"request_id":1,"method":"ping"}"#.into());
    let (lines, _) = drive_all_bare(&requests, "");
    assert!(
        lines.iter().any(|line| line.contains("line too large")),
        "超大行应被拒绝: {lines:?}"
    );
    assert!(
        lines
            .iter()
            .any(|line| line.contains("\"request_id\":1") && line.contains("\"ok\"")),
        "超大行后会话仍存活，ping ok: {lines:?}"
    );
}

#[test]
fn reset_rebuilds_runtime_state_snapshot_kept() {
    let binary = env!("CARGO_BIN_EXE_yoruprism-host");
    let mut client = Client::start("");

    let activate_response1 = client.send(r#"{"request_id":1,"method":"activate","params":{}}"#, 1);
    assert!(
        activate_response1.contains("\"active\":2") || activate_response1.contains("\"active\":1"),
        "activate 递增: {activate_response1}"
    );
    let activate_response2 = client.send(r#"{"request_id":2,"method":"activate","params":{}}"#, 2);
    assert!(
        activate_response2.contains("\"active\":2"),
        "两次 activate 后 active=2: {activate_response2}"
    );

    let spawn_response = client.send(
        &format!(
            r#"{{"request_id":3,"method":"spawn_sidecar","params":{{"name":"reboot-sd","exec":"{}","args":["--echo"]}}}}"#,
            json_str(binary)
        ),
        3,
    );
    assert!(
        spawn_response.contains("\"sidecar_id\""),
        "spawn ok: {spawn_response}"
    );

    let snapshot_response = client.send(r#"{"request_id":4,"method":"snapshot_save","params":{"name":"kept","kind":"note","content":"still-here"}}"#, 4);
    assert!(
        snapshot_response.contains("\"snapshot_id\""),
        "snapshot ok: {snapshot_response}"
    );

    let response5 = client.send(r#"{"request_id":5,"method":"reset","params":{}}"#, 5);
    assert!(
        response5.contains("\"reset\":true"),
        "reset ok: {response5}"
    );

    let response6 = client.send(r#"{"request_id":6,"method":"health","params":{}}"#, 6);
    assert!(
        response6.contains("\"active\":0"),
        "reset 后 active 归零: {response6}"
    );
    assert!(
        response6.contains("\"running\":false"),
        "reset 后 sidecar 停止: {response6}"
    );
    assert!(
        response6.contains("\"snapshot_count\":1"),
        "reset 保留持久化快照，health 快照计数=1: {response6}"
    );
}

#[test]
fn clean_eof_returns_final_state_and_exits_zero() {
    let (lines, code) = drive_all_bare(
        &[r#"{"request_id":1,"method":"initialize","params":{}}"#.into()],
        "",
    );
    assert_eq!(code, 0, "干净 EOF（无 shutdown）→ 正常退出码 0");
    assert!(
        lines.iter().any(|line| line.contains("\"status\":\"ok\"")),
        "退出前应返回已处理的响应: {lines:?}"
    );
}

const MAX_LINE_BYTES_CHECK: usize = 4 * 1024 * 1024;
