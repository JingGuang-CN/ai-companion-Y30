//! 布局协调器（C 类协调器）——「占用一方区域」的能力接缝的裁定。
//!
//! 阶段 1 只声明了 [`crate::seams::extend::LayoutRequest`] / [`Region`]，冲突裁定
//! 留给后续阶段（"交给 C 类布局协调器/用户"）。本模块把裁定做出来：
//!
//! - 同一 `Region`（Left/Right/Top/Bottom/Underlay）同一时刻只准**一个**胜者持有，
//!   **先到先得**（确定性、可复验）——后到的同类请求如实标为 `yielded`（被碾压），
//!   不静默丢弃、不给用户意外的叠加。
//! - 归属与逆序揭膜沿用既有纪律：`claim` = 登记并绑定 `ActivationId` →
//!   `dispose_owner` = 逆序揭掉该激活的全部布局请求（=== 停用插件，底层恢复原貌）。

use std::collections::HashMap;

use crate::seams::extend::{LayoutRequest, Region};
use crate::seams::identity::ActivationId;

/// 一次布局仲裁的量化结果：每个区域一个胜者 + 被碾压的请求。
#[derive(Debug, Clone, PartialEq)]
pub struct Adjudication {
    /// 每个区域**胜出**的请求（按区域固定顺序输出，确定性）。
    pub winners: Vec<LayoutRequest>,
    /// 被碾压的请求及其输给的同区域胜者。
    pub yielded: Vec<(LayoutRequest, LayoutRequest)>,
}

/// 布局协调器：登记请求、按区域裁定、随属主逆序揭膜。
#[derive(Debug, Default)]
pub struct LayoutCoordinator {
    /// 存活请求，按提交顺序保存（`dispose_owner` 逆序揭膜、`adjudicate` 先到先得）。
    claims: Vec<LayoutRequest>,
    /// owner -> 该 owner 的请求序号（提交顺序，逆序弹出）。
    by_owner: HashMap<ActivationId, Vec<u64>>,
    seq: u64,
}

impl LayoutCoordinator {
    pub fn new() -> Self {
        Self::default()
    }

    /// 登记一个布局请求并绑定属主；返回带全局序号（sequence）的副本。
    /// 此后可被 `dispose_owner` 逆序揭膜。
    pub fn claim(&mut self, owner: ActivationId, mut req: LayoutRequest) -> LayoutRequest {
        req.owner = owner;
        req.sequence = self.seq;
        self.seq += 1;
        self.claims.push(req.clone());
        self.by_owner.entry(owner).or_default().push(req.sequence);
        req
    }

    /// 逆序揭掉 `owner` 本次激活登记的全部布局请求（=== 停用插件）。返回实际揭掉条数。
    /// 幂等：重复调用返回 0。已在该轮 pop 出的序号不再该表 -> 不计成功但仍被弹出。
    pub fn dispose_owner(&mut self, owner: ActivationId) -> usize {
        let mut released = 0;
        while let Some(seq) = self.by_owner.get_mut(&owner).and_then(|v| v.pop()) {
            if let Some(pos) = self.claims.iter().position(|r| r.sequence == seq) {
                self.claims.remove(pos);
                released += 1;
            }
        }
        released
    }

    /// 裁定：每个区域一个胜者。规则 = **高优先级抢占，等优先级先到先得**（G-13 补缺）：
    /// 遍历存活请求，同区域比较优先级（`User > Plugin > HostDefault`）——
    /// 高优先级者压倒现行胜者（被覆盖者如实标为 `yielded`，不静默丢弃）；等优先级时提交序靠前
    /// （sequence 较小）者胜。确定性：claims 顺序 + 优先级 + sequence 全可复验；winners 按区域固定排序输出。
    /// 已 `dispose_owner` 的请求已不在集合内，不会参与。
    pub fn adjudicate(&self) -> Adjudication {
        use std::cmp::Ordering;
        let mut winners: HashMap<Region, LayoutRequest> = HashMap::new();
        let mut yielded: Vec<(LayoutRequest, LayoutRequest)> = Vec::new();
        for req in &self.claims {
            let region = req.region;
            if let Some(existing) = winners.get(&region) {
                // 比较优先级；等优先级退回提交序（先到先得）。
                let req_wins = match req.priority.cmp(&existing.priority) {
                    Ordering::Greater => true,
                    Ordering::Less => false,
                    Ordering::Equal => req.sequence < existing.sequence,
                };
                if req_wins {
                    yielded.push((existing.clone(), req.clone()));
                    winners.insert(region, req.clone());
                } else {
                    yielded.push((req.clone(), existing.clone()));
                }
            } else {
                winners.insert(region, req.clone());
            }
        }
        let mut winners: Vec<LayoutRequest> = winners.into_values().collect();
        winners.sort_by_key(|r| region_rank(r.region));
        Adjudication { winners, yielded }
    }

    /// 尚存活的布局请求总数（供诊断）。
    pub fn len(&self) -> usize {
        self.claims.len()
    }

    pub fn is_empty(&self) -> bool {
        self.claims.is_empty()
    }
}

/// 区域固定的确定性输出顺序（Left/Right/Top/Bottom/Underlay）。
fn region_rank(r: Region) -> u8 {
    match r {
        Region::Left => 0,
        Region::Right => 1,
        Region::Top => 2,
        Region::Bottom => 3,
        Region::Underlay => 4,
    }
}