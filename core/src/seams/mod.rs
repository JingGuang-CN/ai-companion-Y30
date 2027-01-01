//! 接缝层（seams）：插件与宿主之间的统一扩展点。
//!
//! 每一处插件影响面都以"膜"的方式存在：宿主只读底层，插件叠加作画；
//! 卸载 = 揭膜。本模块提供所有权模型的三块基石 + 依赖协调：
//!
//! - [`crate::seams::identity`]    —— 身份：ActivationId / PluginId / RegistrationKind
//! - [`crate::seams::handle`]      —— RegistrationHandle：属主凭证（轻量，无 drop 副作用）
//! - [`crate::seams::registry`]    —— Registry：资源注册表（owner 校验、重复可诊断、幂等释放）
//! - [`crate::seams::activation`]  —— PluginActivation：每个插件一个可逆作用域，逆序揭膜
//! - [`crate::seams::coordinator`] —— DependencyCoordinator：静态拓扑 + 运行期 readiness
//! - [`crate::seams::extend`]      —— 扩展能力：内容扩展协议 + 统一管线（确定性 + 冲突诊断）
//! - [`crate::seams::ui`]          —— UI 接缝：入口/覆盖层纳入所有权（停用=揭膜试点）
//! - [`crate::seams::resource`]    —— 资源接缝：service/prompt/parser/event 统一进所有权，
//!                                     并与依赖协调联动（提供者注册→消费者 Active）
//! - [`crate::seams::scope`]       —— 作用域注入：宿主把引用显式注入插件，dispose 即揭膜
//! - [`crate::seams::runtime`]     —— 可执行膜：ViewDriver/RunCoordinator 把解析动作转成
//!                                     可执行视图脚本；表达不了的如实上报 `Gap`（协议缺口）
//! - [`crate::seams::host`]        —— 宿主侧装配门面：mount/render/unmount 一次揭膜，单一入口
//! - [`crate::seams::layout`]      —— C 类协调器：LayoutRequest 布局仲裁（区域互斥 + 先到先得）
//! - [`crate::seams::supervisor`]  —— FailureSupervisor：装配受监督（急停 / 部分失败回滚 / 恢复）
//!
//! 阶段 0~6 只做所有权 + 扩展/资源/作用域/运行时/装配/协调骨架，不引入安全 / 沙箱 /
//! 数据目录隔离（按既定原则，生态成形后再补）。

pub mod activation;
pub mod apply;
pub mod coordinator;
pub mod events;
pub mod extend;
pub mod handle;
pub mod host;
pub mod identity;
pub mod layout;
pub mod registry;
pub mod resource;
pub mod runtime;
pub mod scope;
pub mod supervisor;
pub mod ui;