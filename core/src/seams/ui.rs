//! UI 接缝 —— 侧边栏入口 + 覆盖层，纳入所有权模型。
//!
//! 这是"可揭的覆盖层"在 UI 侧的首个试点：
//! - 插件声明 [`UiEntry`]（侧边栏入口/页面）与 [`Overlay`]（背景/浮层），向某个 stable
//!   槽位（[`UiSlotRegistry::slots`]）登记。
//! - 登记 = **在共享 [`Registry`] 上申请一个所有权句柄**（kind=UiEntry/Overlay，
//!   target=page_id/overlay_id），句柄推入属主 [`PluginActivation`] —— 因此**回溯释放
//!   由 `PluginActivation::dispose` 统一完成**（逆序、owner 校验、幂等）。
//! - 消费端查询（[`UiSlotRegistry::entries_in`/`overlays_in`]）会经共享 Registry 过滤，
//!   只返回"仍存活"的条目 —— 插件停用后其入口/覆盖层自动消失（揭膜），不再单独擦除。

use std::cell::RefCell;
use std::collections::{HashMap, HashSet};
use std::rc::Rc;

use crate::seams::activation::PluginActivation;
use crate::seams::identity::{ActivationId, RegistrationKind};
use crate::seams::registry::{RegisterError, Registry, RegistryRef};

/// 侧边栏入口 / 页面声明。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct UiEntry {
    /// 目标槽位（如 `core.chat`、`core.theme`）。
    pub slot: String,
    /// 排序（升序，越小越靠前）。
    pub order: i32,
    /// 展示标题。
    pub title: String,
    /// 页面 / 入口 id（同时作为所有权 target，如 `prompt-editor.page`）。
    pub page_id: String,
    /// 宿主预置的 renderer 名（如 `background`、`prompt_editor`）；None = 宿主默认。
    pub renderer: Option<String>,
}

/// 覆盖层声明（背景 / 浮层）。
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Overlay {
    /// 目标槽位（如 `background`、`overlay`）。
    pub slot: String,
    /// 排序（升序）。
    pub order: i32,
    /// 覆盖层 id（同时作为所有权 target）。
    pub overlay_id: String,
    /// 自包含内容（HTML/iframe 渲染舱）。
    pub content: String,
}

/// 元数据（按所有权键存放，供消费端反查）。
enum UiMeta {
    Entry(UiEntry),
    Overlay(Overlay),
}

/// UI 槽位注册表（宿主提供的稳定扩展锚点 + 插件贡献的聚合）。
///
/// 内部持有共享 [`Registry`]（所有权） + 一份元数据表（渲染所需）。
pub struct UiSlotRegistry {
    reg: RegistryRef,
    meta: Rc<RefCell<HashMap<(RegistrationKind, String), UiMeta>>>,
    paused_owners: Rc<RefCell<HashSet<ActivationId>>>,
}

impl UiSlotRegistry {
    /// 以共享所有权的注册表构建。
    pub fn new(reg: RegistryRef) -> Self {
        Self {
            reg,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners: Rc::new(RefCell::new(HashSet::new())),
        }
    }

    /// 注入外部管理的暂停集合（由 `HostAssembly` 统一持有并更新）。
    pub fn with_paused_owners(
        reg: RegistryRef,
        paused: Rc<RefCell<HashSet<ActivationId>>>,
    ) -> Self {
        Self {
            reg,
            meta: Rc::new(RefCell::new(HashMap::new())),
            paused_owners: paused,
        }
    }

    /// 宿主提供的稳定扩展槽位（插件只能向这些槽位登记）。
    pub fn slots(&self) -> Vec<String> {
        vec![
            "core.chat".into(),
            "core.api".into(),
            "core.theme".into(),
            "core.prompts".into(),
            "background".into(),
            "overlay".into(),
        ]
    }

    /// 插件声明一个入口：在共享 Registry 上申请所有权（推入属主 Activation），
    /// 并把渲染元数据登记到目标槽位。页面 id 重复会被判 Duplicate（不覆盖）。
    pub fn claim_entry(
        &self,
        act: &mut PluginActivation,
        entry: UiEntry,
    ) -> Result<(), RegisterError> {
        let handle = act.register(
            &mut self.reg.borrow_mut(),
            RegistrationKind::UiEntry,
            &entry.page_id,
        )?;
        self.meta
            .borrow_mut()
            .insert((RegistrationKind::UiEntry, handle.target.clone()), UiMeta::Entry(entry));
        Ok(())
    }

    /// 插件声明一个覆盖层（同上，kind=Overlay）。
    pub fn claim_overlay(
        &self,
        act: &mut PluginActivation,
        overlay: Overlay,
    ) -> Result<(), RegisterError> {
        let handle = act.register(
            &mut self.reg.borrow_mut(),
            RegistrationKind::Overlay,
            &overlay.overlay_id,
        )?;
        self.meta.borrow_mut().insert(
            (RegistrationKind::Overlay, handle.target.clone()),
            UiMeta::Overlay(overlay),
        );
        Ok(())
    }

    /// 收集注册表中已失效的键（注册存在但元数据不存在），返回需从 meta 中清除的 stale 键列表。
    fn collect_stale_keys(&self) -> Vec<(RegistrationKind, String)> {
        let reg = self.reg.borrow();
        let meta = self.meta.borrow();
        meta.keys()
            .filter(|key| !reg.contains(&key.0, &key.1))
            .cloned()
            .collect()
    }

    /// 某槽位下**仍存活且未暂停**的入口（按 order 升序、page_id 兜底等序）。
    /// 已释放的不会出现；属主已暂停的条目也会被过滤。
    pub fn entries_in(&self, slot: &str) -> Vec<UiEntry> {
        // 快照阶段：先在同一短期作用域内完成"陈旧键收集"，作用域结束借用即刻释放，
        // 之后才 `borrow_mut` 清表 —— 结构上杜绝 "借用还活着时就改同一张共享表" 的
        // RefCell 双借用 panic（原实现靠手工 drop 编排，属"隐形炸弹"）。
        let stale = self.collect_stale_keys();
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        // 查询阶段：只读借用全部收在块内（不同单元格，只读并行安全；块结束一并释放）。
        let mut v: Vec<UiEntry> = {
            let reg = self.reg.borrow();
            let paused = self.paused_owners.borrow();
            let meta = self.meta.borrow();
            meta.iter()
                .filter_map(|(key, m)| match m {
                    UiMeta::Entry(e) if e.slot == slot && reg.contains(&key.0, &key.1) => {
                        let owner = reg.owner_of(&key.0, &key.1);
                        if owner.map_or(false, |id| paused.contains(&id)) {
                            return None;
                        }
                        Some(e.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        v.sort_by(|a, b| {
            a.order.cmp(&b.order).then_with(|| a.page_id.cmp(&b.page_id))
        });
        v
    }

    /// 某槽位下**仍存活且未暂停**的覆盖层（按 order 升序）。
    /// 已释放的不会出现；属主已暂停的条目也会被过滤。
    pub fn overlays_in(&self, slot: &str) -> Vec<Overlay> {
        // 快照阶段（同 entries_in）：借用收在块内即刻释放，再 borrow_mut 清表，杜绝双借用雷区。
        let stale: Vec<(RegistrationKind, String)> = {
            let reg = self.reg.borrow();
            let meta = self.meta.borrow();
            meta.keys()
                .filter(|key| !reg.contains(&key.0, &key.1))
                .cloned()
                .collect()
        };
        if !stale.is_empty() {
            self.meta.borrow_mut().retain(|key, _| !stale.contains(key));
        }
        // 查询阶段：只读借用全部收在块内，块结束一并释放。
        let mut v: Vec<Overlay> = {
            let reg = self.reg.borrow();
            let paused = self.paused_owners.borrow();
            let meta = self.meta.borrow();
            meta.iter()
                .filter_map(|(key, m)| match m {
                    UiMeta::Overlay(o) if o.slot == slot && reg.contains(&key.0, &key.1) => {
                        let owner = reg.owner_of(&key.0, &key.1);
                        if owner.map_or(false, |id| paused.contains(&id)) {
                            return None;
                        }
                        Some(o.clone())
                    }
                    _ => None,
                })
                .collect()
        };
        v.sort_by(|a, b| {
            a.order.cmp(&b.order).then_with(|| a.overlay_id.cmp(&b.overlay_id))
        });
        v
    }

    /// 停用某激活实例：经**共享注册表**逆序揭膜其全部登记，
    /// 该插件登记的入口/覆盖层随之从消费端查询中消失（揭膜）。
    pub fn dispose(&self, act: &mut PluginActivation) -> usize {
        act.dispose(&mut self.reg.borrow_mut())
    }
}

impl Default for UiSlotRegistry {
    fn default() -> Self {
        Self::new(Registry::new_shared())
    }
}