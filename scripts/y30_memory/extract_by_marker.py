# -*- coding: utf-8 -*-
"""
Y30 · 按「AI 生成声明」标记切分，取最后 100 轮对话。

## 用户提出的方法（本脚本实现的就是它）
聊天转写里每段 AI 回复后面都跟着一行：

    本回答由 AI 生成，内容仅供参考，请仔细甄别

这就是天然的**轮次分隔符**——比按"思考头"结构推断可靠得多（旧实现因此把顺序都搞乱了）。
做法：
  1. 扫描该标记，记录所有行号（实测 记忆3.txt 有 159 处，平均间距 147 行）；
  2. 取最后 100 个标记；
  3. 标记 N-1 与标记 N 之间的内容 = 第 N 轮的用户发言 + 大肥鱼的回复。

## 为什么不能简单"截断末尾 4000 行"
实测：最后 100 个标记跨度 13626 行（从 L9784 到 L23410）。截 4000 行只能拿到约 30 轮。
所以这里按**标记数量**定位，而不是按固定行数。

## 输出
docs/记忆-导入/rounds.json
"""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
SRC = ROOT / "docs" / "记忆" / "记忆3.txt"

MARK = "本回答由 AI 生成"
ROUNDS = 100

# 思考段标记（AI 的内部推理，不是对话内容）
# 注意「分析用户输入」/「分析用户的输入」两种写法都出现过，用前缀族覆盖，别再逐个补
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
    """
    把两个标记之间的原始行，整理成 (用户发言, AI 回复)。

    真实转写里一个块可能含**两段 AI 输出**：
      [用户发言]
      [AI 直接回复]          ← 没有思考过程，直接说的话
      [用户再发一句]
      [思考段…]
      [AI 最终回复]          ← 有思考的终稿
    所以不能简单"取最后一行"或"拼最后三行"。这里的策略：
      - 用户发言 = 块首行（它必然是用户说的）；
      - AI 回复   = 最后一个思考段之后的连续正文（终稿），若块内没有思考段，则取块首行之后全部。
    """
    body = []      # (原始下标, 文本)
    for idx, l in enumerate(lines):
        s = l.strip()
        if not s:
            continue
        if MARK in s:
            continue
        if is_think(s):
            body.append((idx, None))   # 思考段：作分隔记，不参与正文
            continue
        if re.match(r"^用户(陈述|说)[：:]", s):
            body.append((idx, None))
            continue
        body.append((idx, s))
    if not body:
        return "", ""

    # 用户发言：块内第一段正文
    first_text_idx = next((k for k, (_, s) in enumerate(body) if s), None)
    if first_text_idx is None:
        return "", ""
    user = body[first_text_idx][1]

    # AI 回复：从「用户发言之后」找**最后一个思考分隔**，取其后第一段连续正文里的终稿
    after = body[first_text_idx + 1:]
    last_think = max((k for k, (_, s) in enumerate(after) if s is None), default=None)

    if last_think is None:
        # 块内没有思考段：用户之后的所有正文就是 AI 的直接回复
        reply_lines = [s for _, s in after if s]
    else:
        # 取最后一个思考段之后的连续正文（跳过后续思考分隔）
        reply_lines = [s for _, s in after[last_think + 1:] if s]

    if not reply_lines:
        # 兜底：思考段之后为空，则退回「用户发言之后的全部正文」
        reply_lines = [s for _, s in after if s]
    if not reply_lines:
        return user, ""

    # 终稿可能跨 2~3 行（每行一句），但不能再往前粘草稿。
    # 取最后连续 3 行，并去掉与后文高度重复的草稿行。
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

    # 取最后 ROUNDS+1 个标记，两两之间为一轮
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

    # 尾部补齐：最后一个标记之后往往还有 1~3 轮（转写没来得及打上标记就结束了）。
    # 用「紧接着思考头」判据把尾部剩余的用户发言切成轮次，取到文件末尾为止。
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

    # 尾部补齐可能超过 100，统一裁到最近 100 轮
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
