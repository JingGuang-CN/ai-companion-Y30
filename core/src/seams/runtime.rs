//! 可执行膜（ViewRuntime）—— 把扩展动作解析结果转成「运行时可执行的视图脚本」，
//! 并**如实上报**宿主协议暂时表达不了的东西为缺口（[`Gap`]），而不是要求插件迁就宿主。
//!
//! 承接阶段 1 的 `ExtensionPipeline::resolve`（有序动作 + 冲突诊断）：阶段 4 增加一个
//! **驱动器**层（[`ViewDriver`]）与一个**运行协调器**（[`RunCoordinator`]）。
//!
//! - [`ViewDriver`] 是开放的：决定「某个 `ContentNode` 由运行时怎么表达」。把 trait 开放，
//!   意味着**表达能力不由内置驱动封顶**——任何未来节点都能由新增驱动表达，
//!   协议不需要为每个样例预埋（对应"验收样例不构成支持边界"）。
//! - [`RunCoordinator::run`] 逐条把有序动作交给驱动器：能表达 → 产出 [`Frame`]（可执行指令）；
//!   表达不了（此刻宿主协议不足）→ 产出 [`Gap`] 诊断，**绝不 panic、绝不静默丢弃**。

use crate::seams::extend::{ContentNode, ExtensionPipeline, Operation, Phase};

/// 一帧可执行指令（动作 → 运行时渲染键）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Frame {
    /// 提交者插件 id。
    pub source: String,
    /// 全局序号（确定性定位）。
    pub sequence: u64,
    /// 目标锚点。
    pub target: String,
    pub operation: Operation,
    pub phase: Phase,
    /// 运行时渲染键（由驱动器决定如何表达）。
    pub render_key: RenderKey,
}

/// 运行时渲染键：一个动作匹配到的可执行指令。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RenderKey {
    /// 纯文本
    Text(String),
    /// Markdown 渲染
    Markdown(String),
    /// iframe 渲染舱（自含文档/JS，Live2D/任意动态内容皆可）
    Panel { document: String },
    /// 媒体（图片/视频/音频）
    Media { mime: &'static str, src: String },
    /// 控件（按钮/数据视图等）
    Control { kind: &'static str, payload: String },
}

/// 宿主协议此刻表达不了的缺口 —— 属「宿主协议不足」，不是插件过错。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Gap {
    pub source: String,
    pub sequence: u64,
    pub target: String,
    /// 没能表达的节点变体名。
    pub variant: String,
    /// 人类可读的缺口说明。
    pub message: String,
}

/// 一次 run 的产物：可执行帧 + 缺口诊断。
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

/// 视图驱动器：把 `ContentNode` 翻译成可执行的 [`RenderKey`]。
///
/// 开放 trait = 「表达能力不被内置驱动封顶」。任何新节点（如未来的粒子/Live2D 姿势/
/// 自定义消息修改器）由新驱动器表达即可，不需要反过来改内容协议去迁就宿主。
pub trait ViewDriver {
    /// 表达成功 → `Ok(render_key)`；此刻表达不了 → `Err(缺口说明)`。
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String>;
}

/// 让 `&D` / `Box<D>` 也让渡 [`ViewDriver`] 的实现 —— 这样宿主可按需持有
/// `Box<dyn ViewDriver>`（门面注入驱动），而 `RunCoordinator` 仍按 `D: ViewDriver` 工作。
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

/// 内置驱动器：覆盖标准节点集（Text/Markdown/HtmlFragment/IframePanel/Image/Video/
/// Audio/Button/DataView）。
///
/// 对[开放式 `Custom` 节点]不内置表达 → 一律报 [`Gap`]：这正是在书面证明——
/// "宿主表达不了 = 协议缺口，而非插件过错"。用户/生态注册新 [`ViewDriver`] 即可表达它。
pub struct BuiltinDriver;

impl ViewDriver for BuiltinDriver {
    fn render(&self, node: &ContentNode) -> Result<RenderKey, String> {
        use ContentNode::*;
        match node {
            Text(s) => Ok(RenderKey::Text(s.clone())),
            Markdown(s) => Ok(RenderKey::Markdown(s.clone())),
            HtmlFragment(s) => Ok(RenderKey::Panel {
                document: format!("<!doctype html><div>{s}</div>"),
            }),
            IframePanel(doc) => Ok(RenderKey::Panel { document: doc.clone() }),
            Image(src) => Ok(RenderKey::Media { mime: "image/*", src: src.clone() }),
            Video(src) => Ok(RenderKey::Media { mime: "video/*", src: src.clone() }),
            AudioControl(src) => Ok(RenderKey::Media { mime: "audio/*", src: src.clone() }),
            Button { label, action } => Ok(RenderKey::Control {
                kind: "button",
                payload: format!("{label}\u{241F}{action}"), // \u241F 作标签/动作分隔符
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

/// 运行协调器：把某个目标的解析结果转成可执行脚本（帧 + 缺口）。
#[derive(Debug)]
pub struct RunCoordinator<D: ViewDriver> {
    driver: D,
}

impl<D: ViewDriver> RunCoordinator<D> {
    pub fn new(driver: D) -> Self {
        Self { driver }
    }

    /// 对某目标执行解析 → 产出可执行帧；表达不了的记录为缺口（不 panic、不静默丢弃）。
    /// 帧的顺序 == `resolve` 的确定性顺序（冲突诊断仍保留在解析层）。
    pub fn run(&self, pl: &ExtensionPipeline, target: &str) -> Run {
        let res = pl.resolve(target);
        let mut out = Run::default();
        for a in res.ordered {
            match self.driver.render(&a.content) {
                Ok(render_key) => out.frames.push(Frame {
                    source: a.source_plugin.clone(),
                    sequence: a.sequence,
                    target: a.target.clone(),
                    operation: a.operation,
                    phase: a.phase,
                    render_key,
                }),
                Err(msg) => out.gaps.push(Gap {
                    source: a.source_plugin.clone(),
                    sequence: a.sequence,
                    target: a.target.clone(),
                    variant: variant_of(&a.content),
                    message: msg,
                }),
            }
        }
        out
    }
}

/// 便捷构造：默认内置驱动器。
pub fn builtin_coordinator() -> RunCoordinator<BuiltinDriver> {
    RunCoordinator::new(BuiltinDriver)
}