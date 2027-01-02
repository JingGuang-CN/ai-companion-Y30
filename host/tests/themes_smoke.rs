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

fn setup_theme_plugin(area: &str, plugin_id: &str, name: &str, layer: &str, order: u64) -> PathBuf {
    let plugin_dir = PathBuf::from(area).join("plugins").join(plugin_id);
    fs::create_dir_all(&plugin_dir).unwrap();
    let manifest = format!(
        "{{\"id\":\"{plugin_id}\",\"name\":\"{name}\",\"version\":\"1.0.0\",\"kind\":\"resource\",\"theme\":{{\"name\":\"{name}\",\"layer\":\"{layer}\",\"order\":{order}}}}}",
    );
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

fn extract_theme_ids(response: &str) -> Vec<String> {
    let start = response.find("\"themes\"").expect("未找到 themes 键");
    let bracket = response[start..].find('[').expect("未找到 [");
    let inner_end = response[start + bracket + 1..].find(']').expect("未找到 ]");
    let inner = &response[start + bracket + 1..start + bracket + 1 + inner_end];
    let mut ids = Vec::new();
    let needle = "\"id\":";
    let mut search = inner;
    while let Some(position) = search.find(needle) {
        let rest_text = &search[position + needle.len()..];
        if let Some(q1) = rest_text.find('"') {
            if let Some(q2) = rest_text[q1 + 1..].find('"') {
                ids.push(rest_text[q1 + 1..q1 + 1 + q2].to_string());
                search = &rest_text[q1 + 1 + q2 + 1..];
                continue;
            }
        }
        break;
    }
    ids
}

fn extract_order(response: &str, plugin_id: &str) -> i64 {
    let needle_id = format!("\"id\":\"{plugin_id}\"");
    let position = response.find(&needle_id).unwrap_or(0);
    if position == 0 && !response.contains(&needle_id) {
        return 0;
    }
    let rest_text = &response[position..];
    if let Some(order_start) = rest_text.find("\"order\":") {
        let value = &rest_text[order_start + 8..];
        let num_end = value
            .find(|client: char| !client.is_ascii_digit() && client != '-')
            .unwrap_or(value.len());
        value[..num_end].parse::<i64>().unwrap_or(0)
    } else {
        0
    }
}

fn parse_json_field(response: &str, field: &str) -> Option<String> {
    let needle = format!("\"{field}\":\"");
    let position = response.find(&needle)?;
    let rest_text = &response[position + needle.len()..];
    let end_position = rest_text.find('"')?;
    Some(rest_text[..end_position].to_string())
}

#[test]
fn themes_list_returns_order() {
    let temp_area = format!("themes_order_{}", std::process::id());
    setup_theme_plugin(
        &temp_area,
        "colors-deepseek",
        "DeepSeek Colors",
        "colors",
        10,
    );
    setup_theme_plugin(&temp_area, "buttons-cloud", "Cloud Buttons", "buttons", 20);
    setup_theme_plugin(&temp_area, "chat-apple", "Apple Chat", "chat", 30);

    let mut client = Client::start(&temp_area);
    let response = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);
    assert!(
        response.contains("\"status\":\"ok\""),
        "initialize: {response}"
    );

    let response = client.send(
        r#"{"request_id":2,"method":"core.ui.themes.list","params":{}}"#,
        2,
    );
    eprintln!("themes.list response: {}", response);
    assert!(
        response.contains("\"themes\""),
        "themes.list 响应含 themes: {response}"
    );

    let ids = extract_theme_ids(&response);
    assert!(
        !ids.is_empty(),
        "themes 列表不应为空: {response}, ids={ids:?}"
    );

    assert!(
        ids.contains(&"colors-deepseek".to_string()),
        "应包含 colors-deepseek: {ids:?}"
    );
    assert!(
        ids.contains(&"buttons-cloud".to_string()),
        "应包含 buttons-cloud: {ids:?}"
    );
    assert!(
        ids.contains(&"chat-apple".to_string()),
        "应包含 chat-apple: {ids:?}"
    );

    let order_colors = extract_order(&response, "colors-deepseek");
    let order_buttons = extract_order(&response, "buttons-cloud");
    let order_chat = extract_order(&response, "chat-apple");
    assert_eq!(order_colors, 10, "colors-deepseek order 应为 10");
    assert_eq!(order_buttons, 20, "buttons-cloud order 应为 20");
    assert_eq!(order_chat, 30, "chat-apple order 应为 30");

    let expected_order = vec!["colors-deepseek", "buttons-cloud", "chat-apple"];
    assert_eq!(ids, expected_order, "themes 应按 order 升序排列: {ids:?}");

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn hook_register_returns_token() {
    let temp_area = format!("hook_register_{}", std::process::id());
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.ui.hook.register","params":{"plugin_id":"tts-plugin","element_type":"button","parent_selector":".chat-bubble","content":"<button>▶</button>"}}"#,
        2,
    );
    eprintln!("hook.register response: {}", response);
    assert!(response.contains("\"token\""), "应返回 token: {response}");
    assert!(
        response.contains("hook-tts-plugin-"),
        "token 应含 hook-tts-plugin-: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn hook_list_and_unregister() {
    let temp_area = format!("hook_lifecycle_{}", std::process::id());
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response1 = client.send(
        r#"{"request_id":2,"method":"core.ui.hook.register","params":{"plugin_id":"p1","element_type":"button","parent_selector":".chat","content":"<b>a</b>"}}"#,
        2,
    );
    let token1: String = parse_json_field(&response1, "token").expect("token1");

    let response2 = client.send(
        r#"{"request_id":3,"method":"core.ui.hook.register","params":{"plugin_id":"p2","element_type":"icon","parent_selector":".sidebar","content":"<i>x</i>"}}"#,
        3,
    );
    let _token2: String = parse_json_field(&response2, "token").expect("token2");

    let response = client.send(
        r#"{"request_id":4,"method":"core.ui.hook.list","params":{}}"#,
        4,
    );
    assert!(response.contains("p1"), "list 应含 p1: {response}");
    assert!(response.contains("p2"), "list 应含 p2: {response}");
    let count = response.matches("\"token\"").count();
    assert_eq!(count, 2, "list 应返回 2 个 hook: {response}");

    let response = client.send(
        &format!(r#"{{"request_id":5,"method":"core.ui.hook.unregister","params":{{"token":"{token1}"}}}}"#),
        5,
    );
    assert!(
        response.contains("\"found\":true"),
        "unregister 应返回 true: {response}"
    );

    let response = client.send(
        r#"{"request_id":6,"method":"core.ui.hook.list","params":{}}"#,
        6,
    );
    assert!(!response.contains("p1"), "p1 应被移除: {response}");
    assert!(response.contains("p2"), "p2 仍应存在: {response}");

    let response = client.send(
        &format!(r#"{{"request_id":7,"method":"core.ui.hook.unregister","params":{{"token":"{token1}"}}}}"#),
        7,
    );
    assert!(
        response.contains("\"found\":false"),
        "重复注销应返回 false: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn active_plugins_persistence() {
    let temp_area = format!("active_plugins_{}", std::process::id());
    setup_theme_plugin(
        &temp_area,
        "colors-deepseek",
        "DeepSeek Colors",
        "colors",
        10,
    );
    setup_theme_plugin(&temp_area, "buttons-cloud", "Cloud Buttons", "buttons", 20);

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.config.set","params":{"activePlugins":["colors-deepseek"]}}"#,
        2,
    );
    assert!(
        response.contains("\"ok\"") || response.contains("\"status\":\"ok\""),
        "config.set activePlugins: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.config.get","params":{"keys":["activePlugins"]}}"#,
        3,
    );
    assert!(
        response.contains("colors-deepseek"),
        "activePlugins 应包含 colors-deepseek: {response}"
    );
    assert!(
        !response.contains("buttons-cloud"),
        "activePlugins 不应包含 buttons-cloud: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn theme_get_returns_order() {
    let temp_area = format!("theme_get_order_{}", std::process::id());
    setup_theme_plugin(&temp_area, "chat-apple", "Apple Chat", "chat", 30);

    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.ui.themes.get","params":{"id":"chat-apple"}}"#,
        2,
    );
    eprintln!("themes.get response: {}", response);
    assert!(
        response.contains("\"order\":30"),
        "themes.get 应返回 order=30: {response}"
    );
    assert!(
        response.contains("\"name\":\"Apple Chat\""),
        "themes.get 应返回 name: {response}"
    );
    assert!(
        response.contains("\"plugin_id\":\"chat-apple\""),
        "themes.get 应返回 plugin_id: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn plugin_rpc_relay_works_for_non_sidecar() {
    let temp_area = format!("rpc_relay_{}", std::process::id());
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let response = client.send(
        r#"{"request_id":2,"method":"core.plugin.rpc","params":{"plugin_id":"nonexistent","method":"ping","relay":false}}"#,
        2,
    );
    eprintln!("plugin.rpc info response: {}", response);
    assert!(
        response.contains("\"rpc_available\":true"),
        "rpc_available 应为 true: {response}"
    );
    assert!(
        response.contains("\"relay\":true"),
        "relay 应为 true: {response}"
    );
    assert!(
        !response.contains("\"rpc_available\":false"),
        "不应再返回 rpc_available:false: {response}"
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.plugin.rpc","params":{"plugin_id":"nonexistent","method":"ping","relay":true}}"#,
        3,
    );
    eprintln!("plugin.rpc relay response: {}", response);
    assert!(
        response.contains("\"pong\":true"),
        "relay ping 应返回 pong:true: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}

#[test]
fn plugin_rpc_relay_config_all() {
    let temp_area = format!("rpc_relay_config_{}", std::process::id());
    let mut client = Client::start(&temp_area);
    let _ = client.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    let _ = client.send(
        r#"{"request_id":2,"method":"core.config.ns.set","params":{"plugin_id":"host","relayedKey":"relayed-val"}}"#,
        2,
    );

    let response = client.send(
        r#"{"request_id":3,"method":"core.plugin.rpc","params":{"plugin_id":"host","method":"core.config.all","relay":true}}"#,
        3,
    );
    eprintln!("plugin.rpc config.all response: {}", response);
    assert!(
        response.contains("\"value\""),
        "relay core.config.all 应返回 value 字段: {response}"
    );

    let _ = fs::remove_dir_all(&temp_area);
}
