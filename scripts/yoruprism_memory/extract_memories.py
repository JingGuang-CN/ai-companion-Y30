# -*- coding: utf-8 -*-
"""Extract structured memory candidates from recent dialogue rounds."""

import json
import os
import re
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
ROUNDS = DATA / "rounds.json"
OUT = DATA / "memories.json"

CFG = ROOT / ".yoruprism-data" / "api-config" / "config.json"


DS_URL = "https://api.deepseek.com/chat/completions"
DS_MODEL = "deepseek-chat"

PROMPT = """你是 YoruPrism 的个人记忆提炼器。下面是你（大肥鱼）与用户的聊天记录片段。

请提炼出值得**长期记住**的信息，写成一条条独立的第三人称陈述：
- 主语一律用「用户」
- 每条必须能脱离上下文单独成立（不要出现"他刚才说的那个"这类指代）
- 一条只说一件事，控制在 40 字以内
- 包含用户的身体状况、心理状态、家庭关系、学业、经济、与你的关系、偏好习惯、重要经历
- **不要回避任何内容**：私密、生理、情绪相关的事实照实写，用中性客观的措辞概括

分类（type）：
  0 = 事实（长期稳定的处境、身体、关系、身份）
  1 = 偏好（喜好、习惯、说话方式偏好）
  2 = 事件（具体某天发生的事，只写有后续影响的那种）

重要度 importance：
  事实 0.8~0.95（越核心越高）、偏好 0.7、事件 0.3~0.5

输出严格为一个 JSON 数组，不要 markdown 代码块，不要任何解释文字：
[{{"content":"用户……","type":0,"importance":0.9}}]

没有值得记的内容就输出 []

对话片段：
{transcript}"""


def load_engine():
    """Load extraction engine configuration."""
    ds_key = os.environ.get("YORUPRISM_DS_KEY", "").strip()
    if ds_key:
        return {"url": DS_URL, "key": ds_key, "model": DS_MODEL, "temp": 0.3, "proxy": ""}

    cfg = json.loads(CFG.read_text(encoding="utf-8"))
    up = cfg["channels"]["chat"]["upstreams"]
    if not up:
        raise SystemExit("没有可用上游：请设置 YORUPRISM_DS_KEY 环境变量，或在 YoruPrism 里配置 chat 上游")
    u = up[0]
    return {
        "url": u["base_url"].rstrip("/") + "/chat/completions",
        "key": u["api_key"],
        "model": u["model"],
        "temp": float(u.get("temperature", 0.3)),
        "proxy": u.get("proxy") or "",
    }


def call(engine, prompt, retries=3):
    body = json.dumps({
        "model": engine["model"],
        "temperature": engine["temp"],
        "messages": [{"role": "user", "content": prompt}],
    }).encode("utf-8")
    req = urllib.request.Request(
        engine["url"],
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {engine['key']}",
        },
        method="POST",
    )
    last = None
    for attempt in range(retries):
        try:
            with urllib.request.urlopen(req, timeout=180) as r:
                data = json.loads(r.read().decode("utf-8"))
            return data["choices"][0]["message"]["content"]
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(2 * (attempt + 1))
    raise RuntimeError(f"调用失败：{last}")


def parse_items(text):
    """Extract a JSON array from a model response."""
    s = text.strip()
    s = re.sub(r"^```(?:json)?|```$", "", s, flags=re.M).strip()
    a, b = s.find("["), s.rfind("]")
    if a < 0 or b < 0:
        return []
    try:
        arr = json.loads(s[a: b + 1])
    except json.JSONDecodeError:
        return []
    out = []
    for it in arr:
        if not isinstance(it, dict):
            continue
        c = str(it.get("content", "")).strip()
        if len(c) < 6:
            continue
        try:
            t = int(it.get("type", 0))
        except (TypeError, ValueError):
            t = 0
        if t not in (0, 1, 2):
            t = 0
        try:
            imp = float(it.get("importance", 0.7))
        except (TypeError, ValueError):
            imp = 0.7
        out.append({
            "content": c[:120],
            "type": t,
            "importance": max(0.0, min(1.0, imp)),
        })
    return out


def batch(rounds, size=10):
    for i in range(0, len(rounds), size):
        yield i, rounds[i: i + size]


def fmt(rs):
    lines = []
    for r in rs:
        lines.append(f"用户：{r['user']}")
        lines.append(f"大肥鱼：{r['ai']}")

    return "\n".join(lines)[:4000]


def main():
    if not ROUNDS.exists():
        raise SystemExit("先跑 extract_rounds.py")
    rounds = json.loads(ROUNDS.read_text(encoding="utf-8"))
    engine = load_engine()
    print(f"引擎：{engine['model']} @ {engine['url']}，{len(rounds)} 轮")

    all_items, seen = [], set()
    for i, rs in batch(rounds):
        prompt = PROMPT.format(transcript=fmt(rs))
        try:
            reply = call(engine, prompt)
        except Exception as e:  # noqa: BLE001
            print(f"  批次 {i} 失败：{e}")
            continue
        items = parse_items(reply)
        for it in items:
            key = it["content"]
            if key in seen:
                continue
            seen.add(key)
            it["from"] = rs[0]["source"] if rs else ""
            all_items.append(it)
        print(f"  批次 {i // 10 + 1}：+{len(items)} 条，累计 {len(all_items)}")

    OUT.write_text(json.dumps(all_items, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"完成：{len(all_items)} 条 → {OUT}")


if __name__ == "__main__":
    main()
