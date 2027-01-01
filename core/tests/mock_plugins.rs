//! 模拟真实插件测试：通过模拟插件走完整流程，验证插件系统的真实行为
//!
//! 本文件定义几个模拟插件（TTS、Live2D、主题、消息修改器），
//! 让它们像真实插件一样注册资源、提交动作、请求布局，
//! 然后验证完整生命周期是否符合预期。

use std::collections::HashSet;
use y30_core::seams::activation::PluginActivation;
use y30_core::seams::coordinator::{Capability, PluginSpec};
use y30_core::seams::extend::{
    ContentAction, ContentNode, ExtensionLifetime, LayoutPriority, LayoutRequest, Operation, Phase,
    Region,
};
use y30_core::seams::host::HostAssembly;
use y30_core::seams::ui::{Overlay};

// ============================================================================
// 模拟插件定义
// ============================================================================

/// 模拟 TTS 插件：
/// - 注册服务 `tts.engine`
/// - 向 `chat.message.actions` 追加喇叭按钮
/// - 注册事件订阅 `chat.after_response`
struct TtsPlugin;

impl TtsPlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "tts-plugin".into(),
            provides: vec![Capability("tts.engine".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        // 注册 TTS 服务
        host.register_service(act, "tts.engine", "Text-to-Speech engine")
            .unwrap();

        // 注册事件订阅
        host.resources
            .register_event(act, "chat.after_response", "Auto-play TTS after response")
            .unwrap();

        // 向消息操作区追加喇叭按钮
        host.pipeline.submit(
            act.id(),
            ContentAction {
                target: "chat.message.actions".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "🔊".into(),
                    action: "tts.play".into(),
                },
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "tts-plugin".into(),
                sequence: 0,
            },
        );
    }
}

/// 模拟 Live2D 插件：
/// - 向 `workspace.root` 左侧请求布局区域
/// - 提交 iframe 面板内容
struct Live2DPlugin;

impl Live2DPlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "live2d-plugin".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        let act_id = act.id();

        // 请求左侧布局区域
        host.claim_layout(
            act,
            LayoutRequest {
                target: "workspace.root".into(),
                region: Region::Left,
                preferred_size: 300,
                min_size: 200,
                max_size: 500,
                owner: act_id,
                sequence: 0,
                priority: LayoutPriority::Plugin,
            },
        );

        // 提交 Live2D 面板内容
        host.pipeline.submit(
            act.id(),
            ContentAction {
                target: "workspace.root".into(),
                operation: Operation::Append,
                content: ContentNode::IframePanel(
                    "<!doctype html><div id='live2d-container'></div>".into(),
                ),
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "live2d-plugin".into(),
                sequence: 0,
            },
        );
    }
}

/// 模拟主题插件：
/// - 提交永久型动作（全局样式）
/// - 注册覆盖层（背景图）
struct ThemePlugin;

impl ThemePlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "theme-plugin".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        // 提交永久型全局样式
        host.pipeline.submit_permanent(ContentAction {
            target: "app.root".into(),
            operation: Operation::Append,
            content: ContentNode::HtmlFragment(
                "<style>:root { --bg: #1a1a2e; --fg: #eee; }</style>".into(),
            ),
            phase: Phase::BeforeRender,
            priority: 0,
            lifetime: ExtensionLifetime::Permanent,
            source_plugin: "theme-plugin".into(),
            sequence: 0,
        });

        // 注册背景覆盖层
        host.ui
            .claim_overlay(
                act,
                Overlay {
                    slot: "background".into(),
                    order: 10,
                    overlay_id: "theme.bg".into(),
                    content: "<div class='theme-bg'></div>".into(),
                },
            )
            .unwrap();
    }
}

/// 模拟消息修改插件 A：
/// - 向 AI 消息追加内容卡片
struct MessageModifierA;

impl MessageModifierA {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "msg-modifier-a".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        host.pipeline.submit(
            act.id(),
            ContentAction {
                target: "chat.message.assistant".into(),
                operation: Operation::Append,
                content: ContentNode::DataView("card:summary".into()),
                phase: Phase::AfterRender,
                priority: 10,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "msg-modifier-a".into(),
                sequence: 0,
            },
        );
    }
}

/// 模拟消息修改插件 B：
/// - 向 AI 消息追加操作按钮
struct MessageModifierB;

impl MessageModifierB {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "msg-modifier-b".into(),
            provides: vec![],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        host.pipeline.submit(
            act.id(),
            ContentAction {
                target: "chat.message.assistant".into(),
                operation: Operation::Append,
                content: ContentNode::Button {
                    label: "复制".into(),
                    action: "copy.message".into(),
                },
                phase: Phase::AfterRender,
                priority: 20,
                lifetime: ExtensionLifetime::SemiPermanent,
                source_plugin: "msg-modifier-b".into(),
                sequence: 0,
            },
        );
    }
}

/// 模拟性能插件：
/// - 注册缓存策略服务
struct PerformancePlugin;

impl PerformancePlugin {
    fn specs() -> PluginSpec {
        PluginSpec {
            id: "perf-plugin".into(),
            provides: vec![Capability("strategy.cache.chat".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        }
    }

    fn mount(host: &mut HostAssembly, act: &mut PluginActivation) {
        host.register_service(
            act,
            "strategy.cache.chat",
            "Chat message caching strategy",
        )
        .unwrap();
    }
}

// ============================================================================
// 测试场景
// ============================================================================

#[test]
fn mock_tts_plugin_full_lifecycle() {
    // TTS 插件完整生命周期
    let specs = vec![TtsPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("tts-plugin");

    // 1. 挂载
    host.mount(&mut act).unwrap();
    TtsPlugin::mount(&mut host, &mut act);

    // 2. 验证注册结果
    assert_eq!(host.resources.services().len(), 1);
    assert_eq!(host.resources.events().len(), 1);
    assert_eq!(host.pipeline.len(), 1);

    // 3. 验证服务能力
    let caps = host.provided_capabilities();
    assert!(caps.contains(&Capability("tts.engine".into())));

    // 4. 验证内容动作
    let resolved = host.pipeline.resolve("chat.message.actions");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "tts-plugin");

    // 5. 渲染
    let run = host.render("chat.message.actions");
    assert_eq!(run.frames.len(), 1);
    assert!(run.gaps.is_empty());

    // 6. 停用
    let report = host.unmount(&mut act);
    assert_eq!(report.resource_released, 2); // service + event
    assert_eq!(report.action_reverted, 1);

    // 7. 验证清理
    assert_eq!(host.resources.services().len(), 0);
    assert_eq!(host.resources.events().len(), 0);
    assert_eq!(host.pipeline.len(), 0);
}

#[test]
fn mock_live2d_plugin_layout_and_content() {
    // Live2D 插件：布局 + 内容
    let specs = vec![Live2DPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("live2d-plugin");

    host.mount(&mut act).unwrap();
    Live2DPlugin::mount(&mut host, &mut act);

    // 验证布局请求
    assert_eq!(host.layout.len(), 1);
    let adj = host.layout.adjudicate();
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].region, Region::Left);

    // 验证内容动作
    let resolved = host.pipeline.resolve("workspace.root");
    assert_eq!(resolved.ordered.len(), 1);

    // 渲染
    let run = host.render("workspace.root");
    assert_eq!(run.frames.len(), 1);

    // 停用后布局释放
    host.unmount(&mut act);
    assert_eq!(host.layout.len(), 0);
    assert_eq!(host.pipeline.len(), 0);
}

#[test]
fn mock_theme_plugin_permanent_and_overlay() {
    // 主题插件：永久型 + 覆盖层
    let specs = vec![ThemePlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);
    let mut act = host.new_activation("theme-plugin");

    host.mount(&mut act).unwrap();
    ThemePlugin::mount(&mut host, &mut act);

    // 验证永久型动作
    assert_eq!(host.pipeline.permanent_len(), 1);

    // 验证覆盖层
    let overlays = host.ui.overlays_in("background");
    assert_eq!(overlays.len(), 1);
    assert_eq!(overlays[0].overlay_id, "theme.bg");

    // 停用后：永久型不回收，覆盖层回收
    let report = host.unmount(&mut act);
    assert_eq!(report.ui_released, 1); // overlay
    assert_eq!(host.pipeline.permanent_len(), 1); // 永久型仍在
}

#[test]
fn mock_message_modifiers_coexist() {
    // 消息修改插件 A 和 B 共存
    let specs = vec![MessageModifierA::specs(), MessageModifierB::specs()];
    let mut host = HostAssembly::with_specs(specs);

    let mut act_a = host.new_activation("msg-modifier-a");
    let mut act_b = host.new_activation("msg-modifier-b");

    host.mount(&mut act_a).unwrap();
    host.mount(&mut act_b).unwrap();

    MessageModifierA::mount(&mut host, &mut act_a);
    MessageModifierB::mount(&mut host, &mut act_b);

    // 两个插件都向 chat.message.assistant 追加内容
    let resolved = host.pipeline.resolve("chat.message.assistant");
    assert_eq!(resolved.ordered.len(), 2);

    // 按优先级排序：B(20) > A(10)
    assert_eq!(resolved.ordered[0].source_plugin, "msg-modifier-b");
    assert_eq!(resolved.ordered[1].source_plugin, "msg-modifier-a");

    // 无冲突（都是 Append）
    assert!(resolved.conflicts.is_empty());

    // 停用 A，B 不受影响
    host.unmount(&mut act_a);
    let resolved = host.pipeline.resolve("chat.message.assistant");
    assert_eq!(resolved.ordered.len(), 1);
    assert_eq!(resolved.ordered[0].source_plugin, "msg-modifier-b");
}

#[test]
fn mock_all_plugins_together() {
    // 所有插件一起加载
    let specs = vec![
        TtsPlugin::specs(),
        Live2DPlugin::specs(),
        ThemePlugin::specs(),
        MessageModifierA::specs(),
        MessageModifierB::specs(),
        PerformancePlugin::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut tts = host.new_activation("tts-plugin");
    let mut live2d = host.new_activation("live2d-plugin");
    let mut theme = host.new_activation("theme-plugin");
    let mut mod_a = host.new_activation("msg-modifier-a");
    let mut mod_b = host.new_activation("msg-modifier-b");
    let mut perf = host.new_activation("perf-plugin");

    // 全部挂载
    host.mount(&mut tts).unwrap();
    host.mount(&mut live2d).unwrap();
    host.mount(&mut theme).unwrap();
    host.mount(&mut mod_a).unwrap();
    host.mount(&mut mod_b).unwrap();
    host.mount(&mut perf).unwrap();

    // 全部注入
    TtsPlugin::mount(&mut host, &mut tts);
    Live2DPlugin::mount(&mut host, &mut live2d);
    ThemePlugin::mount(&mut host, &mut theme);
    MessageModifierA::mount(&mut host, &mut mod_a);
    MessageModifierB::mount(&mut host, &mut mod_b);
    PerformancePlugin::mount(&mut host, &mut perf);

    // 验证总体状态
    assert_eq!(host.resources.services().len(), 2); // tts + perf (theme 无服务)
    assert_eq!(host.resources.events().len(), 1);
    assert_eq!(host.ui.overlays_in("background").len(), 1);
    assert_eq!(host.layout.len(), 1);
    assert_eq!(host.pipeline.permanent_len(), 1);

    // 逐个停用，验证互不影响
    host.unmount(&mut tts);
    assert_eq!(host.resources.services().len(), 1); // 只剩 perf
    assert_eq!(host.pipeline.len(), 4); // live2d + mod_a + mod_b + theme_permanent

    host.unmount(&mut live2d);
    assert_eq!(host.layout.len(), 0);
    assert_eq!(host.pipeline.len(), 3);

    host.unmount(&mut theme);
    assert_eq!(host.ui.overlays_in("background").len(), 0);
    assert_eq!(host.pipeline.permanent_len(), 1); // 永久型仍在

    host.unmount(&mut mod_a);
    host.unmount(&mut mod_b);
    host.unmount(&mut perf);

    // 最终只剩永久型
    assert_eq!(host.pipeline.permanent_len(), 1);
    assert_eq!(host.resources.services().len(), 0);
}

#[test]
fn mock_layout_conflict_two_live2d() {
    // 两个 Live2D 插件竞争左侧区域
    let specs = vec![Live2DPlugin::specs(), Live2DPlugin::specs()];
    let mut host = HostAssembly::with_specs(specs);

    let mut live2d_a = host.new_activation("live2d-a");
    let mut live2d_b = host.new_activation("live2d-b");

    host.mount(&mut live2d_a).unwrap();
    host.mount(&mut live2d_b).unwrap();

    // A 先请求 Left
    let a_id = live2d_a.id();
    host.claim_layout(
        &mut live2d_a,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 300,
            min_size: 200,
            max_size: 500,
            owner: a_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    // B 后请求 Left（同优先级）
    let b_id = live2d_b.id();
    host.claim_layout(
        &mut live2d_b,
        LayoutRequest {
            target: "workspace.root".into(),
            region: Region::Left,
            preferred_size: 250,
            min_size: 150,
            max_size: 400,
            owner: b_id,
            sequence: 0,
            priority: LayoutPriority::Plugin,
        },
    );

    // A 胜出（先到先得）
    let adj = host.layout.adjudicate();
    assert_eq!(adj.winners.len(), 1);
    assert_eq!(adj.winners[0].owner, a_id);
    assert_eq!(adj.yielded.len(), 1);

    // A 停用后，B 自动胜出
    host.unmount(&mut live2d_a);
    let adj = host.layout.adjudicate();
    assert_eq!(adj.winners[0].owner, b_id);
}

#[test]
fn mock_dependency_chain() {
    // 依赖链：TTS 依赖 core.store，性能插件提供缓存策略
    let specs = vec![
        PluginSpec {
            id: "core".into(),
            provides: vec![Capability("core.store".into())],
            requires: vec![],
            optional: vec![],
            after: vec![],
        },
        PluginSpec {
            id: "tts-plugin".into(),
            provides: vec![Capability("tts.engine".into())],
            requires: vec![Capability("core.store".into())],
            optional: vec![],
            after: vec![],
        },
        PerformancePlugin::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut core = host.new_activation("core");
    let mut tts = host.new_activation("tts-plugin");
    let mut perf = host.new_activation("perf-plugin");

    host.mount(&mut core).unwrap();
    host.mount(&mut tts).unwrap();
    host.mount(&mut perf).unwrap();

    // core 注册服务
    host.register_service(&mut core, "core.store", "Core store").unwrap();

    // 验证 TTS 就绪
    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    let tts_r = readiness.iter().find(|r| r.plugin_id == "tts-plugin").unwrap();
    assert!(tts_r.is_ready());

    // core 停用后，TTS 变为未就绪
    host.unmount(&mut core);
    let provided: HashSet<Capability> = host.provided_capabilities().into_iter().collect();
    let readiness = host.readiness(&provided);
    let tts_r = readiness.iter().find(|r| r.plugin_id == "tts-plugin").unwrap();
    assert!(!tts_r.is_ready());
    assert!(tts_r.missing.contains(&Capability("core.store".into())));
}

#[test]
fn mock_render_all_targets() {
    // 渲染所有插件贡献的目标
    let specs = vec![
        TtsPlugin::specs(),
        Live2DPlugin::specs(),
        ThemePlugin::specs(),
        MessageModifierA::specs(),
        MessageModifierB::specs(),
    ];

    let mut host = HostAssembly::with_specs(specs);

    let mut tts = host.new_activation("tts-plugin");
    let mut live2d = host.new_activation("live2d-plugin");
    let mut theme = host.new_activation("theme-plugin");
    let mut mod_a = host.new_activation("msg-modifier-a");
    let mut mod_b = host.new_activation("msg-modifier-b");

    host.mount(&mut tts).unwrap();
    host.mount(&mut live2d).unwrap();
    host.mount(&mut theme).unwrap();
    host.mount(&mut mod_a).unwrap();
    host.mount(&mut mod_b).unwrap();

    TtsPlugin::mount(&mut host, &mut tts);
    Live2DPlugin::mount(&mut host, &mut live2d);
    ThemePlugin::mount(&mut host, &mut theme);
    MessageModifierA::mount(&mut host, &mut mod_a);
    MessageModifierB::mount(&mut host, &mut mod_b);

    // 渲染各个目标
    let run1 = host.render("chat.message.actions");
    assert_eq!(run1.frames.len(), 1);
    assert!(run1.gaps.is_empty());

    let run2 = host.render("workspace.root");
    assert_eq!(run2.frames.len(), 1);
    assert!(run2.gaps.is_empty());

    let run3 = host.render("app.root");
    assert_eq!(run3.frames.len(), 1); // 永久型
    assert!(run3.gaps.is_empty());

    let run4 = host.render("chat.message.assistant");
    assert_eq!(run4.frames.len(), 2); // mod_a + mod_b
    assert!(run4.gaps.is_empty());
}
