//! M1 回归测试：manifest 结构化校验 + 槽位事实源 + kind 从严解析。
//!
//! 原则：校验器绝不静默回退/静默接受残缺清单；同时不得误伤现有合法插件形态
//! （自定义槽位在 ui.slots 声明即合法 —— live2d-panel / home-control 等已是事实）。

use y30_host::json::parse;
use y30_host::plugin_runtime::{PluginManifest, allowed_slots, validate_manifest};

fn manifest(json: &str) -> PluginManifest {
    let v = parse(json).expect("JSON 应可解析");
    PluginManifest::from_value(&v).expect("manifest 应可解析")
}

// ─── 合法形态：不该被误伤 ────────────────────────────────────────────────────

#[test]
fn valid_python_manifest_passes() {
    let m = manifest(r#"{
        "id":"p1","name":"P One","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}","args":["{PLUGIN_DIR}/main.py"]}
    }"#);
    assert!(validate_manifest(&m).is_empty(), "合法 python 清单不应有错误: {:?}", validate_manifest(&m));
}

#[test]
fn custom_slot_declared_in_ui_slots_passes() {
    // live2d-sample / smart-home / image-renderer 都依赖这种写法。
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"slots":["my-panel"],"entries":[
            {"id":"e1","slot":"my-panel","order":0,"kind":"panel","title":"T","service":"s","method":"m"}
        ]}
    }"#);
    assert!(validate_manifest(&m).is_empty(), "{:?}", validate_manifest(&m));
    // 允许集合 = 已知槽位 + 声明槽位
    let allowed = allowed_slots(&m);
    assert!(allowed.contains(&"background".to_string()));
    assert!(allowed.contains(&"float".to_string()));
    assert!(allowed.contains(&"my-panel".to_string()));
}

#[test]
fn permission_ui_slot_declared_passes() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python",
        "runtime":{"command":"x"},
        "ui":{"slots":["home-control"]},
        "permissions":[{"type":"ui_slot","slot":"home-control"}]
    }"#);
    assert!(validate_manifest(&m).is_empty(), "{:?}", validate_manifest(&m));
}

#[test]
fn resource_plugin_without_runtime_command_passes() {
    // 与 resource-live2d-sdk 等价：resource 形态不要求可执行入口。
    let m = manifest(r#"{
        "id":"res","name":"Res","version":"1.0.0","kind":"resource",
        "runtime":{"command":null,"args":[],"env":{}}
    }"#);
    assert!(validate_manifest(&m).is_empty(), "{:?}", validate_manifest(&m));
}

// ─── 非法形态：必须如实报错 ──────────────────────────────────────────────────

#[test]
fn missing_name_or_version_errors() {
    let m = manifest(r#"{"id":"p1","version":"1.0.0","kind":"python","runtime":{"command":"x"}}"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("name")), "{errors:?}");
}

#[test]
fn execution_kind_without_runtime_command_errors() {
    // python 形态没有 runtime.command —— 合法清单绝不能这样（无从拉起）。
    let m = manifest(r#"{"id":"p1","name":"P","version":"1.0.0","kind":"python"}"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("runtime.command")), "{errors:?}");
}

#[test]
fn custom_slot_undeclared_fails_with_guidance() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"entries":[
            {"id":"e1","slot":"my-panel","order":0,"kind":"panel","title":"T","service":"s","method":"m"}
        ]}
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("ui.slots")), "应引导声明 ui.slots: {errors:?}");
}

#[test]
fn permission_ui_slot_undeclared_fails() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python",
        "runtime":{"command":"x"},
        "permissions":[{"type":"ui_slot","slot":"mystery-zone"}]
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("ui_slot") && e.contains("ui.slots")), "{errors:?}");
}

#[test]
fn duplicate_entry_id_fails() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"entries":[
            {"id":"e1","slot":"background","order":0,"kind":"panel","title":"A","service":"s","method":"m"},
            {"id":"e1","slot":"float","order":1,"kind":"panel","title":"B","service":"s","method":"m"}
        ]}
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("重复")), "{errors:?}");
}

#[test]
fn subscribe_missing_method_fails() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "subscribes":[{"topic":"core.session.start"}]
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("method")), "{errors:?}");
}

#[test]
fn content_decl_with_empty_html_fails() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "content":[{"id":"c1","anchor":"sidebar.top","html":""}]
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("html")), "{errors:?}");
}

#[test]
fn content_decl_valid_passes() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "content":[{"id":"c1","anchor":"my.custom.zone","order":3,"title":"T","html":"<div>x</div>"}]
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.is_empty(), "合法 content 不应报错: {errors:?}");
    // 自定义锚点自由声明，不被拒绝。
    assert_eq!(m.content.len(), 1);
    assert_eq!(m.content[0].anchor, "my.custom.zone");
    assert_eq!(m.content[0].order, 3);
}

#[test]
fn theme_without_name_fails() {
    let m = manifest(r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "theme":{"description":"no name"}
    }"#);
    let errors = validate_manifest(&m);
    assert!(errors.iter().any(|e| e.contains("theme.name")), "{errors:?}");
}

// ─── 解析层从严：未知 kind 不再静默回退 Python ──────────────────────────────

#[test]
fn unknown_kind_is_rejected_not_silently_python() {
    let v = parse(r#"{"id":"p1","name":"P","version":"1.0.0","kind":"klingon"}"#).expect("JSON");
    let res = PluginManifest::from_value(&v);
    assert!(res.is_err(), "未知 kind 必须拒绝解析，而非静默回退: {res:?}");
    let msg = res.unwrap_err();
    assert!(msg.contains("未知插件形态"), "错误信息应可定位: {msg}");
}

#[test]
fn known_kinds_all_parse() {
    for kind in ["python", "js", "rust", "wasm", "resource"] {
        let v = parse(&format!(
            r#"{{"id":"p1","name":"P","version":"1.0.0","kind":"{kind}"}}"#
        )).expect("JSON");
        assert!(PluginManifest::from_value(&v).is_ok(), "kind={kind} 应可解析");
    }
}

// ─── 启停标志：id ≠ 目录名不得被静默禁用（修复历史样例坑） ────────────────────

#[test]
fn enabled_flag_matches_dirname_when_id_differs() {
    use std::path::PathBuf;
    use y30_host::plugins::PluginRegistry;

    let area = std::env::temp_dir().join(format!("y30_enabled_{}", std::process::id()));
    let _ = std::fs::create_dir_all(area.join("plugins").join("config-demo"));
    // 目录名 config-demo，但 manifest id 是 com.y30.demo.config。
    std::fs::write(
        area.join("plugins").join("config-demo").join("manifest.json"),
        r#"{"id":"com.y30.demo.config","name":"C","version":"1.0.0","kind":"python","runtime":{"command":"x"}}"#,
    ).unwrap();
    // 标志按目录短名命名（历史样例的命名方式）。
    std::fs::write(area.join("plugins").join("config-demo.enabled"), "").unwrap();

    let mut reg = PluginRegistry::new(&area.to_string_lossy());
    let descs = reg.list_descriptors();
    let d = descs.iter().find(|d| d.manifest.id == "com.y30.demo.config").expect("应能扫到 config-demo");
    assert!(d.enabled, "id≠目录名时，目录名标志也应视为启用（否则被静默禁用）");

    // 停用：两种命名标志都要清掉，否则下次又判成启用。
    reg.set_enabled("com.y30.demo.config", false).unwrap();
    let descs2 = reg.list_descriptors();
    let d2 = descs2.iter().find(|d| d.manifest.id == "com.y30.demo.config").unwrap();
    assert!(!d2.enabled, "停用后不应残留启用标志");

    let _ = std::fs::remove_dir_all(&area);
}