package com.y30.app.notify

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ProfileV2

/**
 * 「谁来找我了」的开关（存 SharedPreferences）。
 *
 * 三个开关各管一件事、互不绑定：
 * - [enabled]：是否记录通知（关掉后服务立刻不再写任何记录，历史记录保留）；
 * - [proactive]：AI 是否可以在你离开聊天页时**主动提一句**"有人找你"（默认关）；
 * - [toMemory]：是否把记录写进向量记忆（**默认关**，见该方法注释里的事故说明）。
 *
 * 默认值刻意保守：数据缓存在本地 → 默认开；沉淀成长期记忆 → 默认关（需要用户明确同意）；
 * 主动打扰 → 默认关。
 */
object NotifCapturePrefs {

    private const val PREFS = "y30_notif_capture"
    private const val ENABLED = "enabled"
    private const val PROACTIVE = "proactive"
    private const val TO_MEMORY = "to_memory"

    /** 迁移标记：把"旧的默认开"降级成"新的默认关"，只做一次。 */
    private const val MIGRATED_DEFAULT_OFF = "migrated_memory_default_off"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
        // 注意：这里不能拿到 Context，迁移放在 [ensureMigrated] 里由首次读取时触发。
    }

    /**
     * 一次性迁移：老版本把 to_memory 的**默认值**设成 true，用户从没改过也会是 true。
     * 升级后必须主动把它关掉，否则"默认关"只对新装用户生效，老用户仍在往记忆里灌通知。
     *
     * 只迁移一次（用标记位），之后用户自己打开就不再被强行关掉。
     */
    fun ensureMigrated(ctx: Context) {
        val sp = p(ctx)
        if (sp.getBoolean(MIGRATED_DEFAULT_OFF, false)) return
        sp.edit()
            .putBoolean(TO_MEMORY, false)
            .putBoolean(MIGRATED_DEFAULT_OFF, true)
            .apply()
    }

    /** 是否记录通知（默认开，但服务本身需系统授权才会运行）。v2 起按对话取值。 */
    fun enabled(ctx: Context): Boolean = enabled(ctx, ConversationPrefs.currentId(ctx))

    /** 指定对话是否记录通知（心跳按 cid 跑时用这个，避免读到「当前对话」的值）。 */
    fun enabled(ctx: Context, cid: String): Boolean {
        val g = p(ctx).getBoolean(ENABLED, true)
        return ProfileV2.bool(ctx, cid, ProfileV2.N_ENABLED, g)
    }

    fun setEnabled(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_ENABLED, v)
        else p(ctx).edit().putBoolean(ENABLED, v).apply()
    }

    /**
     * 是否允许 AI 主动提"有人找你"（默认关）。
     * 即使打开，通知层仍会先走 AppVisibility：你正看着聊天页时不打扰。
     */
    fun proactive(ctx: Context): Boolean = proactive(ctx, ConversationPrefs.currentId(ctx))

    fun proactive(ctx: Context, cid: String): Boolean {
        val g = p(ctx).getBoolean(PROACTIVE, false)
        return ProfileV2.bool(ctx, cid, ProfileV2.N_PROACTIVE, g)
    }

    fun setProactive(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_PROACTIVE, v)
        else p(ctx).edit().putBoolean(PROACTIVE, v).apply()
    }

    /**
     * 是否把通知内容写入**向量记忆**（默认**关**）。
     *
     * 为什么改成默认关：2026-10 的真实事故——通知内容里混着微信支付、验证码、
     * 配送通知、公众号推文，一旦进长期记忆，AI 会把它们当成"用户身上发生的事实"
     * （当时它以为用户点了 20 块外卖）。通知**仍会本地记录**（read_notifications 可现查），
     * 但默认不沉淀成长期记忆；只有用户在这里显式打开才会写。
     *
     * 另外即使打开，[com.y30.app.service.NotifFilter] 仍会拦掉资金/凭证类内容。
     */
    fun toMemory(ctx: Context): Boolean {
        ensureMigrated(ctx)
        val g = p(ctx).getBoolean(TO_MEMORY, false)
        return ProfileV2.bool(ctx, ConversationPrefs.currentId(ctx), ProfileV2.N_TO_MEMORY, g)
    }

    fun setToMemory(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_TO_MEMORY, v)
        else p(ctx).edit().putBoolean(TO_MEMORY, v).apply()
    }
}
