# -*- coding: utf-8 -*-
"""
Y30 记忆导入 · 第三步：去重合并，输出最终入库清单。

## 为什么必须单独做这一步
抽取是按 10 轮一批独立跑的，模型不知道别的批次抽了什么，于是同一件事会被反复抽出来
（实测：凡士林护肤出现 8 次，低血压出现 6 次）。直接入库的后果是向量库里塞满近义条目，
召回时 Top-5 全被同一件事占满，等于把有限的召回位浪费掉。

## 合并策略
1. **关键词聚类**：给每条打上主题标签（健康/护肤/身份/学业/饮食/关系/作息/通勤/…）；
2. 同簇内按内容相似度归并，保留信息量最大（字符最多）的一条，重要度取簇内最大值；
3. 冲突消解：同一主题下互相矛盾的两条（如身高），保留更可信的一条并记入 conflicts；
4. 事件（type=2）半衰期只有 1 小时，且大部分无后续价值 —— 全部丢弃。

输出：docs/记忆-导入/memories_final.json
"""
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DATA = ROOT / "docs" / "记忆-导入"
SRC = DATA / "memories.json"
OUT = DATA / "memories_final.json"

# 主题标签：命中即归入该簇，用于抑制同簇重复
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

# 明确的冲突对：(保留, 丢弃, 理由)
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
    """字符二元组 Jaccard 相似度。"""
    def grams(s):
        s = "".join(ch for ch in s if ch.isalnum() or "\u4e00" <= ch <= "\u9fff")
        return {s[i: i + 2] for i in range(len(s) - 1)} or {s}
    ga, gb = grams(a), grams(b)
    if not ga or not gb:
        return 0.0
    return len(ga & gb) / len(ga | gb)


def strip_topic(text: str, tag: str) -> str:
    """去掉主题关键词，只留下这条记忆的「独有信息」。

    "用户有低血压，乘地铁时容易严重晕车" 去掉「低血压」后剩 "乘地铁容易晕车"；
    "用户有低血糖、低血压的身体状况"   去掉后剩 ""（没有独有信息 → 该被合并掉）。
    """
    s = text
    for kw in TOPICS.get(tag, ()):
        s = s.replace(kw, "")
    # 再剥掉通用壳
    for filler in ("用户", "的", "是", "有", "会", "在", "了", "，", "。", "、", "且", "和", "身体", "状况", "情况"):
        s = s.replace(filler, "")
    return s.strip()


# 同主题内「独有信息」重合到这个程度，就认为说的是同一件事
MERGE_SIM = 0.5


def main():
    items = json.loads(SRC.read_text(encoding="utf-8"))

    # 1) 丢弃事件
    kept = [x for x in items if x["type"] != 2]
    dropped_events = len(items) - len(kept)

    # 2) 显式冲突消解
    notes = []
    for keep, drop, why in CONFLICTS:
        before = len(kept)
        kept = [x for x in kept if drop not in x["content"]]
        if len(kept) < before:
            notes.append(why)

    # 3) 主题聚类去重：同簇只保留最长的一条 + 重要度取最大
    by_topic = {}
    no_topic = []
    for x in kept:
        tags = topic_of(x["content"])
        if not tags:
            no_topic.append(x)
        else:
            # 归到第一个命中的主题即可，避免一条被多个簇反复合并
            by_topic.setdefault(tags[0], []).append(x)

    merged = []
    for tag, group in by_topic.items():
        # 簇内语义归并：按字符二元组相似度聚成若干"说的是同一件事"的桶，
        # 每桶保留信息量最大（最长）的一条，重要度取桶内最大。
        # 只做「包含」判断是不够的——实测里 5 条低血压是彼此改写的同义句，谁都不包含谁。
        buckets = []
        for x in sorted(group, key=lambda i: -len(i["content"])):
            core = strip_topic(x["content"], tag)
            placed = False
            for b in buckets:
                bcore = strip_topic(b[0]["content"], tag)
                # 一方没有独有信息（纯复述主题），或双方独有信息高度重合 → 同一件事
                if not core or not bcore or bigram_jaccard(core, bcore) >= MERGE_SIM:
                    b.append(x)
                    placed = True
                    break
            if not placed:
                buckets.append([x])

        for b in buckets:
            best = b[0]  # 已按长度降序，第一个就是最强的
            item = dict(best)
            item["importance"] = max(y["importance"] for y in b)
            item["topic"] = tag
            item["merged_from"] = len(b)  # 记录合并了几条，便于事后核对
            merged.append(item)

    merged.extend(no_topic)

    # 4) 按重要度排序，输出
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
