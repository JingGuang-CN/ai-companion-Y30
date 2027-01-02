use yoruprism_host::json::parse;
use yoruprism_host::plugin_runtime::{allowed_slots, validate_manifest, PluginManifest};

fn manifest(json: &str) -> PluginManifest {
    let value = parse(json).expect("JSON 应可解析");
    PluginManifest::from_value(&value).expect("manifest 应可解析")
}

#[test]
fn valid_python_manifest_passes() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P One","version":"1.0.0","kind":"python",
        "runtime":{"command":"{runtime:python}","args":["{PLUGIN_DIR}/main.py"]}
    }"#,
    );
    assert!(
        validate_manifest(&parsed_manifest).is_empty(),
        "合法 python 清单不应有错误: {:?}",
        validate_manifest(&parsed_manifest)
    );
}

#[test]
fn custom_slot_declared_in_ui_slots_passes() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"slots":["my-panel"],"entries":[
            {"id":"e1","slot":"my-panel","order":0,"kind":"panel","title":"T","service":"s","method":"m"}
        ]}
    }"#,
    );
    assert!(
        validate_manifest(&parsed_manifest).is_empty(),
        "{:?}",
        validate_manifest(&parsed_manifest)
    );
    let allowed = allowed_slots(&parsed_manifest);
    assert!(allowed.contains(&"background".to_string()));
    assert!(allowed.contains(&"float".to_string()));
    assert!(allowed.contains(&"my-panel".to_string()));
}

#[test]
fn permission_ui_slot_declared_passes() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python",
        "runtime":{"command":"x"},
        "ui":{"slots":["home-control"]},
        "permissions":[{"type":"ui_slot","slot":"home-control"}]
    }"#,
    );
    assert!(
        validate_manifest(&parsed_manifest).is_empty(),
        "{:?}",
        validate_manifest(&parsed_manifest)
    );
}

#[test]
fn resource_plugin_without_runtime_command_passes() {
    let parsed_manifest = manifest(
        r#"{
        "id":"res","name":"Res","version":"1.0.0","kind":"resource",
        "runtime":{"command":null,"args":[],"env":{}}
    }"#,
    );
    assert!(
        validate_manifest(&parsed_manifest).is_empty(),
        "{:?}",
        validate_manifest(&parsed_manifest)
    );
}

#[test]
fn missing_name_or_version_errors() {
    let parsed_manifest =
        manifest(r#"{"id":"p1","version":"1.0.0","kind":"python","runtime":{"command":"x"}}"#);
    let errors = validate_manifest(&parsed_manifest);
    assert!(errors.iter().any(|e| e.contains("name")), "{errors:?}");
}

#[test]
fn execution_kind_without_runtime_command_errors() {
    let parsed_manifest = manifest(r#"{"id":"p1","name":"P","version":"1.0.0","kind":"python"}"#);
    let errors = validate_manifest(&parsed_manifest);
    assert!(
        errors.iter().any(|e| e.contains("runtime.command")),
        "{errors:?}"
    );
}

#[test]
fn custom_slot_undeclared_fails_with_guidance() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"entries":[
            {"id":"e1","slot":"my-panel","order":0,"kind":"panel","title":"T","service":"s","method":"m"}
        ]}
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(
        errors.iter().any(|e| e.contains("ui.slots")),
        "应引导声明 ui.slots: {errors:?}"
    );
}

#[test]
fn permission_ui_slot_undeclared_fails() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python",
        "runtime":{"command":"x"},
        "permissions":[{"type":"ui_slot","slot":"mystery-zone"}]
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(
        errors
            .iter()
            .any(|e| e.contains("ui_slot") && e.contains("ui.slots")),
        "{errors:?}"
    );
}

#[test]
fn duplicate_entry_id_fails() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "ui":{"entries":[
            {"id":"e1","slot":"background","order":0,"kind":"panel","title":"A","service":"s","method":"m"},
            {"id":"e1","slot":"float","order":1,"kind":"panel","title":"B","service":"s","method":"m"}
        ]}
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(errors.iter().any(|e| e.contains("重复")), "{errors:?}");
}

#[test]
fn subscribe_missing_method_fails() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "subscribes":[{"topic":"core.session.start"}]
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(errors.iter().any(|e| e.contains("method")), "{errors:?}");
}

#[test]
fn content_decl_with_empty_html_fails() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "content":[{"id":"c1","anchor":"sidebar.top","html":""}]
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(errors.iter().any(|e| e.contains("html")), "{errors:?}");
}

#[test]
fn content_decl_valid_passes() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"python","runtime":{"command":"x"},
        "content":[{"id":"c1","anchor":"my.custom.zone","order":3,"title":"T","html":"<div>x</div>"}]
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(errors.is_empty(), "合法 content 不应报错: {errors:?}");
    assert_eq!(parsed_manifest.content.len(), 1);
    assert_eq!(parsed_manifest.content[0].anchor, "my.custom.zone");
    assert_eq!(parsed_manifest.content[0].order, 3);
}

#[test]
fn theme_without_name_fails() {
    let parsed_manifest = manifest(
        r#"{
        "id":"p1","name":"P","version":"1.0.0","kind":"resource",
        "theme":{"description":"no name"}
    }"#,
    );
    let errors = validate_manifest(&parsed_manifest);
    assert!(
        errors.iter().any(|e| e.contains("theme.name")),
        "{errors:?}"
    );
}

#[test]
fn unknown_kind_is_rejected_not_silently_python() {
    let value =
        parse(r#"{"id":"p1","name":"P","version":"1.0.0","kind":"klingon"}"#).expect("JSON");
    let result = PluginManifest::from_value(&value);
    assert!(
        result.is_err(),
        "未知 kind 必须拒绝解析，而非静默回退: {result:?}"
    );
    let message = result.unwrap_err();
    assert!(
        message.contains("未知插件形态"),
        "错误信息应可定位: {message}"
    );
}

#[test]
fn known_kinds_all_parse() {
    for kind in ["python", "js", "rust", "wasm", "resource"] {
        let value = parse(&format!(
            r#"{{"id":"p1","name":"P","version":"1.0.0","kind":"{kind}"}}"#
        ))
        .expect("JSON");
        assert!(
            PluginManifest::from_value(&value).is_ok(),
            "kind={kind} 应可解析"
        );
    }
}

#[test]
fn enabled_flag_matches_dirname_when_id_differs() {
    use yoruprism_host::plugins::PluginRegistry;

    let area = std::env::temp_dir().join(format!("yoruprism_enabled_{}", std::process::id()));
    let _ = std::fs::create_dir_all(area.join("plugins").join("config-demo"));
    std::fs::write(
        area.join("plugins").join("config-demo").join("manifest.json"),
        r#"{"id":"com.yoruprism.demo.config","name":"C","version":"1.0.0","kind":"python","runtime":{"command":"x"}}"#,
    ).unwrap();
    std::fs::write(area.join("plugins").join("config-demo.enabled"), "").unwrap();

    let mut registry = PluginRegistry::new(&area.to_string_lossy());
    let descs = registry.list_descriptors();
    let descriptor = descs
        .iter()
        .find(|descriptor| descriptor.manifest.id == "com.yoruprism.demo.config")
        .expect("应能扫到 config-demo");
    assert!(
        descriptor.enabled,
        "id≠目录名时，目录名标志也应视为启用（否则被静默禁用）"
    );

    registry
        .set_enabled("com.yoruprism.demo.config", false)
        .unwrap();
    let descs2 = registry.list_descriptors();
    let second_descriptor = descs2
        .iter()
        .find(|descriptor| descriptor.manifest.id == "com.yoruprism.demo.config")
        .unwrap();
    assert!(!second_descriptor.enabled, "停用后不应残留启用标志");

    let _ = std::fs::remove_dir_all(&area);
}
