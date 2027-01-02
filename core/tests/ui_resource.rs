use yoruprism_core::seams::activation::PluginActivation;
use yoruprism_core::seams::identity::ActivationId;
use yoruprism_core::seams::registry::Registry;
use yoruprism_core::seams::resource::ResourceRegistry;
use yoruprism_core::seams::ui::{Overlay, UiEntry, UiSlotRegistry};

#[test]
fn ui_claim_entry_and_query() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    ui.claim_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "Test Entry".into(),
            page_id: "test.page".into(),
            renderer: None,
        },
    )
    .unwrap();

    let entries = ui.entries_in("core.chat");
    assert_eq!(entries.len(), 1);
    assert_eq!(entries[0].page_id, "test.page");
    assert_eq!(entries[0].title, "Test Entry");
}

#[test]
fn ui_duplicate_entry_rejected() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());
    let mut activation1 = PluginActivation::new(ActivationId(1), "plugin-1");
    let mut activation2 = PluginActivation::new(ActivationId(2), "plugin-2");

    ui.claim_entry(
        &mut activation1,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "Entry 1".into(),
            page_id: "shared.page".into(),
            renderer: None,
        },
    )
    .unwrap();

    let result = ui.claim_entry(
        &mut activation2,
        UiEntry {
            slot: "core.chat".into(),
            order: 20,
            title: "Entry 2".into(),
            page_id: "shared.page".into(),
            renderer: None,
        },
    );

    assert!(result.is_err());
}

#[test]
fn ui_dispose_removes_entry() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    ui.claim_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "Test Entry".into(),
            page_id: "test.page".into(),
            renderer: None,
        },
    )
    .unwrap();

    assert_eq!(ui.entries_in("core.chat").len(), 1);

    ui.dispose(&mut activation);
    assert_eq!(ui.entries_in("core.chat").len(), 0);
}

#[test]
fn ui_entries_sorted_by_order() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    ui.claim_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 30,
            title: "Third".into(),
            page_id: "page.3".into(),
            renderer: None,
        },
    )
    .unwrap();

    ui.claim_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 10,
            title: "First".into(),
            page_id: "page.1".into(),
            renderer: None,
        },
    )
    .unwrap();

    ui.claim_entry(
        &mut activation,
        UiEntry {
            slot: "core.chat".into(),
            order: 20,
            title: "Second".into(),
            page_id: "page.2".into(),
            renderer: None,
        },
    )
    .unwrap();

    let entries = ui.entries_in("core.chat");
    assert_eq!(entries.len(), 3);
    assert_eq!(entries[0].order, 10);
    assert_eq!(entries[1].order, 20);
    assert_eq!(entries[2].order, 30);
}

#[test]
fn ui_overlay_claim_and_query() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    ui.claim_overlay(
        &mut activation,
        Overlay {
            slot: "background".into(),
            order: 10,
            overlay_id: "test.bg".into(),
            content: "<div>Background</div>".into(),
        },
    )
    .unwrap();

    let overlays = ui.overlays_in("background");
    assert_eq!(overlays.len(), 1);
    assert_eq!(overlays[0].overlay_id, "test.bg");
}

#[test]
fn ui_slots_list() {
    let registry = Registry::new_shared();
    let ui = UiSlotRegistry::new(registry.clone());

    let slots = ui.slots();
    assert!(slots.contains(&"core.chat".to_string()));
    assert!(slots.contains(&"core.theme".to_string()));
    assert!(slots.contains(&"background".to_string()));
}

#[test]
fn resource_register_service() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_service(&mut activation, "core.store", "Core store service")
        .unwrap();

    let services = resources.services();
    assert_eq!(services.len(), 1);
    assert_eq!(services[0].target, "core.store");
    assert_eq!(services[0].note, "Core store service");
}

#[test]
fn resource_register_prompt() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_prompt(
            &mut activation,
            "system.prompt",
            "System prompt contribution",
        )
        .unwrap();

    let prompts = resources.prompts();
    assert_eq!(prompts.len(), 1);
    assert_eq!(prompts[0].target, "system.prompt");
}

#[test]
fn resource_register_parser() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_parser(&mut activation, "markdown.ext", "Extended markdown parser")
        .unwrap();

    let parsers = resources.parsers();
    assert_eq!(parsers.len(), 1);
    assert_eq!(parsers[0].target, "markdown.ext");
}

#[test]
fn resource_register_event() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_event(
            &mut activation,
            "chat.after_response",
            "After response handler",
        )
        .unwrap();

    let events = resources.events();
    assert_eq!(events.len(), 1);
    assert_eq!(events[0].target, "chat.after_response");
}

#[test]
fn resource_register_task() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_task(&mut activation, "worker.task", "Background worker")
        .unwrap();

    let tasks = resources.tasks();
    assert_eq!(tasks.len(), 1);
    assert_eq!(tasks[0].target, "worker.task");
}

#[test]
fn resource_dispose_removes_all() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_service(&mut activation, "svc1", "Service 1")
        .unwrap();
    resources
        .register_prompt(&mut activation, "prm1", "Prompt 1")
        .unwrap();
    resources
        .register_parser(&mut activation, "prs1", "Parser 1")
        .unwrap();
    resources
        .register_event(&mut activation, "evt1", "Event 1")
        .unwrap();

    assert_eq!(resources.services().len(), 1);
    assert_eq!(resources.prompts().len(), 1);
    assert_eq!(resources.parsers().len(), 1);
    assert_eq!(resources.events().len(), 1);

    resources.dispose(&mut activation);

    assert_eq!(resources.services().len(), 0);
    assert_eq!(resources.prompts().len(), 0);
    assert_eq!(resources.parsers().len(), 0);
    assert_eq!(resources.events().len(), 0);
}

#[test]
fn resource_provided_capabilities() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_service(&mut activation, "core.store", "Core store")
        .unwrap();
    resources
        .register_service(&mut activation, "tts.engine", "TTS engine")
        .unwrap();

    let capabilities = resources.provided_capabilities();
    assert_eq!(capabilities.len(), 2);
    assert!(capabilities.iter().any(|c| c.0 == "core.store"));
    assert!(capabilities.iter().any(|c| c.0 == "tts.engine"));
}

#[test]
fn resource_duplicate_service_rejected() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation1 = PluginActivation::new(ActivationId(1), "plugin-1");
    let mut activation2 = PluginActivation::new(ActivationId(2), "plugin-2");

    resources
        .register_service(&mut activation1, "core.store", "Service from plugin 1")
        .unwrap();

    let result =
        resources.register_service(&mut activation2, "core.store", "Service from plugin 2");
    assert!(result.is_err());
}

#[test]
fn resource_different_kinds_same_target() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_service(&mut activation, "shared.name", "Service")
        .unwrap();
    resources
        .register_prompt(&mut activation, "shared.name", "Prompt")
        .unwrap();
    resources
        .register_parser(&mut activation, "shared.name", "Parser")
        .unwrap();

    assert_eq!(resources.services().len(), 1);
    assert_eq!(resources.prompts().len(), 1);
    assert_eq!(resources.parsers().len(), 1);
}

#[test]
fn resource_services_sorted_deterministic() {
    let registry = Registry::new_shared();
    let resources = ResourceRegistry::new(registry.clone());
    let mut activation = PluginActivation::new(ActivationId(1), "test-plugin");

    resources
        .register_service(&mut activation, "z.service", "Z")
        .unwrap();
    resources
        .register_service(&mut activation, "a.service", "A")
        .unwrap();
    resources
        .register_service(&mut activation, "m.service", "M")
        .unwrap();

    let services1 = resources.services();
    let services2 = resources.services();

    assert_eq!(services1, services2);

    assert!(services1.windows(2).all(|w| w[0].target <= w[1].target));
}
