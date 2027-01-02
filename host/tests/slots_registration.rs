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

fn valid_custom_slot_plugin() -> String {
    r#"{"id":"slot-demo","name":"Slot Demo","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "ui":{"slots":["my-panel"],"entries":[
            {"id":"viewer","slot":"my-panel","order":0,"kind":"panel","title":"查看器","service":"s","method":"m"}
        ]}}"#.to_string()
}

fn undeclared_slot_plugin() -> String {
    r#"{"id":"bad-slot","name":"Bad Slot","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "ui":{"entries":[
            {"id":"ghost","slot":"mystery-zone","order":0,"kind":"panel","title":"幽灵","service":"s","method":"m"}
        ]}}"#.to_string()
}

#[test]
fn declared_custom_slot_is_registered_and_queryable() {
    let temp_area = format!("slots_declared_{}", std::process::id());
    setup_plugin(&temp_area, "slot-demo", &valid_custom_slot_plugin());

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.ui.slots.list","params":{}}"#,
        2,
    );
    eprintln!("slots.list: {response}");
    assert!(
        response.contains("\"kind\":\"known\""),
        "应含 known 槽位: {response}"
    );
    assert!(
        response.contains("\"background\""),
        "background 已知槽位应在列: {response}"
    );
    assert!(
        response.contains("\"float\""),
        "float 已知槽位应在列: {response}"
    );
    assert!(
        response.contains("\"my-panel\""),
        "自定义槽位 my-panel 应注册: {response}"
    );
    assert!(
        response.contains("\"kind\":\"custom\""),
        "声明槽位的 kind 应为 custom: {response}"
    );
    assert!(
        response.contains("\"slot-demo\""),
        "my-panel 的使用者应列 slot-demo: {response}"
    );
    assert!(
        !response.contains("mystery-zone"),
        "不应出现未声明的槽位: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.ui.menus.list","params":{}}"#,
        3,
    );
    assert!(
        response.contains("\"viewer\""),
        "自定义槽位条目的菜单应可见: {response}"
    );
    assert!(
        response.contains("slot-demo"),
        "菜单条目应带属主插件（plugin_id 字段）: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn undeclared_slot_plugin_is_rejected_at_assembly() {
    let temp_area = format!("slots_bad_{}", std::process::id());
    setup_plugin(&temp_area, "bad-slot", &undeclared_slot_plugin());

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.ui.menus.list","params":{}}"#,
        2,
    );
    assert!(
        !response.contains("\"ghost\""),
        "未声明槽位的插件应被装配拒绝，菜单不应有它: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.ui.slots.list","params":{}}"#,
        3,
    );
    assert!(
        !response.contains("mystery-zone"),
        "未声明槽位不应出现在清单: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}
