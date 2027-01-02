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

fn content_plugin() -> String {
    r#"{"id":"content-demo","name":"Content Demo","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "content":[
            {"id":"quick-settings","anchor":"sidebar.top","order":0,"title":"快捷设置","html":"<div>q</div>"},
            {"id":"custom-panel","anchor":"custom.zone","order":10,"title":"自定义区","html":"<div>c</div>"}
        ]}"#.to_string()
}

#[test]
fn rescan_picks_up_plugins_added_after_start() {
    let temp_area = format!("content_rescan_{}", std::process::id());
    let _ = fs::create_dir_all(PathBuf::from(&temp_area).join("plugins"));
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let plugin_dir = PathBuf::from(&temp_area)
        .join("plugins")
        .join("content-demo");
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), content_plugin()).unwrap();
    fs::write(
        PathBuf::from(&temp_area)
            .join("plugins")
            .join("content-demo.enabled"),
        "",
    )
    .unwrap();

    let response = client.send(
        r#"{"request_id":2,"method":"core.content.list","params":{}}"#,
        2,
    );
    assert!(
        !response.contains("content-demo.quick-settings"),
        "rescan 前不应可见: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.plugins.rescan","params":{}}"#,
        3,
    );
    assert!(
        response.contains("\"plugins\""),
        "rescan 应返回插件列表: {response}"
    );
    assert!(
        response.contains("content-demo"),
        "rescan 后应能发现新插件: {response}"
    );

    let response = client.send(
        r#"{"request_id":4,"method":"core.content.list","params":{}}"#,
        4,
    );
    assert!(
        response.contains("content-demo.quick-settings"),
        "rescan 后内容组件应可查询: {response}"
    );
    assert!(
        response.contains("\"custom.zone\""),
        "自定义锚点应保留: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn content_entries_are_registered_queryable_and_pause_hides() {
    let temp_area = format!("content_ext_{}", std::process::id());
    let plugin_dir = PathBuf::from(&temp_area)
        .join("plugins")
        .join("content-demo");
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), content_plugin()).unwrap();
    fs::write(
        PathBuf::from(&temp_area)
            .join("plugins")
            .join("content-demo.enabled"),
        "",
    )
    .unwrap();

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.content.list","params":{}}"#,
        2,
    );
    eprintln!("content.list: {response}");
    assert!(
        response.contains("\"known_anchors\""),
        "应返回 known_anchors: {response}"
    );
    assert!(
        response.contains("\"sidebar.top\""),
        "known_anchors 应含 sidebar.top: {response}"
    );
    assert!(
        response.contains("\"workspace.header\""),
        "known_anchors 应含 workspace.header: {response}"
    );
    assert!(
        response.contains("content-demo.quick-settings"),
        "应注册 quick-settings: {response}"
    );
    assert!(
        response.contains("content-demo.custom-panel"),
        "应注册 custom-panel: {response}"
    );
    assert!(
        response.contains("\"custom.zone\""),
        "自定义锚点应原样保留（不拒绝）: {response}"
    );
    assert!(
        response.contains("\"order\":0"),
        "order 字段应返回: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"pause","params":{"plugin_id":"content-demo"}}"#,
        3,
    );
    assert!(
        response.contains("\"paused\":true"),
        "pause 应成功: {response}"
    );
    let response = client.send(
        r#"{"request_id":4,"method":"core.content.list","params":{}}"#,
        4,
    );
    assert!(
        !response.contains("content-demo.quick-settings"),
        "pause 后组件应隐藏: {response}"
    );
    assert!(
        !response.contains("content-demo.custom-panel"),
        "pause 后自定义区组件也应隐藏: {response}"
    );

    let response = client.send(
        r#"{"request_id":5,"method":"resume","params":{"plugin_id":"content-demo"}}"#,
        5,
    );
    assert!(
        response.contains("\"paused\":false"),
        "resume 应成功: {response}"
    );
    let response = client.send(
        r#"{"request_id":6,"method":"core.content.list","params":{}}"#,
        6,
    );
    assert!(
        response.contains("content-demo.quick-settings"),
        "resume 后组件应恢复: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}
