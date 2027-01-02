# -*- coding: utf-8 -*-
"""Recover recent user/assistant dialogue rounds from exported transcripts."""

import json
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SRC = ROOT / "docs" / "记忆"
OUT_DIR = ROOT / "docs" / "记忆-导入"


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
    """Return user turns with their source line numbers."""
    turns = []
    n = len(lines)
    META = ("他们", "用户", "角色", "识别", "图片", "画面", "此人", "对方", "他正在", "她正在")
    for i in range(n):
        s = lines[i].strip()
        if not s or len(s) > 80:
            continue
        if is_think_head(s):
            continue

        if any(s.startswith(m) for m in META) or "用户" in s:
            continue

        if "大肥鱼" in s and re.search(r"大肥鱼(会|要|来|在|也|不|就|帮|陪)", s):
            continue

        if not re.search(r"[我你咱]|喵|吧|啊|呢|吗|嘛|哈|嘿|嘻|嗯|呀", s):
            continue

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
    """Select the assistant reply within the given source range, skipping reasoning text."""
    body = []
    for k in range(start, end):
        s = lines[k].strip()
        if not s:
            continue
        if is_think_head(s):
            continue

        if any(noise in s for noise in SYSTEM_NOISE):
            continue

        if re.match(r"^用户(陈述|说)[：:]", s):
            continue
        if s.startswith(("识别图片", "识别", "分析", "画面", "角色")):
            continue
        body.append(s)
    if not body:
        return ""


    tail = body[-3:]
    text = "".join(tail).strip() if all(len(t) < 40 for t in tail) else tail[-1]
    for m in REFUSAL_MARKERS:
        if m in text:
            return ""
    if len(text) < 6:
        return ""
    return text[:400]


def extract_last(rounds: int):
    """Collect dialogue rounds in source order and return the most recent ones."""
    files = load_files()
    timeline = []
    for name, lines in files:  # 1 → 2 → 3
        turns = find_user_turns(lines)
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
