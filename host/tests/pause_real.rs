use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::path::PathBuf;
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

fn setup_plugin(area: &str, plugin_id: &str, manifest: &str) -> PathBuf {
    let plugin_dir = PathBuf::from(area).join("plugins").join(plugin_id);
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), manifest).unwrap();
    fs::write(
        PathBuf::from(area)
            .join("plugins")
            .join(format!("{plugin_id}.enabled")),
        "",
    )
    .unwrap();
    plugin_dir
}

fn provider_manifest() -> String {
    r#"{"id":"provider-a","name":"Provider A","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "provides":[{"name":"core.store","version":"1.0"}],
        "subscribes":[{"topic":"core.session.start","method":"on_start"}]}"#
        .to_string()
}

fn consumer_manifest() -> String {
    r#"{"id":"consumer-a","name":"Consumer A","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "depends":["provider-a"]}"#
        .to_string()
}

#[test]
fn soft_pause_freezes_events_hides_contributions_and_breaks_readiness() {
    let temp_area = format!("pause_real_{}", std::process::id());
    setup_plugin(&temp_area, "provider-a", &provider_manifest());
    setup_plugin(&temp_area, "consumer-a", &consumer_manifest());

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.runtime.services","params":{}}"#,
        2,
    );
    assert!(
        response.contains("core.store"),
        "初始 services 应含 core.store: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#,
        3,
    );
    assert!(
        response.contains("provider-a"),
        "初始派发应含 provider-a: {response}"
    );

    let response = client.send(
        r#"{"request_id":4,"method":"core.runtime.readiness","params":{}}"#,
        4,
    );
    assert!(
        response.contains("\"consumer-a\""),
        "readiness 应含 consumer-a: {response}"
    );
    let normalized = response.replace(' ', "");
    let consumer_seg = normalized.split("consumer-a").nth(1).unwrap_or("");
    assert!(
        consumer_seg.contains("\"ready\":true"),
        "consumer 初始应就绪: {consumer_seg}"
    );

    let response = client.send(
        r#"{"request_id":5,"method":"pause","params":{"plugin_id":"provider-a"}}"#,
        5,
    );
    assert!(
        response.contains("\"paused\":true"),
        "pause 应返回 paused:true: {response}"
    );

    let response = client.send(
        r#"{"request_id":6,"method":"core.runtime.services","params":{}}"#,
        6,
    );
    assert!(
        !response.contains("core.store"),
        "pause 后服务应隐藏: {response}"
    );

    let response = client.send(
        r#"{"request_id":7,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#,
        7,
    );
    assert!(
        !response.contains("provider-a"),
        "pause 后事件派发应跳过 provider-a: {response}"
    );

    let response = client.send(
        r#"{"request_id":8,"method":"core.plugin.service.resolve","params":{"name":"core.store"}}"#,
        8,
    );
    assert!(
        response.contains("已暂停"),
        "resolve 应报已暂停: {response}"
    );

    let response = client.send(
        r#"{"request_id":9,"method":"core.runtime.sidecars","params":{}}"#,
        9,
    );
    if response.contains("provider-a") {
        let segment = response[response.find("provider-a").unwrap()..].to_string();
        assert!(
            segment.contains("\"paused\":true"),
            "sidecar 应带 paused:true: {segment}"
        );
    }

    let response = client.send(
        r#"{"request_id":10,"method":"core.runtime.readiness","params":{}}"#,
        10,
    );
    let normalized = response.replace(' ', "");
    assert!(
        normalized.contains("\"consumer-a\""),
        "readiness 应含 consumer-a: {response}"
    );
    let consumer_seg = normalized.split("consumer-a").nth(1).unwrap_or("");
    assert!(
        consumer_seg.contains("\"ready\":false"),
        "暂停提供者后 consumer 应未就绪: {consumer_seg}"
    );
    assert!(
        consumer_seg.contains("未就绪或已暂停"),
        "缺依赖原因应可定位: {consumer_seg}"
    );

    let response = client.send(
        r#"{"request_id":11,"method":"resume","params":{"plugin_id":"provider-a"}}"#,
        11,
    );
    assert!(
        response.contains("\"paused\":false"),
        "resume 应返回 paused:false: {response}"
    );

    let response = client.send(
        r#"{"request_id":12,"method":"core.runtime.services","params":{}}"#,
        12,
    );
    assert!(
        response.contains("core.store"),
        "resume 后服务应恢复: {response}"
    );

    let response = client.send(r#"{"request_id":13,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#, 13);
    assert!(
        response.contains("provider-a"),
        "resume 后事件派发应恢复 provider-a: {response}"
    );

    let response = client.send(
        r#"{"request_id":14,"method":"pause","params":{"plugin_id":"no-such"}}"#,
        14,
    );
    assert!(
        response.contains("不存在或未启用"),
        "pause 未安装插件应如实报错: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn legacy_pause_without_plugin_id_stays_compatible() {
    let temp_area = format!("pause_legacy_{}", std::process::id());
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(r#"{"request_id":2,"method":"pause","params":{}}"#, 2);
    assert!(
        response.contains("\"active\""),
        "旧式 pause 应返回 active: {response}"
    );
    let response = client.send(r#"{"request_id":3,"method":"resume","params":{}}"#, 3);
    assert!(
        response.contains("\"active\""),
        "旧式 resume 应返回 active: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}
