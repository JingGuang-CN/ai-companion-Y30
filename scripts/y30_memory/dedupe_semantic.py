# -*- coding: utf-8 -*-
"""
Y30 记忆导入 · 第三步（最终）：让模型做语义级去重合并。

## 为什么不用纯规则合并
实测规则合并（字符二元组 Jaccard + 主题词剥离）只能压掉"完全同义"的条目，
像「用户皮肤为干性敏感肌，冬季脸部容易起皮」「用户脸部起皮疼痛，需要涂凡士林护理」
这类**部分重叠**的条目压不掉——但它们进向量库后会在同一查询下同时命中，浪费 Top-K 名额。
语义级合并必须靠模型判断"这两条是不是在说同一件事"。

## 做法
1. 丢弃事件（type=2）：半衰期仅 1 小时，入库即死，没有召回价值；
2. 把剩余条目整体交给 DeepSeek，要求：
   - 合并同义/重叠条目（保留信息最全的表述，可适度改写让一条覆盖两件事）；
   - 消解矛盾（如身高冲突，保留更可信的一条）；
   - 保持 type 与 importance 合理；
3. 输出 memories_final.json。

输出：docs/记忆-导入/memories_final.json
"""
import json
import os
import sys
import time
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
SRC = DATA / "memories.json"
OUT = DATA / "memories_final.json"

DS_URL = "https://api.deepseek.com/chat/completions"
DS_MODEL = "deepseek-chat"

PROMPT = """下面是给 AI 伴侣「大肥鱼」准备的长期记忆条目候选（已初步提炼）。

请你做**最终整理**，输出一份干净、无冗余的记忆清单：

要求：
1. **合并同义或重叠的条目**：说的是同一件事的合并成一条，保留信息最全的表述；
   可以适度改写，让一条覆盖相关细节。例：
   - 「用户皮肤为干性敏感肌，冬季脸部容易起皮、疼痛」+「用户脸部起皮疼痛，需要涂凡士林护理」
     → 合并为「用户是干性敏感肌，冬季脸部容易起皮疼痛，需要涂凡士林护理」
2. **消解矛盾**：互相冲突的事实只保留更可信的一条（身高有多处不一致时以 1.6 米为准）。
3. **不要丢失独有信息**：如果两条各自含有不同细节（不同部位、不同任务），不要强行合并。
4. 每条保持第三人称、独立成句、40 字以内、主语用「用户」。
5. type：0=事实 1=偏好（不要用 2，事件已剔除）。
6. importance：事实 0.8~0.95，偏好 0.7；越核心越高。
7. 全量保留，**不要因为内容私密而删减**。

输出严格为一个 JSON 数组，不要 markdown 代码块，不要解释：
[{{"content":"用户……","type":0,"importance":0.9}}]

待整理条目：
{items}"""


def load_key():
    k = os.environ.get("Y30_DS_KEY", "").strip()
    if not k:
        raise SystemExit("请设置环境变量 Y30_DS_KEY（DeepSeek API Key）")
    return k


def call(key, prompt, retries=3):
    body = json.dumps({
        "model": DS_MODEL,
        "temperature": 0.2,
        "messages": [{"role": "user", "content": prompt}],
    }).encode("utf-8")
    last = None
    for attempt in range(retries):
        try:
            req = urllib.request.Request(
                DS_URL, data=body,
                headers={"Content-Type": "application/json", "Authorization": f"Bearer {key}"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=300) as r:
                data = json.loads(r.read().decode("utf-8"))
            return data["choices"][0]["message"]["content"]
        except Exception as e:  # noqa: BLE001
            last = e
            time.sleep(3 * (attempt + 1))
    raise RuntimeError(f"调用失败：{last}")


def parse(text):
    s = text.strip()
    i, j = s.find("["), s.rfind("]")
    if i < 0 or j < 0:
        return []
    try:
        arr = json.loads(s[i: j + 1])
    except json.JSONDecodeError:
        return []
    out = []
    for it in arr:
        if not isinstance(it, dict):
            continue
        c = str(it.get("content", "")).strip()
        if len(c) < 6:
            continue
        t = it.get("type", 0)
        try:
            t = int(t)
        except (TypeError, ValueError):
            t = 0
        if t not in (0, 1):
            t = 0
        try:
            imp = float(it.get("importance", 0.8))
        except (TypeError, ValueError):
            imp = 0.8
        out.append({"content": c[:120], "type": t, "importance": max(0.0, min(1.0, imp))})
    return out


def main():
    items = json.loads(SRC.read_text(encoding="utf-8"))
    # 1) 丢弃事件
    kept = [x for x in items if x["type"] != 2]
    print(f"原始 {len(items)} 条，丢弃事件 {len(items) - len(kept)} 条 → {len(kept)} 条待整理")

    key = load_key()
    listing = "\n".join(
        f"{n + 1}. [{x['type']}] {x['importance']:.2f} {x['content']}"
        for n, x in enumerate(kept)
    )
    reply = call(key, PROMPT.format(items=listing))
    final = parse(reply)
    if not final:
        raise SystemExit(f"模型未返回可解析结果，原始输出前 300 字：{reply[:300]}")

    final.sort(key=lambda x: -x["importance"])
    OUT.write_text(json.dumps(final, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"合并后 {len(final)} 条 → {OUT}")
    for n, x in enumerate(final):
        print(f"{n + 1:2d}. [{x['type']}] {x['importance']:.2f} {x['content']}")


if __name__ == "__main__":
    main()
