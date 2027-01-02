# -*- coding: utf-8 -*-
"""Import original dialogue rounds into the Android conversation store."""
import json
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
ROUNDS = DATA / "rounds.json"


ROUND_GAP_SEC = 180


def main():
    rounds = json.loads(ROUNDS.read_text(encoding="utf-8"))
    if not rounds:
        raise SystemExit("rounds.json 为空，先跑 extract_rounds.py")


    now_ms = int(time.time() * 1000)
    total = len(rounds)
    start_ms = now_ms - total * ROUND_GAP_SEC * 1000

    msgs = []
    for i, r in enumerate(rounds):
        base = start_ms + i * ROUND_GAP_SEC * 1000

        if r.get("user"):
            msgs.append({"role": "user", "text": r["user"], "createdAt": base})
        if r.get("ai"):
            msgs.append({"role": "assistant", "text": r["ai"], "createdAt": base + 5000})


    (DATA / "messages.json").write_text(
        json.dumps(msgs, ensure_ascii=False, indent=2), encoding="utf-8"
    )


    def esc(s: str) -> str:
        return s.replace("'", "''")

    lines = ["-- YoruPrism 100 轮原始对话导入", "BEGIN TRANSACTION;"]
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
