# -*- coding: utf-8 -*-
"""Extract recent dialogue rounds from exports delimited by assistant markers."""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
SRC = ROOT / "docs" / "记忆" / "记忆3.txt"

MARK = "本回答由 AI 生成"
ROUNDS = 100



THINK_HEADS = (
    "起草回复", "制定回复策略", "制定策略", "分析用户", "分析用户的", "分析", "解析",
    "确定AI角色", "确定回复", "确定AI", "构思回复", "拟写回复", "草拟回复", "草拟",
    "情绪状态", "限制条件", "上下文：", "上下文", "精简字数", "需要回答", "我们需要回答",
    "用户说", "用户陈述", "用户之前", "角色：", "紧迫性", "字数限制", "回复策略",
    "注意事项", "用户可能", "这段对话", "识别图片", "画面", "评估", "判断AI立场",
    "医学", "生理", "背景", "现在描述", "用户已", "用户提", "字数", "极简", "控制",
    "肯定", "提醒", "收尾", "共情", "鼓励", "检查字数", "检查", "统计",
)


def is_think(line: str) -> bool:
    s = line.strip()
    return any(s.startswith(h) for h in THINK_HEADS)


def clean_block(lines):
    """Return the user prompt and assistant reply from one delimited block."""
    body = []
    for idx, l in enumerate(lines):
        s = l.strip()
        if not s:
            continue
        if MARK in s:
            continue
        if is_think(s):
            body.append((idx, None))
            continue
        if re.match(r"^用户(陈述|说)[：:]", s):
            body.append((idx, None))
            continue
        body.append((idx, s))
    if not body:
        return "", ""


    first_text_idx = next((k for k, (_, s) in enumerate(body) if s), None)
    if first_text_idx is None:
        return "", ""
    user = body[first_text_idx][1]


    after = body[first_text_idx + 1:]
    last_think = max((k for k, (_, s) in enumerate(after) if s is None), default=None)

    if last_think is None:

        reply_lines = [s for _, s in after if s]
    else:

        reply_lines = [s for _, s in after[last_think + 1:] if s]

    if not reply_lines:

        reply_lines = [s for _, s in after if s]
    if not reply_lines:
        return user, ""



    tail = reply_lines[-3:]
    keep = [tail[-1]]
    for prev in reversed(tail[:-1]):
        if prev in keep[-1] or keep[-1] in prev:
            continue
        common = len(set(prev) & set(keep[-1])) / max(1, len(set(keep[-1])))
        if common > 0.6:
            continue
        keep.insert(0, prev)
    return user, "".join(keep).strip()


def main():
    lines = SRC.read_text(encoding="utf-8", errors="replace").split("\n")
    marks = [i for i, l in enumerate(lines) if MARK in l]
    print(f"{SRC.name}: {len(lines)} 行，标记 {len(marks)} 处")
    if len(marks) < ROUNDS + 1:
        raise SystemExit(f"标记不足 {ROUNDS + 1} 个，无法取 {ROUNDS} 轮")


    picked = marks[-(ROUNDS + 1):]
    rounds = []
    for k in range(len(picked) - 1):
        a, b = picked[k], picked[k + 1]
        user, ai = clean_block(lines[a + 1: b])
        if not ai:
            continue
        rounds.append({
            "user": user,
            "ai": ai,
            "source": f"{SRC.name}:L{a + 2}-L{b}",
        })



    tail_start = marks[-1] + 1
    tail_turns = []
    i = tail_start
    n = len(lines)
    while i < n:
        s = lines[i].strip()
        j = i + 1
        while j < n and not lines[j].strip():
            j += 1
        nxt = lines[j].strip() if j < n else ""
        if s and len(s) <= 200 and not is_think(s) and any(
            nxt.startswith(h) for h in ("分析用户", "起草回复", "制定回复策略", "情绪状态",
                                        "确定AI角色", "构思回复", "拟写回复", "判断AI立场")
        ):
            tail_turns.append(i)
        i += 1
    for t, start in enumerate(tail_turns):
        end = tail_turns[t + 1] if t + 1 < len(tail_turns) else n
        user, ai = clean_block(lines[start + 1: end])
        if not ai:
            continue
        rounds.append({
            "user": lines[start].strip(),
            "ai": ai,
            "source": f"{SRC.name}:L{start + 1}-L{end}",
        })


    rounds = rounds[-ROUNDS:]

    DATA.mkdir(parents=True, exist_ok=True)
    (DATA / "rounds.json").write_text(
        json.dumps(rounds, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"提取 {len(rounds)} 轮 → {DATA / 'rounds.json'}")
    print("\n第 1 轮:", rounds[0]["source"])
    print("  user:", rounds[0]["user"][:60])
    print("  ai  :", rounds[0]["ai"][:60])
    print("\n末 1 轮:", rounds[-1]["source"])
    print("  user:", rounds[-1]["user"][:60])
    print("  ai  :", rounds[-1]["ai"][:60])


if __name__ == "__main__":
    main()
