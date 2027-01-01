//! M2 集成测试：槽位可注册（core.ui.slots.list）+ 未声明槽位被装配拒绝。
//!
//! 场景：
//! 1. 插件在 ui.slots 声明自定义槽位 → 出现在 slots.list（kind=custom），菜单条目可查询；
//! 2. 插件使用了未声明的槽位 → 装配校验拒绝，菜单/槽位清单里都不应出现它。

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

/// 在 area 下写入一个插件目录 + manifest（单行 JSON）。
fn setup_plugin(area: &str, plugin_id: &str, manifest: &str) -> PathBuf {
    let plugin_dir = PathBuf::from(area).join("plugins").join(plugin_id);
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), manifest).unwrap();
    fs::write(PathBuf::from(area).join("plugins").join(format!("{plugin_id}.enabled")), "").unwrap();
    plugin_dir
}

/// 声明了自定义槽位 my-panel 的合法插件（进程型；UI 注册不依赖进程是否真的在跑）。
fn valid_custom_slot_plugin() -> String {
    r#"{"id":"slot-demo","name":"Slot Demo","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "ui":{"slots":["my-panel"],"entries":[
            {"id":"viewer","slot":"my-panel","order":0,"kind":"panel","title":"查看器","service":"s","method":"m"}
        ]}}"#.to_string()
}

/// 使用未声明槽位 mystery-zone 的非法插件（同进程型，装配校验会拒绝 —— 与形态无关）。
fn undeclared_slot_plugin() -> String {
    r#"{"id":"bad-slot","name":"Bad Slot","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "ui":{"entries":[
            {"id":"ghost","slot":"mystery-zone","order":0,"kind":"panel","title":"幽灵","service":"s","method":"m"}
        ]}}"#.to_string()
}

#[test]
fn declared_custom_slot_is_registered_and_queryable() {
    let tmp = format!("slots_declared_{}", std::process::id());
    setup_plugin(&tmp, "slot-demo", &valid_custom_slot_plugin());

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // slots.list：应含 background/float（known）与 my-panel（custom，使用者 slot-demo）。
    let r = c.send(r#"{"request_id":2,"method":"core.ui.slots.list","params":{}}"#, 2);
    eprintln!("slots.list: {r}");
    assert!(r.contains("\"kind\":\"known\""), "应含 known 槽位: {r}");
    assert!(r.contains("\"background\""), "background 已知槽位应在列: {r}");
    assert!(r.contains("\"float\""), "float 已知槽位应在列: {r}");
    assert!(r.contains("\"my-panel\""), "自定义槽位 my-panel 应注册: {r}");
    assert!(r.contains("\"kind\":\"custom\""), "声明槽位的 kind 应为 custom: {r}");
    assert!(r.contains("\"slot-demo\""), "my-panel 的使用者应列 slot-demo: {r}");
    assert!(!r.contains("mystery-zone"), "不应出现未声明的槽位: {r}");

    // menus.list：条目可见（前端据此渲染导航）。注意 id 直接使用 manifest 中声明的值。
    let r = c.send(r#"{"request_id":3,"method":"core.ui.menus.list","params":{}}"#, 3);
    assert!(r.contains("\"viewer\""), "自定义槽位条目的菜单应可见: {r}");
    assert!(r.contains("slot-demo"), "菜单条目应带属主插件（plugin_id 字段）: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn undeclared_slot_plugin_is_rejected_at_assembly() {
    let tmp = format!("slots_bad_{}", std::process::id());
    setup_plugin(&tmp, "bad-slot", &undeclared_slot_plugin());

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // 该插件未被装配：菜单里不应出现它的条目。
    let r = c.send(r#"{"request_id":2,"method":"core.ui.menus.list","params":{}}"#, 2);
    assert!(!r.contains("\"ghost\""), "未声明槽位的插件应被装配拒绝，菜单不应有它: {r}");

    // slots.list 也没有 mystery-zone（未注册成功，自然无孤立残留）。
    let r = c.send(r#"{"request_id":3,"method":"core.ui.slots.list","params":{}}"#, 3);
    assert!(!r.contains("mystery-zone"), "未声明槽位不应出现在清单: {r}");

    let _ = fs::remove_dir_all(&tmp);
}