//! Maps resolved content into renderable frames using registered drivers.

use crate::seams::extend::{ContentNode, ExtensionPipeline, Operation, Phase};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    pub source: String,
    pub sequence: u64,
    pub target: String,
    pub operation: Operation,
    pub phase: Phase,
    pub render_key: RenderKey,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RenderKey {
    Text(String),
    Markdown(String),
    Panel { document: String },
    Media { mime: &'static str, src: String },
    Control { kind: &'static str, payload: String },
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Gap {
    pub source: String,
    pub sequence: u64,
    pub target: String,
    pub variant: String,
    pub message: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct Run {
    pub frames: Vec<Frame>,
    pub gaps: Vec<Gap>,
}

impl Run {
    pub fn is_clean(&self) -> bool {
        self.gaps.is_empty()
    }
}

pub trait ViewDriver {
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String>;
}

impl<D: ViewDriver + ?Sized> ViewDriver for &D {
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String> {
        (**self).render(node)
    }
}

impl<D: ViewDriver + ?Sized> ViewDriver for Box<D> {
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String> {
        (**self).render(node)
    }
}

/// Audio/Button/DataView）。
pub struct BuiltinDriver;

impl ViewDriver for BuiltinDriver {
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String> {
        use ContentNode::*;
        match node {
            Text(text) => Ok(RenderKey::Text(text.clone())),
            Markdown(text) => Ok(RenderKey::Markdown(text.clone())),
            HtmlFragment(html) => Ok(RenderKey::Panel {
                document: format!("<!doctype html><div>{html}</div>"),
            }),
            IframePanel(document) => Ok(RenderKey::Panel {
                document: document.clone(),
            }),
            Image(source) => Ok(RenderKey::Media {
                mime: "image/*",
                src: source.clone(),
            }),
            Video(source) => Ok(RenderKey::Media {
                mime: "video/*",
                src: source.clone(),
            }),
            AudioControl(source) => Ok(RenderKey::Media {
                mime: "audio/*",
                src: source.clone(),
            }),
            Button { label, action } => Ok(RenderKey::Control {
                kind: "button",
                payload: format!("{label}\u{241F}{action}"),
            }),
            DataView(payload) => Ok(RenderKey::Control {
                kind: "dataview",
                payload: payload.clone(),
            }),
            Custom { name, .. } => Err(format!(
                "内置驱动暂不表达自定义节点 `{name}`（宿主协议缺口，待注册对应 ViewDriver）"
            )),
        }
    }
}

fn variant_of(node: &ContentNode) -> String {
    use ContentNode::*;
    match node {
        Text(_) => "Text".into(),
        Markdown(_) => "Markdown".into(),
        HtmlFragment(_) => "HtmlFragment".into(),
        IframePanel(_) => "IframePanel".into(),
        Image(_) => "Image".into(),
        Video(_) => "Video".into(),
        AudioControl(_) => "AudioControl".into(),
        Button { .. } => "Button".into(),
        DataView(_) => "DataView".into(),
        Custom { name, .. } => format!("Custom:{name}"),
    }
}

#[derive(Debug)]
pub struct RunCoordinator<D: ViewDriver> {
    driver: D,
}

impl<D: ViewDriver> RunCoordinator<D> {
    pub fn new(driver: D) -> Self {
        Self { driver }
    }

    pub fn run(&self, pipeline: &ExtensionPipeline, target: &str) -> Run {
        let resolved = pipeline.resolve(target);
        let mut run = Run::default();
        for action in resolved.ordered {
            match self.driver.render(&action.content) {
                Ok(render_key) => run.frames.push(Frame {
                    source: action.source_plugin.clone(),
                    sequence: action.sequence,
                    target: action.target.clone(),
                    operation: action.operation,
                    phase: action.phase,
                    render_key,
                }),
                Err(message) => run.gaps.push(Gap {
                    source: action.source_plugin.clone(),
                    sequence: action.sequence,
                    target: action.target.clone(),
                    variant: variant_of(&action.content),
                    message,
                }),
            }
        }
        run
    }
}

pub fn builtin_coordinator() -> RunCoordinator<BuiltinDriver> {
    RunCoordinator::new(BuiltinDriver)
}
