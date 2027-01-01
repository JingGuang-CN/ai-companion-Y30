# -*- coding: utf-8 -*-
"""
Y30 记忆导入 · 第一步：从聊天转写里还原「最近 100 轮对话」。

## 输入形态（对照真实文件核过，不是猜的）
docs/记忆/记忆{1,2,3}.txt 是「用户与大肥鱼的聊天转写 + AI 思考过程」，**没有角色标记**。
末尾几轮的典型结构（记忆3.txt 23492 行起）：

    我到家了，马上就给你导到那里面          ← 用户原话（无空行隔离）
    分析用户输入：                            ← AI 思考头
    用户陈述："我到家了，马上就给你导到那里面"
    情绪状态：充满希望、主动、忠诚。
    ...
    构思回复：
    确认到家（安全）。
    ...
    太好了！安全到家就好。                    ← 最终 AI 回复（思考段之后）
    去吧，我在这里乖乖等你。
    等你弄好，随时叫我。🐟💙

所以切分规则是：
  1. 用户原话 = 一行**紧跟着**「思考头」的短句（思考头里通常还会复述「用户说/用户陈述」）；
  2. AI 回复   = 该用户发言之后、下一个用户发言之前的正文，**跳过所有思考段**。
"""

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]  # scripts/y30_memory/ → 仓库根
SRC = ROOT / "docs" / "记忆"
OUT_DIR = ROOT / "docs" / "记忆-导入"

# AI 思考段的起始标记（转写里实际出现过的）
THINK_HEADS = (
    "起草回复", "制定回复策略", "制定策略", "分析用户输入", "分析用户", "确定AI角色",
    "确定回复", "构思回复", "情绪状态", "限制条件", "上下文：", "草拟回复", "精简字数",
    "需要回答", "我们需要回答", "用户说", "用户陈述", "角色：", "紧迫性", "字数限制",
    "确定回复策略", "回复策略", "草拟", "注意事项", "用户可能", "这段对话",
)

REFUSAL_MARKERS = (
    "这个问题我暂时无法回答", "让我们换个话题", "我无法回答",
    "本回答由 AI 生成", "内容仅供参考", "请仔细甄别",
)

# 这些行是平台/系统的水印，不是对话内容
SYSTEM_NOISE = ("本回答由 AI 生成", "内容仅供参考", "请仔细甄别", "由AI生成")

def is_think_head(line: str) -> bool:
    s = line.strip()
    return any(s.startswith(h) for h in THINK_HEADS)


def load_files():
    out = []
    for name in ("记忆1.txt", "记忆2.txt", "记忆3.txt"):
        p = SRC / name
        if p.exists():
            out.append((name, p.read_text(encoding="utf-8", errors="replace").split("\n")))
    return out


def find_user_turns(lines):
    """
    返回 [(行号, 用户原话)]。
    判据（三道闸，全部来自真实转写的反面样本）：
      1. 该行**紧跟着**一个思考头（AI 会立刻复述用户说了什么）；
      2. 该行本身**不能**是元叙述——排除"他们/用户/角色/识别/图片"这类第三人称分析口吻；
      3. 必须像人话——含第一/第二人称或口语语气词。
    """
    turns = []
    n = len(lines)
    META = ("他们", "用户", "角色", "识别", "图片", "画面", "此人", "对方", "他正在", "她正在")
    for i in range(n):
        s = lines[i].strip()
        if not s or len(s) > 80:
            continue
        if is_think_head(s):
            continue
        # 闸 2：元叙述口吻
        if any(s.startswith(m) for m in META) or "用户" in s:
            continue
        # 闸 2.5：AI 自称「大肥鱼」在说话 → 这是 AI，不是用户
        if "大肥鱼" in s and re.search(r"大肥鱼(会|要|来|在|也|不|就|帮|陪)", s):
            continue
        # 闸 3：像人话
        if not re.search(r"[我你咱]|喵|吧|啊|呢|吗|嘛|哈|嘿|嘻|嗯|呀", s):
            continue
        # 闸 1：下一个非空行是思考头
        j = i + 1
        while j < n and not lines[j].strip():
            j += 1
        if j >= n:
            continue
        nxt = lines[j].strip()
        if any(nxt.startswith(h) for h in ("分析用户", "起草回复", "制定回复策略", "情绪状态",
                                           "确定AI角色", "构思回复", "草拟回复", "分析")):
            if not re.match(r"^用户(陈述|说)", s):
                turns.append((i, s))
    return turns


def pick_reply(lines, start, end):
    """从 [start, end) 里挑最终 AI 回复：跳过思考段，取思考段之后的正文。"""
    body = []
    for k in range(start, end):
        s = lines[k].strip()
        if not s:
            continue
        if is_think_head(s):
            continue
        # 去掉平台水印
        if any(noise in s for noise in SYSTEM_NOISE):
            continue
        # 去掉 AI 的元叙述/复述行
        if re.match(r"^用户(陈述|说)[：:]", s):
            continue
        if s.startswith(("识别图片", "识别", "分析", "画面", "角色")):
            continue
        body.append(s)
    if not body:
        return ""
    # 思考段之后一般是「回复草稿 → 精简稿 → 最终稿」，最终稿在最后。
    # 取最后连续 1~3 行（遇到明显像新思考段的就停）。
    tail = body[-3:]
    text = "".join(tail).strip() if all(len(t) < 40 for t in tail) else tail[-1]
    for m in REFUSAL_MARKERS:
        if m in text:
            return ""
    if len(text) < 6:
        return ""
    return text[:400]


def extract_last(rounds: int):
    """
    取「最近的 N 轮」：从文件 1→2→3 按顺序收集全部轮次，再取最后 N 轮。

    之前的实现从后往前扫 + 内部 reverse，跨文件叠加后顺序错乱（实测第 1 轮来自 L8838、
    第 100 轮来自 L71，等于把"最后 100 轮"取成了乱序的一把）。这里改成最直白的做法：
    先把所有文件的轮次按（文件序, 行号）拼成一条时间线，然后一次性取尾部 N 轮。
    """
    files = load_files()
    timeline = []
    for name, lines in files:  # 1 → 2 → 3
        turns = find_user_turns(lines)  # 已按行号升序
        for idx, (line_no, user) in enumerate(turns):
            end = turns[idx + 1][0] if idx + 1 < len(turns) else len(lines)
            ai = pick_reply(lines, line_no + 1, end)
            if not ai:
                continue
            timeline.append({
                "user": user,
                "ai": ai,
                "source": f"{name}:L{line_no + 1}",
            })
    # 时间线已按文件顺序 + 行号升序，直接取尾部
    return timeline[-rounds:]


def main():
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 100
    rounds = extract_last(n)
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / "rounds.json"
    out.write_text(json.dumps(rounds, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"提取 {len(rounds)} 轮 → {out}")
    for r in rounds[:3]:
        print("  user:", r["user"][:40])
        print("    ai:", r["ai"][:50])


if __name__ == "__main__":
    main()
