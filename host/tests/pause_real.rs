//! M3 集成测试：pause/resume 真实软暂停语义。
//!
//! 覆盖：
//! 1. pause(plugin_id) → 服务/事件/直调全部冻结（查询隐藏、派发跳过、resolve 报错）；
//! 2. 暂停提供者 → 消费者 readiness 变 missing（动态能力协调）；
//! 3. resume → 全部恢复；
//! 4. 无 plugin_id 的旧式 pause 保持兼容（active 计数）。
//!
//! 说明：测试插件以 python 形态声明（若本机无 python，spawn 会失败，但**注册**（services/
//! subscribes/depends 索引）在拉起前完成 —— 因此如下断言不依赖真实进程是否在跑。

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

fn setup_plugin(area: &str, plugin_id: &str, manifest: &str) -> PathBuf {
    let plugin_dir = PathBuf::from(area).join("plugins").join(plugin_id);
    fs::create_dir_all(&plugin_dir).unwrap();
    fs::write(plugin_dir.join("manifest.json"), manifest).unwrap();
    fs::write(PathBuf::from(area).join("plugins").join(format!("{plugin_id}.enabled")), "").unwrap();
    plugin_dir
}

/// 提供者：提供 core.store 服务 + 订阅 core.session.start。
fn provider_manifest() -> String {
    r#"{"id":"provider-a","name":"Provider A","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "provides":[{"name":"core.store","version":"1.0"}],
        "subscribes":[{"topic":"core.session.start","method":"on_start"}]}"#.to_string()
}

/// 消费者：依赖 provider-a。
fn consumer_manifest() -> String {
    r#"{"id":"consumer-a","name":"Consumer A","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}"},
        "depends":["provider-a"]}"#.to_string()
}

#[test]
fn soft_pause_freezes_events_hides_contributions_and_breaks_readiness() {
    let tmp = format!("pause_real_{}", std::process::id());
    setup_plugin(&tmp, "provider-a", &provider_manifest());
    setup_plugin(&tmp, "consumer-a", &consumer_manifest());

    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // 初始状态：服务可见。
    let r = c.send(r#"{"request_id":2,"method":"core.runtime.services","params":{}}"#, 2);
    assert!(r.contains("core.store"), "初始 services 应含 core.store: {r}");

    // 事件派发：provider-a 在派发结果里。
    let r = c.send(r#"{"request_id":3,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#, 3);
    assert!(r.contains("provider-a"), "初始派发应含 provider-a: {r}");

    // 就绪：consumer-a 依赖可见 → ready。
    let r = c.send(r#"{"request_id":4,"method":"core.runtime.readiness","params":{}}"#, 4);
    assert!(r.contains("\"consumer-a\""), "readiness 应含 consumer-a: {r}");
    let normalized = r.replace(' ', "");
    let consumer_seg = normalized.split("consumer-a").nth(1).unwrap_or("");
    assert!(consumer_seg.contains("\"ready\":true"), "consumer 初始应就绪: {consumer_seg}");

    // ★ pause provider-a：真实软暂停。
    let r = c.send(r#"{"request_id":5,"method":"pause","params":{"plugin_id":"provider-a"}}"#, 5);
    assert!(r.contains("\"paused\":true"), "pause 应返回 paused:true: {r}");

    // 服务被隐藏。
    let r = c.send(r#"{"request_id":6,"method":"core.runtime.services","params":{}}"#, 6);
    assert!(!r.contains("core.store"), "pause 后服务应隐藏: {r}");

    // 事件派发不再含 provider-a（冻结）。
    let r = c.send(r#"{"request_id":7,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#, 7);
    assert!(!r.contains("provider-a"), "pause 后事件派发应跳过 provider-a: {r}");

    // 直调门禁：resolve 报"已暂停"。
    let r = c.send(r#"{"request_id":8,"method":"core.plugin.service.resolve","params":{"name":"core.store"}}"#, 8);
    assert!(r.contains("已暂停"), "resolve 应报已暂停: {r}");

    // sidecars 健康度带 paused 标记。
    let r = c.send(r#"{"request_id":9,"method":"core.runtime.sidecars","params":{}}"#, 9);
    if r.contains("provider-a") {
        let seg = r[r.find("provider-a").unwrap()..].to_string();
        assert!(seg.contains("\"paused\":true"), "sidecar 应带 paused:true: {seg}");
    }

    // 动态就绪：consumer-a 的依赖缺失（提供者暂停 → 不可见）。
    let r = c.send(r#"{"request_id":10,"method":"core.runtime.readiness","params":{}}"#, 10);
    let normalized = r.replace(' ', "");
    assert!(normalized.contains("\"consumer-a\""), "readiness 应含 consumer-a: {r}");
    let consumer_seg = normalized.split("consumer-a").nth(1).unwrap_or("");
    assert!(consumer_seg.contains("\"ready\":false"), "暂停提供者后 consumer 应未就绪: {consumer_seg}");
    assert!(consumer_seg.contains("未就绪或已暂停"), "缺依赖原因应可定位: {consumer_seg}");

    // ★ resume：一切恢复。
    let r = c.send(r#"{"request_id":11,"method":"resume","params":{"plugin_id":"provider-a"}}"#, 11);
    assert!(r.contains("\"paused\":false"), "resume 应返回 paused:false: {r}");

    let r = c.send(r#"{"request_id":12,"method":"core.runtime.services","params":{}}"#, 12);
    assert!(r.contains("core.store"), "resume 后服务应恢复: {r}");

    let r = c.send(r#"{"request_id":13,"method":"event","params":{"topic":"core.session.start","payload":{}}}"#, 13);
    assert!(r.contains("provider-a"), "resume 后事件派发应恢复 provider-a: {r}");

    // 不存在的插件：如实报错，不假装成功。
    let r = c.send(r#"{"request_id":14,"method":"pause","params":{"plugin_id":"no-such"}}"#, 14);
    assert!(r.contains("不存在或未启用"), "pause 未安装插件应如实报错: {r}");

    let _ = fs::remove_dir_all(&tmp);
}

#[test]
fn legacy_pause_without_plugin_id_stays_compatible() {
    let tmp = format!("pause_legacy_{}", std::process::id());
    let mut c = Client::start(&tmp);
    let _ = c.send(r#"{"request_id":1,"method":"initialize","params":{}}"#, 1);

    // 旧协议：不带 plugin_id 的 pause/resume 仍返回 active 计数。
    let r = c.send(r#"{"request_id":2,"method":"pause","params":{}}"#, 2);
    assert!(r.contains("\"active\""), "旧式 pause 应返回 active: {r}");
    let r = c.send(r#"{"request_id":3,"method":"resume","params":{}}"#, 3);
    assert!(r.contains("\"active\""), "旧式 resume 应返回 active: {r}");

    let _ = fs::remove_dir_all(&tmp);
}