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
            let mut out = String::new();
            let n = self.reader.read_line(&mut out).expect("read response");
            if n == 0 {
                panic!("yoruprism-host 提前退出，未收到 req {expect_req}");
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
    let tmp = format!("pause_real_{}", std::process::id());
    setup_plugin(&tmp, "provider-a", &provider_manifest());
    setup_plugin(&tmp, "consumer-a", &consumer_manifest());

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(
        r#"{"request_id":2,"method":"core.runtime.services","params":{}}"#,
        2,
    );
    assert!(
        r.contains("core.store"),
        "初始 services 应含 core.store: {r}"
    );

    let r = c.send(
        r#"{"request_id":3,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#,
        3,
    );
    assert!(r.contains("provider-a"), "初始派发应含 provider-a: {r}");

    let r = c.send(
        r#"{"request_id":4,"method":"core.runtime.readiness","params":{}}"#,
        4,
    );
    assert!(
        r.contains("\"consumer-a\""),
        "readiness 应含 consumer-a: {r}"
    );
    let normalized = r.replace(' ', "");
    let consumer_seg = normalized.split("consumer-a").nth(1).unwrap_or("");
    assert!(
        consumer_seg.contains("\"ready\":true"),
        "consumer 初始应就绪: {consumer_seg}"
    );

    let r = c.send(
        r#"{"request_id":5,"method":"pause","params":{"plugin_id":"provider-a"}}"#,
        5,
    );
    assert!(
        r.contains("\"paused\":true"),
        "pause 应返回 paused:true: {r}"
    );

    let r = c.send(
        r#"{"request_id":6,"method":"core.runtime.services","params":{}}"#,
        6,
    );
    assert!(!r.contains("core.store"), "pause 后服务应隐藏: {r}");

    let r = c.send(
        r#"{"request_id":7,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#,
        7,
    );
    assert!(
        !r.contains("provider-a"),
        "pause 后事件派发应跳过 provider-a: {r}"
    );

    let r = c.send(
        r#"{"request_id":8,"method":"core.plugin.service.resolve","params":{"name":"core.store"}}"#,
        8,
    );
    assert!(r.contains("已暂停"), "resolve 应报已暂停: {r}");

    let r = c.send(
        r#"{"request_id":9,"method":"core.runtime.sidecars","params":{}}"#,
        9,
    );
    if r.contains("provider-a") {
        let seg = r[r.find("provider-a").unwrap()..].to_string();
        assert!(
            seg.contains("\"paused\":true"),
            "sidecar 应带 paused:true: {seg}"
        );
    }

    let r = c.send(
        r#"{"request_id":10,"method":"core.runtime.readiness","params":{}}"#,
        10,
    );
    let normalized = r.replace(' ', "");
    assert!(
        normalized.contains("\"consumer-a\""),
        "readiness 应含 consumer-a: {r}"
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

    let r = c.send(
        r#"{"request_id":11,"method":"resume","params":{"plugin_id":"provider-a"}}"#,
        11,
    );
    assert!(
        r.contains("\"paused\":false"),
        "resume 应返回 paused:false: {r}"
    );

    let r = c.send(
        r#"{"request_id":12,"method":"core.runtime.services","params":{}}"#,
        12,
    );
    assert!(r.contains("core.store"), "resume 后服务应恢复: {r}");

    let r = c.send(r#"{"request_id":13,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#, 13);
    assert!(
        r.contains("provider-a"),
        "resume 后事件派发应恢复 provider-a: {r}"
    );

    let r = c.send(
        r#"{"request_id":14,"method":"pause","params":{"plugin_id":"no-such"}}"#,
        14,
    );
    assert!(
        r.contains("不存在或未启用"),
        "pause 未安装插件应如实报错: {r}"
    );

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn legacy_pause_without_plugin_id_stays_compatible() {
    let tmp = format!("pause_legacy_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(r#"{"request_id":2,"method":"pause","params":{}}"#, 2);
    assert!(r.contains("\"active\""), "旧式 pause 应返回 active: {r}");
    let r = c.send(r#"{"request_id":3,"method":"resume","params":{}}"#, 3);
    assert!(r.contains("\"active\""), "旧式 resume 应返回 active: {r}");

    let _ = fs::remove_dir_all(&tmp);
}
