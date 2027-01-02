# Factor QI：回复概率模型

本文定义关系、时段、连续对话时长、消息频率及心情对回复概率的计算方式。好感、信任和心情等名称属于角色产品模型；以下公式描述其数值映射，不将其解释为运行时组件的主观状态。

本文记录设计模型。当前 Android `FactorQI.kt` 使用的公式与该模型不同，区别见第 8 节。

## 1. 总体公式

$$
P=\operatorname{clip}\!\left(
\min\!\left(K\,\Omega(t)\,C(s)+M,\ G(n,s)\right),
0.01,1\right),
$$

其中

$$
\operatorname{clip}(x,a,b)=\min(b,\max(a,x)).
$$

| 符号        | 含义               | 单位或范围    |
| ----------- | ------------------ | ------------- |
| $P$         | 本次回复概率       | $[0.01,1]$    |
| $K$         | 关系健康度         | $[0.10,0.93]$ |
| $t$         | 当前小时数         | $[0,24)$      |
| $s$         | 当前连续对话段时长 | 秒            |
| $n$         | 当前连续对话段轮次 | 非负整数      |
| $\Omega(t)$ | 昼夜倍率           | $[0.2,1]$     |
| $C(s)$      | 连续时长抑制       | $[0.45,1]$    |
| $G(n,s)$    | 高频消息抑制项     | $(0,1)$       |
| $M$         | 心情修正量         | $[-0.5,0.5]$  |

心情项参与频率限制之前的加和。最终概率仍受 $0.01$ 下限约束，因此当 $G<0.01$ 时，最终概率为下限值，不能表述为始终满足 $P\le G$。

## 2. 饱和映射与关系健康度

$$
\operatorname{sat}(v,\mu,y)
=\frac12+\frac12\tanh\!\left(\frac{v-\mu}{y}\right),
\qquad y>0.
$$

当 $v=\mu$ 时，映射结果为 $0.5$。

$$
\begin{aligned}
A &= \operatorname{sat}(\mathrm{affection},160,180),\\
R &= \operatorname{sat}(\mathrm{trust},160,160),\\
H &= \operatorname{sat}(\mathrm{history},120,200),\\
K &= \operatorname{clip}(0.02+0.50A+0.34R+0.10H,0.10,0.93).
\end{aligned}
$$

| 输入        | 权重   | 角色模型含义 |
| ----------- | ------ | ------------ |
| `affection` | $0.50$ | 好感度       |
| `trust`     | $0.34$ | 信任值       |
| `history`   | $0.10$ | 历史交互量   |
| 常数项      | $0.02$ | 基线         |

## 3. 昼夜倍率

$$
\Omega(t)=
\begin{cases}
0.2+0.8\left(1-\dfrac{t+4}{5}\right)^2, & 0\le t<1,\\
0.2+0.8\left(\dfrac{t-1}{6}\right)^{1.2}, & 1\le t<7,\\
1, & 7\le t<20,\\
0.2+0.8\left(1-\dfrac{t-20}{5}\right)^2, & 20\le t<24.
\end{cases}
$$

该函数在凌晨 1 点取最小值 $0.2$，白天保持 $1$，晚间按分段曲线下降。

## 4. 连续对话时长与静置恢复

令 $h=s/3600$，则

$$
C(s)=
\begin{cases}
1, & h\le0.5,\\
0.45+0.55e^{-2.6(h-0.5)}, & h>0.5.
\end{cases}
$$

静置恢复模型使用分钟为单位的间隔 $d$：

$$
C_{\mathrm{after}}=\min(1,C_{\mathrm{before}}+0.01d).
$$

例如，若 $C_{\mathrm{before}}=0.60$、$d=30$，恢复后为 $0.90$。恢复公式与连续对话段计时分别处理；调用层需明确何时结算，避免重复累计相同时间区间。

## 5. 消息频率限制

$$
f=\frac{n}{\max(s,60)/60},\qquad
G(n,s)=\frac{1}{1+e^{2.6(f-5.533)}}.
$$

$f$ 的单位为轮/分钟。最小观察窗口为 60 秒，避免初始时长接近零导致频率异常增大。高频场景下降低 $G$，最终仍应用总公式的概率下限。

## 6. 心情修正

$$
M=\operatorname{clip}(\operatorname{moodMap}(\mathrm{mood}),-0.5,0.5).
$$

| 心情标签    | $M$     | 心情标签    | $M$     |
| ----------- | ------- | ----------- | ------- |
| 平静 / 中性 | $0$     | 疲惫        | $-0.10$ |
| 沉稳        | $+0.08$ | 冷淡        | $-0.15$ |
| 温柔        | $+0.12$ | 低落        | $-0.18$ |
| 愉悦 / 欣慰 | $+0.18$ | 委屈        | $-0.20$ |
| 开心 / 快乐 | $+0.22$ | 难过 / 沮丧 | $-0.22$ |
| 欢喜 / 满足 | $+0.24$ | 失望 / 烦躁 | $-0.26$ |
| 欣喜        | $+0.26$ | 生气        | $-0.30$ |
| 幸福        | $+0.28$ | 愤怒 / 厌恶 | $-0.34$ |
| 雀跃        | $+0.30$ | 未登记标签  | $0$     |

心情标签及其映射是角色行为参数。扩展标签时仍需保持修正量范围，并与调用端的枚举或文本匹配规则一致。

## 7. 计算流程

```mermaid
flowchart LR
  Message["用户消息"] --> Inputs["读取角色状态、时钟与会话统计"]
  Inputs --> Relation["好感、信任与历史映射为 K"]
  Inputs --> Clock["时段倍率"]
  Inputs --> Duration["连续对话时长抑制"]
  Inputs --> Mood["心情修正"]
  Inputs --> Frequency["消息频率限制"]
  Relation --> Combine["加权合成与范围截断"]
  Clock --> Combine
  Duration --> Combine
  Mood --> Combine
  Frequency --> Combine
  Combine --> Sample["按最终概率决定是否进入回复流程"]
```

## 8. Android 实现范围

`android/app/src/main/java/com/yoruprism/app/domain/heartbeat/FactorQI.kt` 当前使用余弦昼夜函数及按时间指数衰减的会话因子：

$$
\Omega_{\mathrm{android}}(t)
=0.2+0.8\frac{1+\cos\!\left(2\pi(t-13)/24\right)}{2}.
$$

设 $a$ 为传入的活动间隔，单位为分钟：

$$
C_{\mathrm{android}}(a)=
\begin{cases}
1, & a\le30,\\
\max(0.45,0.85^{(a-30)/10}), & a>30.
\end{cases}
$$

其 `p` 方法在关系值或时间锚点无效时返回零，否则计算

$$
P_{\mathrm{android}}=
\operatorname{clip}\!\left(K\,\Omega_{\mathrm{android}}\,C_{\mathrm{android}}+M,0.01,1\right).
$$

该方法未包含本设计中的 $G(n,s)$。主动消息调度的 `HazardRate` 使用独立公式，不能将以上回复概率直接视为心跳采样概率。
