# -*- coding: utf-8 -*-
"""Deduplicate memory candidates and produce an import list."""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
SRC = DATA / "memories.json"
OUT = DATA / "memories_final.json"


TOPICS = {
    "护肤": ("凡士林", "皮肤", "起皮", "干燥", "保湿", "敏感肌"),
    "低血压": ("低血压", "低血糖", "晕", "心率", "血压"),
    "身份": ("男娘", "变性", "性别", "极客", "女性化", "白丝", "腿环", "内裤", "连裤袜", "睡裙", "女装"),
    "学业": ("学校", "住宿生", "早读", "英语", "单词", "作业", "作文", "背诵", "课"),
    "饮食": ("零食", "吃饭", "订餐", "A餐", "蛋挞", "甜食", "碳水", "好特卖", "食物"),
    "作息": ("熬夜", "失眠", "睡眠", "睡", "作息", "补觉", "赖床"),
    "通勤": ("地铁", "通勤", "换乘", "出门", "雨伞", "共享单车"),
    "关系": ("大肥鱼", "陪伴", "撒娇", "想念", "依赖", "抱"),
    "身体疼痛": ("手指痛", "脸痛", "关节", "疼痛", "鼻子", "伤口"),
    "隐私": ("隐私", "防窥", "审查", "风控"),
    "经济": ("零花钱", "钱", "开销"),
}


CONFLICTS = [
    ("身高约1.6米", "身高约1米42", "身高冲突：1.6 米与该用户其他描述更一致，弃 1.42"),
]


def topic_of(text: str):
    hits = []
    for tag, kws in TOPICS.items():
        if any(k in text for k in kws):
            hits.append(tag)
    return hits


def bigram_jaccard(a: str, b: str) -> float:
    """Compute Jaccard similarity over character bigrams."""
    def grams(s):
        s = "".join(ch for ch in s if ch.isalnum() or "\u4e00" <= ch <= "\u9fff")
        return {s[i: i + 2] for i in range(len(s) - 1)} or {s}
    ga, gb = grams(a), grams(b)
    if not ga or not gb:
        return 0.0
    return len(ga & gb) / len(ga | gb)


def strip_topic(text: str, tag: str) -> str:
    """Remove topic labels while preserving personal information."""
    s = text
    for kw in TOPICS.get(tag, ()):
        s = s.replace(kw, "")

    for filler in ("用户", "的", "是", "有", "会", "在", "了", "，", "。", "、", "且", "和", "身体", "状况", "情况"):
        s = s.replace(filler, "")
    return s.strip()



MERGE_SIM = 0.5


def main():
    items = json.loads(SRC.read_text(encoding="utf-8"))


    kept = [x for x in items if x["type"] != 2]
    dropped_events = len(items) - len(kept)


    notes = []
    for keep, drop, why in CONFLICTS:
        before = len(kept)
        kept = [x for x in kept if drop not in x["content"]]
        if len(kept) < before:
            notes.append(why)


    by_topic = {}
    no_topic = []
    for x in kept:
        tags = topic_of(x["content"])
        if not tags:
            no_topic.append(x)
        else:

            by_topic.setdefault(tags[0], []).append(x)

    merged = []
    for tag, group in by_topic.items():



        buckets = []
        for x in sorted(group, key=lambda i: -len(i["content"])):
            core = strip_topic(x["content"], tag)
            placed = False
            for b in buckets:
                bcore = strip_topic(b[0]["content"], tag)

                if not core or not bcore or bigram_jaccard(core, bcore) >= MERGE_SIM:
                    b.append(x)
                    placed = True
                    break
            if not placed:
                buckets.append([x])

        for b in buckets:
            best = b[0]
            item = dict(best)
            item["importance"] = max(y["importance"] for y in b)
            item["topic"] = tag
            item["merged_from"] = len(b)
            merged.append(item)

    merged.extend(no_topic)


    merged.sort(key=lambda x: -x["importance"])
    OUT.write_text(json.dumps(merged, ensure_ascii=False, indent=2), encoding="utf-8")

    print(f"原始 {len(items)} 条")
    print(f"  丢弃事件(type=2): -{dropped_events}")
    for n in notes:
        print(f"  冲突消解: {n}")
    print(f"  簇内去重后: {len(merged)} 条")
    print(f"→ {OUT}")
    from collections import Counter
    print("主题分布:", Counter(x.get("topic", "未分类") for x in merged))
    print("\n=== 最终清单 ===")
    for i, x in enumerate(merged):
        print(f"{i + 1:2d}. [{x['type']}] {x['importance']:.2f} [{x.get('topic', '')}] {x['content']}")


if __name__ == "__main__":
    main()
