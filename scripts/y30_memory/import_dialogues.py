# -*- coding: utf-8 -*-
"""
Y30 · 100 轮原始对话导入（方法 C：复制，不动脑子）

## 目标
把 docs/记忆-导入/rounds.json 里的 100 轮原始对话，原样写进安卓端 Room 的 `messages` 表，
让它们在聊天界面与上下文装配里就像真的聊过一样存在。

## 为什么这样做可行
- 安卓端常驻上下文 = `dao.getAll().takeLast(HISTORY_MESSAGES)`，默认 20 **条**（= 10 轮）。
  100 轮里只有**最后约 10 轮**会真正进模型上下文，其余是历史档案/给记忆总结用的原料。
  用户已确认这一点，因此这里只要求"原样复制"，不需要压缩或摘要。
- `messages` 表结构极简：role / text / imagePath / audioPath / createdAt。
  没有时间信息的轮次，按 3 分钟一轮从早到晚倒推生成单调递增的时间戳。

## 产出
1. `docs/记忆-导入/messages.sql` —— 可直接 `sqlite3` 执行的 INSERT 语句（离线核对用）
2. 同时输出 `messages.json`，供 App 内的导入 receiver 读取（避免依赖 sqlite3 二进制）
"""
import json
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
ROUNDS = DATA / "rounds.json"

# 每轮（用户 + AI 两条消息）之间的间隔
ROUND_GAP_SEC = 180


def main():
    rounds = json.loads(ROUNDS.read_text(encoding="utf-8"))
    if not rounds:
        raise SystemExit("rounds.json 为空，先跑 extract_rounds.py")

    # 时间戳：从「现在 - 轮数*间隔」开始，逐轮递增，保证最后几轮最接近当前时间
    now_ms = int(time.time() * 1000)
    total = len(rounds)
    start_ms = now_ms - total * ROUND_GAP_SEC * 1000

    msgs = []
    for i, r in enumerate(rounds):
        base = start_ms + i * ROUND_GAP_SEC * 1000
        # 用户先说，AI 隔 5 秒回
        if r.get("user"):
            msgs.append({"role": "user", "text": r["user"], "createdAt": base})
        if r.get("ai"):
            msgs.append({"role": "assistant", "text": r["ai"], "createdAt": base + 5000})

    # 1) JSON（给 receiver 用）
    (DATA / "messages.json").write_text(
        json.dumps(msgs, ensure_ascii=False, indent=2), encoding="utf-8"
    )

    # 2) SQL（离线核对 / 备用）
    def esc(s: str) -> str:
        return s.replace("'", "''")

    lines = ["-- Y30 100 轮原始对话导入", "BEGIN TRANSACTION;"]
    for m in msgs:
        lines.append(
            "INSERT INTO messages (role, text, imagePath, audioPath, createdAt) VALUES "
            f"('{esc(m['role'])}', '{esc(m['text'])}', NULL, NULL, {m['createdAt']});"
        )
    lines.append("COMMIT;")
    (DATA / "messages.sql").write_text("\n".join(lines), encoding="utf-8")

    print(f"轮数 {total} → 消息 {len(msgs)} 条")
    print(f"  user: {sum(1 for m in msgs if m['role'] == 'user')}")
    print(f"  assistant: {sum(1 for m in msgs if m['role'] == 'assistant')}")
    print(f"  时间跨度: {time.strftime('%Y-%m-%d %H:%M', time.localtime(start_ms / 1000))} → "
          f"{time.strftime('%Y-%m-%d %H:%M', time.localtime(now_ms / 1000))}")
    print(f"→ {DATA / 'messages.json'}")
    print(f"→ {DATA / 'messages.sql'}")


if __name__ == "__main__":
    main()
