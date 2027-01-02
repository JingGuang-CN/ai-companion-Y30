use yoruprism_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, ExtensionPipeline, Operation, Phase,
};
use yoruprism_core::seams::identity::ActivationId;
use yoruprism_core::seams::runtime::{BuiltinDriver, RunCoordinator, ViewDriver};

#[test]
fn builtin_driver_text() {
    let driver = BuiltinDriver;
    let node = ContentNode::Text("hello".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Text(s) => {
            assert_eq!(s, "hello");
        }
        _ => panic!("Expected Text render key"),
    }
}

#[test]
fn builtin_driver_markdown() {
    let driver = BuiltinDriver;
    let node = ContentNode::Markdown("# Title".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Markdown(s) => {
            assert_eq!(s, "# Title");
        }
        _ => panic!("Expected Markdown render key"),
    }
}

#[test]
fn builtin_driver_html_fragment() {
    let driver = BuiltinDriver;
    let node = ContentNode::HtmlFragment("<div>test</div>".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Panel { document } => {
            assert!(document.contains("<div>test</div>"));
        }
        _ => panic!("Expected Panel render key"),
    }
}

#[test]
fn builtin_driver_iframe_panel() {
    let driver = BuiltinDriver;
    let node = ContentNode::IframePanel("<!doctype html><html></html>".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Panel { document } => {
            assert_eq!(document, "<!doctype html><html></html>");
        }
        _ => panic!("Expected Panel render key"),
    }
}

#[test]
fn builtin_driver_image() {
    let driver = BuiltinDriver;
    let node = ContentNode::Image("https://example.com/image.png".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Media { mime, src } => {
            assert_eq!(mime, "image/*");
            assert_eq!(src, "https://example.com/image.png");
        }
        _ => panic!("Expected Media render key"),
    }
}

#[test]
fn builtin_driver_video() {
    let driver = BuiltinDriver;
    let node = ContentNode::Video("https://example.com/video.mp4".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Media { mime, src } => {
            assert_eq!(mime, "video/*");
            assert_eq!(src, "https://example.com/video.mp4");
        }
        _ => panic!("Expected Media render key"),
    }
}

#[test]
fn builtin_driver_audio() {
    let driver = BuiltinDriver;
    let node = ContentNode::AudioControl("https://example.com/audio.mp3".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Media { mime, src } => {
            assert_eq!(mime, "audio/*");
            assert_eq!(src, "https://example.com/audio.mp3");
        }
        _ => panic!("Expected Media render key"),
    }
}

#[test]
fn builtin_driver_button() {
    let driver = BuiltinDriver;
    let node = ContentNode::Button {
        label: "Click me".into(),
        action: "do_something".into(),
    };

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Control { kind, payload } => {
            assert_eq!(kind, "button");
            assert!(payload.contains("Click me"));
            assert!(payload.contains("do_something"));
        }
        _ => panic!("Expected Control render key"),
    }
}

#[test]
fn builtin_driver_dataview() {
    let driver = BuiltinDriver;
    let node = ContentNode::DataView("data_payload".into());

    let result = driver.render(&node);
    assert!(result.is_ok());

    match result.unwrap() {
        yoruprism_core::seams::runtime::RenderKey::Control { kind, payload } => {
            assert_eq!(kind, "dataview");
            assert_eq!(payload, "data_payload");
        }
        _ => panic!("Expected Control render key"),
    }
}

#[test]
fn builtin_driver_custom_gap() {
    let driver = BuiltinDriver;
    let node = ContentNode::Custom {
        name: "live2d".into(),
        payload: "model_data".into(),
    };

    let result = driver.render(&node);
    assert!(result.is_err());

    let err_msg = result.unwrap_err();
    assert!(err_msg.contains("live2d"));
    assert!(err_msg.contains("协议缺口"));
}

#[test]
fn run_coordinator_produces_frames() {
    let driver = BuiltinDriver;
    let coordinator = RunCoordinator::new(driver);

    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("hello".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    let run = coordinator.run(&pipeline, "chat.message");

    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());
    assert!(run.is_clean());

    let frame = &run.frames[0];
    assert_eq!(frame.source, "test-plugin");
    assert_eq!(frame.target, "chat.message");
    assert_eq!(frame.operation, Operation::Append);
}

#[test]
fn run_coordinator_produces_gaps() {
    let driver = BuiltinDriver;
    let coordinator = RunCoordinator::new(driver);

    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Custom {
                name: "live2d".into(),
                payload: "model".into(),
            },
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "test-plugin".into(),
            sequence: 0,
        },
    );

    let run = coordinator.run(&pipeline, "chat.message");

    assert!(run.frames.is_empty());
    assert_eq!(run.gaps.len(), 1);
    assert!(!run.is_clean());

    let gap = &run.gaps[0];
    assert_eq!(gap.source, "test-plugin");
    assert_eq!(gap.target, "chat.message");
    assert_eq!(gap.variant, "Custom:live2d");
}

#[test]
fn run_coordinator_mixed_frames_and_gaps() {
    let driver = BuiltinDriver;
    let coordinator = RunCoordinator::new(driver);

    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Text("text".into()),
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "plugin-a".into(),
            sequence: 0,
        },
    );

    pipeline.submit(
        owner,
        ContentAction {
            target: "chat.message".into(),
            operation: Operation::Append,
            content: ContentNode::Custom {
                name: "custom".into(),
                payload: "data".into(),
            },
            phase: Phase::AfterRender,
            priority: 20,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "plugin-b".into(),
            sequence: 0,
        },
    );

    let run = coordinator.run(&pipeline, "chat.message");

    assert_eq!(run.frames.len(), 1);
    assert_eq!(run.gaps.len(), 1);
    assert!(!run.is_clean());
}

#[test]
fn custom_driver_can_render_custom_nodes() {
    struct Live2DDriver;

    impl ViewDriver for Live2DDriver {
        fn render(
            &self,
            node: &ContentNode,
        ) -> Result<yoruprism_core::seams::runtime::RenderKey, String> {
            match node {
                ContentNode::Custom { name, payload } if name == "live2d" => {
                    Ok(yoruprism_core::seams::runtime::RenderKey::Panel {
                        document: format!("<live2d>{}</live2d>", payload),
                    })
                }
                other => BuiltinDriver.render(other),
            }
        }
    }

    let driver = Live2DDriver;
    let coordinator = RunCoordinator::new(driver);

    let mut pipeline = ExtensionPipeline::new();
    let owner = ActivationId(1);

    pipeline.submit(
        owner,
        ContentAction {
            target: "workspace.root".into(),
            operation: Operation::Append,
            content: ContentNode::Custom {
                name: "live2d".into(),
                payload: "model_data".into(),
            },
            phase: Phase::AfterRender,
            priority: 10,
            lifetime: ExtensionLifetime::SemiPermanent,
            source_plugin: "live2d-plugin".into(),
            sequence: 0,
        },
    );

    let run = coordinator.run(&pipeline, "workspace.root");

    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());
    assert!(run.is_clean());
}
