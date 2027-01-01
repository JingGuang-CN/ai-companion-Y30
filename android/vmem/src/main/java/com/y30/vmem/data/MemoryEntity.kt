package com.y30.vmem.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/** 状态常量 */
object MemoryState {
    const val ACTIVE = 0
    const val DORMANT = 1
    const val OVER = 2
}

/** 类型常量（与蓝图的类型/初始权重对应） */
object MemoryType {
    const val FACT = 0       // 事实 0.8~0.9
    const val PREF = 1       // 偏好 0.7
    const val EVENT = 2      // 临时事件 0.3~0.5
}

/**
 * 记忆来源。用来回答两个问题：「这条记忆是谁写进来的」「要不要一键清掉某一类」。
 * 之前没有来源字段，导致通知捕获的支付信息混进记忆后无法批量清理，只能逐条删。
 */
object MemorySource {
    const val CHAT = 0       // 对话总结 / 即时提炼 / 意图刻录
    const val NOTIF = 1      // 通知监听捕获（他人消息）
    const val PHONE = 2      // 打电话时提炼
    const val SEED = 3       // 测试种子数据
    const val MANUAL = 4     // 用户手动写入（预留）
}

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val content: String,        // 第三人称陈述性文字
    val type: Int,              // MemoryType
    /**
     * 当前重要度 w_m (0~1)。
     *
     * 注意：**不再是 val**。旧实现写成 `val imp`，写入后再没有任何代码路径能改它，
     * 于是"权重会随使用/冷落变化"这件事在数据层就不可能发生。
     * 现在它会被 [com.y30.vmem.service.MemoryEngine] 按命中与时间做微调。
     */
    var imp: Float,
    val vec: ByteArray? = null, // 512维 L2 归一化向量（Blob）
    var state: Int,             // MemoryState
    var kp: Float,              // 持久度：dormant→over 判定用（<0.01 → over）
    /** 来源（[MemorySource]）。v1→v2 迁移时为旧数据补 CHAT。 */
    val source: Int = MemorySource.CHAT,
    /** 被有效检索（真的进了提示词）的累计次数——用来证明"这条记忆到底有没有被用上"。 */
    var hitCount: Int = 0,
    val createdAt: Long = 0,    // 毫秒
    var touchedAt: Long = 0     // 最近一次被触碰/唤醒/写入/命中的毫秒
) {
    /** 向量（解码）。避免在每次比较时重复解析，缓存在实体本地。 */
    @Transient
    @androidx.room.Ignore
    var vecF: FloatArray? = null
}
