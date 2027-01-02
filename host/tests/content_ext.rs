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
    let tmp = format!("content_rescan_{}", std::process::id());
    let _ = fs::create_dir_all(PathBuf::from(&tmp).join("plugins"));
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let plugin_dir = PathBuf::from(&tmp).join("plugins").join("content-demo");
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), content_plugin()).unwrap();
    fs::write(
        PathBuf::from(&tmp)
            .join("plugins")
            .join("content-demo.enabled"),
        "",
    )
    .unwrap();

    let r = c.send(
        r#"{"request_id":2,"method":"core.content.list","params":{}}"#,
        2,
    );
    assert!(
        !r.contains("content-demo.quick-settings"),
        "rescan 前不应可见: {r}"
    );

    let r = c.send(
        r#"{"request_id":3,"method":"core.plugins.rescan","params":{}}"#,
        3,
    );
    assert!(r.contains("\"plugins\""), "rescan 应返回插件列表: {r}");
    assert!(r.contains("content-demo"), "rescan 后应能发现新插件: {r}");

    let r = c.send(
        r#"{"request_id":4,"method":"core.content.list","params":{}}"#,
        4,
    );
    assert!(
        r.contains("content-demo.quick-settings"),
        "rescan 后内容组件应可查询: {r}"
    );
    assert!(r.contains("\"custom.zone\""), "自定义锚点应保留: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn content_entries_are_registered_queryable_and_pause_hides() {
    let tmp = format!("content_ext_{}", std::process::id());
    let plugin_dir = PathBuf::from(&tmp).join("plugins").join("content-demo");
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), content_plugin()).unwrap();
    fs::write(
        PathBuf::from(&tmp)
            .join("plugins")
            .join("content-demo.enabled"),
        "",
    )
    .unwrap();

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(
        r#"{"request_id":2,"method":"core.content.list","params":{}}"#,
        2,
    );
    eprintln!("content.list: {r}");
    assert!(r.contains("\"known_anchors\""), "应返回 known_anchors: {r}");
    assert!(
        r.contains("\"sidebar.top\""),
        "known_anchors 应含 sidebar.top: {r}"
    );
    assert!(
        r.contains("\"workspace.header\""),
        "known_anchors 应含 workspace.header: {r}"
    );
    assert!(
        r.contains("content-demo.quick-settings"),
        "应注册 quick-settings: {r}"
    );
    assert!(
        r.contains("content-demo.custom-panel"),
        "应注册 custom-panel: {r}"
    );
    assert!(
        r.contains("\"custom.zone\""),
        "自定义锚点应原样保留（不拒绝）: {r}"
    );
    assert!(r.contains("\"order\":0"), "order 字段应返回: {r}");

    let r = c.send(
        r#"{"request_id":3,"method":"pause","params":{"plugin_id":"content-demo"}}"#,
        3,
    );
    assert!(r.contains("\"paused\":true"), "pause 应成功: {r}");
    let r = c.send(
        r#"{"request_id":4,"method":"core.content.list","params":{}}"#,
        4,
    );
    assert!(
        !r.contains("content-demo.quick-settings"),
        "pause 后组件应隐藏: {r}"
    );
    assert!(
        !r.contains("content-demo.custom-panel"),
        "pause 后自定义区组件也应隐藏: {r}"
    );

    let r = c.send(
        r#"{"request_id":5,"method":"resume","params":{"plugin_id":"content-demo"}}"#,
        5,
    );
    assert!(r.contains("\"paused\":false"), "resume 应成功: {r}");
    let r = c.send(
        r#"{"request_id":6,"method":"core.content.list","params":{}}"#,
        6,
    );
    assert!(
        r.contains("content-demo.quick-settings"),
        "resume 后组件应恢复: {r}"
    );

    let _ = fs::remove_dir_all(&tmp);
}
