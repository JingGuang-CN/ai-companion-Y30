use yoruprism_core::seams::apply::{Effect, OperationRunner, TransformRegistry};
use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, Operation, Phase,
};

fn make_action(target: &str, op: Operation, content: ContentNode) -> ContentAction {
    ContentAction {
        target: target.into(),
        operation: op,
        content,
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 0,
    }
}

#[test]
fn apply_append() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![make_action(
        "chat.message",
        Operation::Append,
        ContentNode::Text("appended".into()),
    )];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 1);

    match &result.effects[0] {
        Effect::Insert(node) => {
            assert_eq!(node, &ContentNode::Text("appended".into()));
        }
        _ => panic!("Expected Insert effect"),
    }
}

#[test]
fn apply_prepend() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![make_action(
        "chat.message",
        Operation::Prepend,
        ContentNode::Text("prepended".into()),
    )];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 1);

    match &result.effects[0] {
        Effect::Insert(node) => {
            assert_eq!(node, &ContentNode::Text("prepended".into()));
        }
        _ => panic!("Expected Insert effect"),
    }
}

#[test]
fn apply_replace() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![make_action(
        "chat.message",
        Operation::Replace,
        ContentNode::Text("replaced".into()),
    )];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 1);

    match &result.effects[0] {
        Effect::Insert(node) => {
            assert_eq!(node, &ContentNode::Text("replaced".into()));
        }
        _ => panic!("Expected Insert effect for Replace"),
    }
}

#[test]
fn apply_replace_overrides_append() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![
        make_action(
            "chat.message",
            Operation::Append,
            ContentNode::Text("appended".into()),
        ),
        make_action(
            "chat.message",
            Operation::Replace,
            ContentNode::Text("replaced".into()),
        ),
    ];

    let result = runner.apply(&base, &actions);

    assert_eq!(result.effects.len(), 1);
    match &result.effects[0] {
        Effect::Insert(node) => {
            assert_eq!(node, &ContentNode::Text("replaced".into()));
        }
        _ => panic!("Expected only Replace effect"),
    }
}

#[test]
fn apply_wrap_with_base() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let wrapper = ContentNode::HtmlFragment("<div class='wrapper'>{}</div>".into());
    let actions = vec![make_action(
        "chat.message",
        Operation::Wrap,
        wrapper.clone(),
    )];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 1);

    match &result.effects[0] {
        Effect::Wrap {
            base: b,
            wrapper: w,
        } => {
            assert_eq!(b, &base);
            assert_eq!(w, &wrapper);
        }
        _ => panic!("Expected Wrap effect"),
    }
}

#[test]
fn apply_wrap_without_base_gap() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![];
    let wrapper = ContentNode::HtmlFragment("<div>{}</div>".into());
    let actions = vec![ContentAction {
        target: "chat.message".into(),
        operation: Operation::Wrap,
        content: wrapper,
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 1,
    }];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert_eq!(result.gaps.len(), 1);
    assert_eq!(result.gaps[0].sequence, 1);
    assert_eq!(result.gaps[0].operation, Operation::Wrap);
    assert!(result.gaps[0].reason.contains("无已采纳基态可包裹"));
}

#[test]
fn apply_transform_registered() {
    let mut transforms = TransformRegistry::new();
    transforms.register(
        "uppercase",
        Box::new(|base| {
            base.into_iter()
                .map(|node| match node {
                    ContentNode::Text(s) => ContentNode::Text(s.to_uppercase()),
                    other => other,
                })
                .collect()
        }),
    );

    let runner = OperationRunner::new(transforms);
    let base = vec![ContentNode::Text("hello".into())];
    let actions = vec![ContentAction {
        target: "chat.message".into(),
        operation: Operation::Transform,
        content: ContentNode::Custom {
            name: "uppercase".into(),
            payload: "".into(),
        },
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 1,
    }];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 1);

    match &result.effects[0] {
        Effect::Transform { transform, output } => {
            assert_eq!(transform, "uppercase");
            assert_eq!(output, &vec![ContentNode::Text("HELLO".into())]);
        }
        _ => panic!("Expected Transform effect"),
    }
}

#[test]
fn apply_transform_not_registered_gap() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("hello".into())];
    let actions = vec![ContentAction {
        target: "chat.message".into(),
        operation: Operation::Transform,
        content: ContentNode::Custom {
            name: "nonexistent".into(),
            payload: "".into(),
        },
        phase: Phase::AfterRender,
        priority: 10,
        lifetime: ExtensionLifetime::SemiPermanent,
        source_plugin: "test-plugin".into(),
        sequence: 1,
    }];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert_eq!(result.gaps.len(), 1);
    assert_eq!(result.gaps[0].sequence, 1);
    assert_eq!(result.gaps[0].operation, Operation::Transform);
    assert!(result.gaps[0].reason.contains("未注册转换器"));
}

#[test]
fn apply_observe_no_effect() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![make_action(
        "chat.message",
        Operation::Observe,
        ContentNode::Text("observed".into()),
    )];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert!(result.effects.is_empty());
}

#[test]
fn apply_veto() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![
        make_action(
            "chat.message",
            Operation::Append,
            ContentNode::Text("appended".into()),
        ),
        make_action(
            "chat.message",
            Operation::Veto,
            ContentNode::Text("vetoed".into()),
        ),
    ];

    let result = runner.apply(&base, &actions);

    assert!(result.vetoed);
    assert!(result.effects.is_empty());
    assert!(result.gaps.is_empty());
}

#[test]
fn apply_multiple_appends() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![
        make_action(
            "chat.message",
            Operation::Append,
            ContentNode::Text("first".into()),
        ),
        make_action(
            "chat.message",
            Operation::Append,
            ContentNode::Text("second".into()),
        ),
    ];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 2);

    match &result.effects[0] {
        Effect::Insert(node) => assert_eq!(node, &ContentNode::Text("first".into())),
        _ => panic!("Expected Insert"),
    }
    match &result.effects[1] {
        Effect::Insert(node) => assert_eq!(node, &ContentNode::Text("second".into())),
        _ => panic!("Expected Insert"),
    }
}

#[test]
fn apply_prepend_and_append() {
    let runner = OperationRunner::new(TransformRegistry::new());
    let base = vec![ContentNode::Text("original".into())];
    let actions = vec![
        make_action(
            "chat.message",
            Operation::Append,
            ContentNode::Text("appended".into()),
        ),
        make_action(
            "chat.message",
            Operation::Prepend,
            ContentNode::Text("prepended".into()),
        ),
    ];

    let result = runner.apply(&base, &actions);

    assert!(!result.vetoed);
    assert!(result.gaps.is_empty());
    assert_eq!(result.effects.len(), 2);

    match &result.effects[0] {
        Effect::Insert(node) => assert_eq!(node, &ContentNode::Text("prepended".into())),
        _ => panic!("Expected Insert for Prepend"),
    }
    match &result.effects[1] {
        Effect::Insert(node) => assert_eq!(node, &ContentNode::Text("appended".into())),
        _ => panic!("Expected Insert for Append"),
    }
}

#[test]
fn transform_registry_register_and_get() {
    let mut registry = TransformRegistry::new();

    assert!(registry.is_empty());
    assert_eq!(registry.len(), 0);

    registry.register("test", Box::new(|base| base));

    assert!(!registry.is_empty());
    assert_eq!(registry.len(), 1);
    assert!(registry.contains("test"));
    assert!(registry.get("test").is_some());
    assert!(registry.get("nonexistent").is_none());
}

#[test]
fn transform_registry_overwrite() {
    let mut registry = TransformRegistry::new();

    registry.register(
        "test",
        Box::new(|_| vec![ContentNode::Text("first".into())]),
    );
    registry.register(
        "test",
        Box::new(|_| vec![ContentNode::Text("second".into())]),
    );

    assert_eq!(registry.len(), 1);

    let transform = registry.get("test").unwrap();
    let result = transform(vec![]);
    assert_eq!(result, vec![ContentNode::Text("second".into())]);
}
