package com.y30.app.domain.character

import android.content.Context
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ProfileCheckout
import com.y30.app.data.ProfileV2
import com.y30.app.net.ApiConfig

/**
 * 情感提示词的**统一注入门控**。
 *
 * 改造前有三处各自判断 `character.behaviorEnabled` 再拼 `CharacterBehavior.describe()`：
 * 主聊天、电话通话、常驻心跳服务的主动消息。按对话控制必须收敛到一个入口，
 * 否则改一处漏两处（尤其心跳服务跑在独立的前台服务里，不经聊天页）。
 *
 * 两级开关：
 * 1. `engine.behaviorEnabled` —— 原有全局总闸，关掉则任何对话都不注入；
 * 2. `ConversationProfile.inject` —— 按对话的细粒度开关。
 * 两者是「与」关系，保留总闸可以让用户一键全关，不必逐个对话去点。
 */
object EmotionInjectGate {

    /**
     * 是否注入人格层（情感文本 + behavior 提示词放行名单）。
     *
     * v2 起三档「与」关系，全部**按 cid** 取（不看 current_id —— 切对话时上一轮回复可能仍在跑）：
     * 1. `character.behavior`（档案，缺沿用引擎全局开关）：行为指示这项能力本身是否开；
     * 2. `character.inject`（档案，缺沿用 v1 的 `inject` 字段）：本对话是否要人格层。
     *    注意：这里**只**管情感文本与 behavior 放行名单；用户自撰提示词由
     *    `ProfileV2.P_CUSTOM_ENABLED` 单独控制（见 ChatViewModel），两者已解耦。
     */
    fun shouldInject(c: Context, cid: String, engine: CharacterStateEngine): Boolean {
        val p = ConversationProfile.get(c, cid)
        val behavior = ProfileV2.bool(c, cid, ProfileV2.C_BEHAVIOR, engine.behaviorEnabled)
        val inject = ProfileV2.bool(c, cid, ProfileV2.C_INJECT, p.inject)
        return behavior && inject
    }

    /** 返回待拼进系统提示的文本；不注入时返回空串。 */
    fun describe(c: Context, cid: String, engine: CharacterStateEngine): String {
        if (!shouldInject(c, cid, engine)) return ""
        val p = ConversationProfile.get(c, cid)
        // 隐藏饥饿也按 cid 取：本档案没写时才用引擎（当前对话）的开关
        val hungerHidden = ProfileV2.bool(c, cid, ProfileV2.C_HUNGER, engine.hungerHidden)
        // 睡眠段：睡着时状态正文换成「被叫醒」，这是「困」第一次真正接上行为，
        // 而不是只把 sleepiness 的数字抬到某个档位。
        return CharacterBehavior.describe(engine.currentMap(), hungerHidden, p.allowSet(), engine.isAsleep())
    }

    /** 没有显式 cid 的调用点（电话、主动消息）用跨进程共享的 current_id。 */
    fun describeCurrent(c: Context, engine: CharacterStateEngine): String =
        describe(c, ConversationPrefs.currentId(c), engine)
}

/**
 * 对话生命周期门面：把「切换 / 离开 / 引擎就绪」三件事集中处理。
 *
 * 结算顺序很重要：先用**旧对话**的数值做 SHA-256 并落档，再载入新对话的数值，
 * 否则会把新对话的数值记到旧对话头上。
 */
object ConversationScope {

    fun onSwitch(c: Context, from: String, to: String) {
        if (from == to) return
        val engine = CharacterHolder.current()
        val values = engine?.snapshotSerialized() ?: ""
        // checkout 内部会把 values 写回 from 的档案，因此无需再单独 setValues
        ProfileCheckout.checkout(c, from, "切换对话", values)
        // 先落新 id：下面 ApiConfig.apply() 内部读的是 current_id，若等到外层
        // selectConversation 返回后再写，重建出来的 Llm 客户端用的仍是旧对话配置。
        ConversationPrefs.setCurrentId(c, to)
        engine?.loadConversationValues(c, to)
        // API 配置是按对话覆盖的，Llm 客户端在 apply() 时缓存，切换后需重建才会用上新配置。
        // 用 runCatching 兜住：即便配置异常，也不能让切换对话这个动作失败。
        runCatching { ApiConfig.apply(c) }
    }

    fun onLeave(c: Context, reason: String) {
        val cid = ConversationPrefs.currentId(c)
        val values = CharacterHolder.current()?.snapshotSerialized() ?: ""
        ProfileCheckout.checkout(c, cid, reason, values)
    }

    fun onEngineReady(c: Context) {
        CharacterHolder.current()?.loadConversationValues(c, ConversationPrefs.currentId(c))
    }
}
