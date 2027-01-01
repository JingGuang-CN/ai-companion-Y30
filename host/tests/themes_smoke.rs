//! G-20 集成测试：Per-Plugin 独立膜 + order 排序 + plugin RPC relay。
//!
//! 验证：
//! 1. themes.list 返回 order 字段
//! 2. config.get/set activePlugins 持久化
//! 3. theme.get 返回 order 字段
//! 4. UI hook 契约（register/list/unregister）
//! 5. core.plugin.rpc relay 模式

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

/// 在 area 下创建一个主题插件，manifest 包含 order 字段（必须是单行合法 JSON）。
fn setup_theme_plugin(area: &str, plugin_id: &str, name: &str, layer: &str, order: u64) -> PathBuf {
    let plugin_dir = PathBuf::from(area).join("plugins").join(plugin_id);
    fs::create_dir_all(&plugin_dir).unwrap();
    let manifest = format!(
        "{{\"id\":\"{plugin_id}\",\"name\":\"{name}\",\"version\":\"1.0.0\",\"kind\":\"resource\",\"theme\":{{\"name\":\"{name}\",\"layer\":\"{layer}\",\"order\":{order}}}}}",
    );
    fs::write(plugin_dir.join("manifest.json"), manifest).unwrap();
    fs::write(PathBuf::from(area).join("plugins").join(format!("{plugin_id}.enabled")), "").unwrap();
    plugin_dir
}

/// 从 themes.list 响应中提取 theme id 列表（按出现顺序）。
fn extract_theme_ids(response: &str) -> Vec<String> {
    let start = response.find("\"themes\"").expect("未找到 themes 键");
    let bracket = response[start..].find('[').expect("未找到 [");
    let inner_end = response[start + bracket + 1..].find(']').expect("未找到 ]");
    let inner = &response[start + bracket + 1..start + bracket + 1 + inner_end];
    let mut ids = Vec::new();
    let needle = "\"id\":";
    let mut search = inner;
    loop {
        match search.find(needle) {
            Some(pos) => {
                let rest = &search[pos + needle.len()..];
                if let Some(q1) = rest.find('"') {
                    if let Some(q2) = rest[q1 + 1..].find('"') {
                        ids.push(rest[q1 + 1..q1 + 1 + q2].to_string());
                        search = &rest[q1 + 1 + q2 + 1..];
                        continue;
                    }
                }
                break;
            }
            None => break,
        }
    }
    ids
}

/// 从主题对象中解析 order 值。
fn extract_order(response: &str, plugin_id: &str) -> i64 {
    let needle_id = format!("\"id\":\"{plugin_id}\"");
    let pos = response.find(&needle_id).unwrap_or(0);
    if pos == 0 && !response.contains(&needle_id) {
        return 0;
    }
    let rest = &response[pos..];
    if let Some(order_start) = rest.find("\"order\":") {
        let val = &rest[order_start + 8..];
        let num_end = val
            .find(|c: char| !c.is_ascii_digit() && c != '-')
            .unwrap_or(val.len());
        val[..num_end].parse::<i64>().unwrap_or(0)
    } else {
        0
    }
}

/// 从 JSON 响应中提取指定字段的字符串值。
fn parse_json_field(response: &str, field: &str) -> Option<String> {
    let needle = format!("\"{field}\":\"");
    let pos = response.find(&needle)?;
    let rest = &response[pos + needle.len()..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

// ─── 主题 order 测试 ─────────────────────────────────────────────────────────

#[test]
fn themes_list_returns_order() {
    let tmp = format!("themes_order_{}", std::process::id());
    setup_theme_plugin(&tmp, "colors-deepseek", "DeepSeek Colors", "colors", 10);
    setup_theme_plugin(&tmp, "buttons-cloud", "Cloud Buttons", "buttons", 20);
    setup_theme_plugin(&tmp, "chat-apple", "Apple Chat", "chat", 30);

    let mut c = Client::start(&tmp);
    let r = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);
    assert!(r.contains("\"status\":\"ok\""), "initialize: {r}");

    let r = c.send(r#"{"request_id":2,"method":"core.ui.themes.list","params":{}}"#, 2);
    eprintln!("themes.list response: {}", r);
    assert!(r.contains("\"themes\""), "themes.list 响应含 themes: {r}");

    let ids = extract_theme_ids(&r);
    assert!(!ids.is_empty(), "themes 列表不应为空: {r}, ids={ids:?}");

    assert!(ids.contains(&"colors-deepseek".to_string()), "应包含 colors-deepseek: {ids:?}");
    assert!(ids.contains(&"buttons-cloud".to_string()), "应包含 buttons-cloud: {ids:?}");
    assert!(ids.contains(&"chat-apple".to_string()), "应包含 chat-apple: {ids:?}");

    let order_colors = extract_order(&r, "colors-deepseek");
    let order_buttons = extract_order(&r, "buttons-cloud");
    let order_chat = extract_order(&r, "chat-apple");
    assert_eq!(order_colors, 10, "colors-deepseek order 应为 10");
    assert_eq!(order_buttons, 20, "buttons-cloud order 应为 20");
    assert_eq!(order_chat, 30, "chat-apple order 应为 30");

    let expected_order = vec!["colors-deepseek", "buttons-cloud", "chat-apple"];
    assert_eq!(ids, expected_order, "themes 应按 order 升序排列: {ids:?}");

    let _ = fs::remove_dir_all(&tmp);
}

// ─── UI Hook 契约测试 ────────────────────────────────────────────────────────

#[test]
fn hook_register_returns_token() {
    let tmp = format!("hook_register_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(
        r#"{"request_id":2,"method":"core.ui.hook.register","params":{"plugin_id":"tts-plugin","element_type":"button","parent_selector":".chat-bubble","content":"<button>▶</button>"}}"#,
        2,
    );
    eprintln!("hook.register response: {}", r);
    assert!(r.contains("\"token\""), "应返回 token: {r}");
    assert!(r.contains("hook-tts-plugin-"), "token 应含 hook-tts-plugin-: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn hook_list_and_unregister() {
    let tmp = format!("hook_lifecycle_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r1 = c.send(
        r#"{"request_id":2,"method":"core.ui.hook.register","params":{"plugin_id":"p1","element_type":"button","parent_selector":".chat","content":"<b>a</b>"}}"#,
        2,
    );
    let token1: String = parse_json_field(&r1, "token").expect("token1");

    let r2 = c.send(
        r#"{"request_id":3,"method":"core.ui.hook.register","params":{"plugin_id":"p2","element_type":"icon","parent_selector":".sidebar","content":"<i>x</i>"}}"#,
        3,
    );
    let _token2: String = parse_json_field(&r2, "token").expect("token2");

    let r = c.send(r#"{"request_id":4,"method":"core.ui.hook.list","params":{}}"#, 4);
    assert!(r.contains("p1"), "list 应含 p1: {r}");
    assert!(r.contains("p2"), "list 应含 p2: {r}");
    let count = r.matches("\"token\"").count();
    assert_eq!(count, 2, "list 应返回 2 个 hook: {r}");

    let r = c.send(
        &format!(r#"{{"request_id":5,"method":"core.ui.hook.unregister","params":{{"token":"{token1}"}}}}"#),
        5,
    );
    assert!(r.contains("\"found\":true"), "unregister 应返回 true: {r}");

    let r = c.send(r#"{"request_id":6,"method":"core.ui.hook.list","params":{}}"#, 6);
    assert!(!r.contains("p1"), "p1 应被移除: {r}");
    assert!(r.contains("p2"), "p2 仍应存在: {r}");

    let r = c.send(
        &format!(r#"{{"request_id":7,"method":"core.ui.hook.unregister","params":{{"token":"{token1}"}}}}"#),
        7,
    );
    assert!(r.contains("\"found\":false"), "重复注销应返回 false: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

// ─── 配置持久化测试 ──────────────────────────────────────────────────────────

#[test]
fn active_plugins_persistence() {
    let tmp = format!("active_plugins_{}", std::process::id());
    setup_theme_plugin(&tmp, "colors-deepseek", "DeepSeek Colors", "colors", 10);
    setup_theme_plugin(&tmp, "buttons-cloud", "Cloud Buttons", "buttons", 20);

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(
        r#"{"request_id":2,"method":"core.config.set","params":{"activePlugins":["colors-deepseek"]}}"#,
        2,
    );
    assert!(r.contains("\"ok\"") || r.contains("\"status\":\"ok\""), "config.set activePlugins: {r}");

    let r = c.send(r#"{"request_id":3,"method":"core.config.get","params":{"keys":["activePlugins"]}}"#, 3);
    assert!(r.contains("colors-deepseek"), "activePlugins 应包含 colors-deepseek: {r}");
    assert!(!r.contains("buttons-cloud"), "activePlugins 不应包含 buttons-cloud: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn theme_get_returns_order() {
    let tmp = format!("theme_get_order_{}", std::process::id());
    setup_theme_plugin(&tmp, "chat-apple", "Apple Chat", "chat", 30);

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let r = c.send(r#"{"request_id":2,"method":"core.ui.themes.get","params":{"id":"chat-apple"}}"#, 2);
    eprintln!("themes.get response: {}", r);
    assert!(r.contains("\"order\":30"), "themes.get 应返回 order=30: {r}");
    assert!(r.contains("\"name\":\"Apple Chat\""), "themes.get 应返回 name: {r}");
    assert!(r.contains("\"plugin_id\":\"chat-apple\""), "themes.get 应返回 plugin_id: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

// ─── core.plugin.rpc relay 测试 ─────────────────────────────────────────────

#[test]
fn plugin_rpc_relay_works_for_non_sidecar() {
    let tmp = format!("rpc_relay_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // 查询不存在的插件：应返回 rpc_available:true + relay:true
    let r = c.send(
        r#"{"request_id":2,"method":"core.plugin.rpc","params":{"plugin_id":"nonexistent","method":"ping","relay":false}}"#,
        2,
    );
    eprintln!("plugin.rpc info response: {}", r);
    assert!(r.contains("\"rpc_available\":true"), "rpc_available 应为 true: {r}");
    assert!(r.contains("\"relay\":true"), "relay 应为 true: {r}");
    assert!(!r.contains("\"rpc_available\":false"), "不应再返回 rpc_available:false: {r}");

    // relay 模式：通过宿主代理调用 ping
    let r = c.send(
        r#"{"request_id":3,"method":"core.plugin.rpc","params":{"plugin_id":"nonexistent","method":"ping","relay":true}}"#,
        3,
    );
    eprintln!("plugin.rpc relay response: {}", r);
    assert!(r.contains("\"pong\":true"), "relay ping 应返回 pong:true: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn plugin_rpc_relay_config_all() {
    let tmp = format!("rpc_relay_config_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // 为 host 命名空间写入一条配置，供 relay 读取。
    let _ = c.send(
        r#"{"request_id":2,"method":"core.config.ns.set","params":{"plugin_id":"host","relayedKey":"relayed-val"}}"#,
        2,
    );

    // 通过 relay 调用 core.config.all（插件侧命名空间语义）
    let r = c.send(
        r#"{"request_id":3,"method":"core.plugin.rpc","params":{"plugin_id":"host","method":"core.config.all","relay":true}}"#,
        3,
    );
    eprintln!("plugin.rpc config.all response: {}", r);
    assert!(r.contains("\"value\""), "relay core.config.all 应返回 value 字段: {r}");

    let _ = fs::remove_dir_all(&tmp);
}
