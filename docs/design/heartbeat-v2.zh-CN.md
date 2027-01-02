# 心跳调度与主动消息设计 v2

本文描述基于危险率的现有计算模型，以及基于每日候选计划的 v2 提案。角色关系值、心情和主动互动属于产品行为输入；本文限定调度、门控、持久化与资源预算的技术语义。

| 项目         | 说明                                                                                     |
| ------------ | ---------------------------------------------------------------------------------------- |
| 设计记录日期 | 2026-11-07                                                                               |
| 现有计算入口 | `HazardRate.sample`、`DailyQuota.target`                                                 |
| v2 状态      | 设计提案；`DailyPlan` 不属于当前实现                                                     |
| 相关文档     | [概率门与模型门](heartbeat-gates.zh-CN.md)、[对话档案](conversation-profile-v2.zh-CN.md) |

## 1. 符号与单位

定义区间截断函数：

$$
\operatorname{clip}(x,a,b)=\min\!\left(b,\max(a,x)\right).
$$

| 符号                | 含义                     | 单位或范围    | 代码对应              |
| ------------------- | ------------------------ | ------------- | --------------------- |
| $K$                 | 关系健康度               | $[0.10,0.93]$ | `HeartbeatPrefs.k`    |
| $m$                 | 心情修正输入             | 实数          | `HeartbeatPrefs.mood` |
| $F$                 | 每日目标额度             | 条/日         | `DailyQuota.target`   |
| $s$                 | 当日已发送数量           | 条            | `DailyQuota.spent`    |
| $n$                 | 连续未回复的主动消息数量 | 非负整数      | `unrepliedCount`      |
| $\Delta$            | 距最近交互的时间         | 秒            | `idleSec`             |
| $\Delta t$          | 单次采样间隔             | 秒            | `tickSec`             |
| $\tau$              | 形状函数时间尺度         | 秒            | `tauSec`              |
| $w_h$               | 第 $h$ 个小时的权重      | $[0,1]$       | `TimeWeights`         |
| $b(t)$              | 繁忙时段修正系数         | 非负实数      | `BusySchedule.factor` |
| $\lambda(t)$        | 采样触发强度             | 每秒          | `Sample.lambdaPerSec` |
| $p_{\mathrm{tick}}$ | 本次采样命中概率         | $[0,0.9]$     | `Sample.pTick`        |

## 2. 现有计算模型

### 2.1 调用流程

```mermaid
flowchart TD
  Tick["HeartbeatRunner 周期检查"] --> Enabled{"对话允许主动消息？"}
  Enabled -->|否| Skip["跳过本次检查"]
  Enabled -->|是| Sample["HazardRate.sample 计算采样概率"]
  Sample --> Hit{"随机采样命中？"}
  Hit -->|否| Skip
  Hit -->|是| Local["冷却与交互状态检查"]
  Local --> Decision["ProactiveGate.decide"]
  Decision --> Allowed{"允许生成？"}
  Allowed -->|否| Audit["记录判定结果"]
  Allowed -->|是| Compose["ProactiveGate.compose"]
  Compose --> Persist["保存消息与更新时间戳"]
  Persist --> Quota["累计已发送额度"]
  Quota --> Notify["按通知条件发送通知"]
```

### 2.2 每日目标额度

$$
u=\operatorname{clip}\!\left(\frac{K-0.10}{0.83},0,1\right),
\qquad
F=F_{\min}+(F_{\max}-F_{\min})u^{\alpha}.
$$

参数 $\alpha$ 对应 `hb_k_strength`，当前实现将其限制在 $[0.2,3.0]$。因此配置中的零值不会表示“关闭关系影响”。$F_{\min}$ 和 $F_{\max}$ 分别由 `hb_freq_min`、`hb_freq_max` 提供，并以实际读取后的范围为准。

例如，取 $K=0.918$、$F_{\min}=5$、$F_{\max}=50$、$\alpha=0.2$，有 $u\approx0.9855$、$F\approx49.87$。

### 2.3 时间尺度与形状函数

$$
\begin{aligned}
\tau &= 3600\,\max(0.1,\mathrm{peakHours}),\\
x_{\mathrm{day}} &= \frac{86400}{\tau},\\
c &= 0.03\,\mathrm{reopen},\\
\Delta &= \frac{\max(0,t_{\mathrm{now}}-t_{\mathrm{last}})}{1000},\\
x &= \frac{\Delta}{\tau},\\
\phi(x) &= x^{1.6}e^{-x}+c\frac{x}{x+1}.
\end{aligned}
$$

时间戳 $t_{\mathrm{now}}$ 和 $t_{\mathrm{last}}$ 以毫秒存储；最近交互时间由用户消息与已发送主动消息的时间锚点确定。$\mathrm{peakHours}$ 对应 `hb_peak_hours`，$\mathrm{reopen}$ 对应 `hb_reopen`。

归一化系数为

$$
z=\max\!\left(10^{-6},\int_0^{x_{\mathrm{day}}}\phi(u)\,du\right).
$$

实现使用 240 段中点积分：

$$
\delta x=\frac{x_{\mathrm{day}}}{240},\qquad
z\approx\max\!\left(10^{-6},\delta x\sum_{i=0}^{239}\phi\!\left((i+\tfrac12)\delta x\right)\right).
$$

- $x^{1.6}e^{-x}$ 在 $x=1.6$ 处达到峰值，随后指数衰减；该结论只针对这一项，完整函数的峰值还受 $c$ 影响。
- 当 $x\to\infty$ 时，$cx/(x+1)\to c$，提供长期静置下的基线强度。该项本身不构成事件间隔分布的重尾证明。

### 2.4 时段权重与额度进度

$$
\begin{aligned}
w(t) &= w_{h(t)}\,b(t),\\
W &= \max\!\left(10^{-6},\sum_{h=0}^{23}w_h\right),\\
r_{\mathrm{hour}}(t) &= \frac{F\,w(t)}{W}.
\end{aligned}
$$

若当前小时为 $h$、分钟数为 $\mu$，则当日预期进度为

$$
a(t)=\operatorname{clip}\!\left(
\frac{\displaystyle\sum_{j=0}^{h-1}w_j+w_h\mu/60}{W},0,1
\right).
$$

实际进度差及补偿系数为

$$
d=\max(0,F\,a(t)-s),\qquad
f_{\mathrm{catch}}=
\begin{cases}
1+\min(d/2,2), & d>0.05,\\
1, & d\le0.05.
\end{cases}
$$

$f_{\mathrm{catch}}$ 的最大值为 $3$。当 $w(t)\le0$ 时，当前实现直接返回零概率，并按 `accrueDebt` 更新额度差额。

### 2.5 未回复衰减与心情修正

$$
f_{\mathrm{retire}}=
\max\!\left(0.25,
\left(\frac{1}{1+0.5\rho}\right)^{\max(n-1,0)}\right),
\qquad
f_{\mathrm{mood}}=\operatorname{clip}(1+m,0.2,2.0).
$$

$\rho$ 对应 `hb_retire`。未回复数量增加时，调度强度按该因子衰减；关系与心情仍由角色系统计算。

### 2.6 最终强度与采样概率

$$
\lambda_{\mathrm{base}}=
\frac{r_{\mathrm{hour}}}{3600}
f_{\mathrm{catch}}f_{\mathrm{retire}}f_{\mathrm{mood}}.
$$

定义剩余额度 $q=\max(0,F-s)$，则

$$
f_{\mathrm{quota}}=
\begin{cases}
0, & q=0,\\
\min(1,q/3+0.15), & q>0.
\end{cases}
$$

$$
\boxed{
\lambda=\lambda_{\mathrm{base}}f_{\mathrm{quota}}\frac{\phi(x)}{z},
\qquad
p_{\mathrm{tick}}=\operatorname{clip}(\lambda\Delta t,0,0.9)
}
$$

`Sample.lambdaPerSec` 保存上述最终 $\lambda$，已包含额度因子和形状归一化。该值不是 $\lambda_{\mathrm{base}}$。时段权重或剩余额度为零时，最终触发概率也可以为零。

## 3. 模型判定与消息生成

| 阶段     | 输入                                                       | 输出与失败处理                     |
| -------- | ---------------------------------------------------------- | ---------------------------------- |
| 本地检查 | 对话开关、休眠状态、交互状态和冷却时间                     | 条件不满足时跳过                   |
| 模型判定 | 时间、静置时长、未回复数量、关系、心情、通知摘要和近期对话 | 允许标志与理由；解析失败按拒绝处理 |
| 消息生成 | 角色提示词、当前状态、判定理由和长度约束                   | 文本；空结果不应计为已发送         |
| 持久化   | 对话 ID、消息文本与时间戳                                  | 成功保存后更新发送记录与额度       |

模型判定的调用间隔由 `GATE_COOLDOWN_MS` 控制。模型输入中的角色设定与情绪描述保持产品语义；调度层只消费相应结果。

## 4. 每日候选计划提案

### 4.1 职责划分

现有模型将时段权重与静置形状共同乘入触发强度。v2 提案先依据时段权重生成候选时刻，再在候选窗口中使用静置概率调制。

```mermaid
flowchart TD
  Config["每日目标与时段配置"] --> Plan["生成当日候选计划"]
  Plan --> Due{"候选窗口有效？"}
  Due -->|未到期| Wait["等待下一次检查"]
  Due -->|已过期| Expire["标记失效，不补发"]
  Due -->|窗口内| Idle["按静置时长计算触发概率"]
  Idle --> Sample{"采样命中？"}
  Sample -->|否| Wait
  Sample -->|是| Budget{"模型调用预算可用？"}
  Budget -->|否| Wait
  Budget -->|是| Gate["模型判定"]
  Gate --> Result{"允许发送？"}
  Result -->|否| Record["记录拒绝结果"]
  Result -->|是| Send["生成、持久化与通知"]
```

### 4.2 候选生成

$$
N=\operatorname{round}(F),\qquad
\widetilde w_h=w_hb_h.
$$

仅对 $\widetilde w_h>0$ 的时段进行累计权重分层采样，生成 $N$ 个候选。若相邻候选间隔小于设定值，则需执行冲突处理。候选时间和窗口宽度随计划持久化。

候选窗口内的概率为

$$
p_{\mathrm{slot}}=
\operatorname{clip}\!\left(
\frac{\phi(\Delta/\tau)}{\phi_{\mathrm{peak}}},p_{\min},1
\right).
$$

计划生成的是候选数量，不能保证成功发送数量等于 $N$。模型拒绝、窗口失效、应用停机和生成失败均可能减少实际发送量。

### 4.3 约束与待决问题

| 项目         | 设计约束或待决事项                                           |
| ------------ | ------------------------------------------------------------ |
| 候选状态     | 待触发、已处理、已失效应可区分，过期候选不补发               |
| 重试策略     | “每候选最多一次模型判定”与“拒绝后窗口内重试”只能选定一种规则 |
| 调用预算     | 候选数量、单候选重试次数和每日调用预算需共同校验             |
| 最小间隔     | 目标数量过高时可能与最小候选间隔冲突，需定义冲突处置         |
| 长期静置候选 | 若保留独立候选，应计入预算并遵守有效时段配置                 |
| 时段配置     | 权重为零时排除该时段；权重非零时仍可能产生候选               |
| 时间锚点     | 用户消息、已发送消息和设置操作使用独立时间戳                 |

候选模型不改变角色、情绪、关系状态或提示词内容。实施前需确定状态转换、重试、额度核算与重启恢复语义。
