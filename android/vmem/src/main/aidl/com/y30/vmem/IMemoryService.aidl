package com.y30.vmem;

// 记忆条目（跨进程传给主包展示/注入）
parcelable MemoryHit;

// 向量记忆服务：主包 Y30 绑定本副包后通过这些方法读写记忆。
// 副包负责 embedding + 存储 + 三态衰减 + 检索；主包只负责总结生成文本与注入。
interface IMemoryService {
    // 编码文本 → 512 维 L2 归一化浮点向量（供调试/验证，主包一般用不到）
    float[] embed(String text);

    // 写入一条记忆：content 为第三人称陈述；type 0=事实 1=偏好 2=事件；
    // importance 为初始重要度 w_m（0~1）。内部完成 embedding，返回新条目的 id。
    long write(String content, int type, float importance);

    // 检索：以 query 为查询文本，返回按 S=Sim×w_m×T 排序的 Top-K（仅 Sim≥0.75 注入，
    // 按黑曜石蓝图：每轮筛选相似度≥75%的向量），并顺便推进全库三态流转。
    List<MemoryHit> search(String query, int topK);

    // 全部记忆（按 id 倒序），带 kp / dim 等展示字段。用于记忆查看页。
    List<MemoryHit> listAll();

    // 删除一条；返回是否删到。
    boolean delete(long id);

    // 清空全部记忆；返回删除条数。
    int clear();
}