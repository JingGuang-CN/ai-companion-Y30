package com.y30.app.domain.character

import android.content.Context
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ProfileCheckout
import com.y30.app.data.ProfileV2
import com.y30.app.net.ApiConfig

/**
 * 情感提示词的**唯一注入门控**。
 *
 * 简化后只看两个开关（都是「与」）：
 * 1. [CharacterStateEngine.behaviorEnabled] —— 全局「心理状态注入」开关（按对话可覆盖）；
 * 2. 本对话档案的 `character.inject` —— 「注入情感提示词」。
 *
 * 原来的第三、四层（`character.behavior` 再判一次、按对话 `behavior.*` 白名单）已删除：
 * 情感状态块是一整段语义，拆成 57 个 key 逐条放行既没人会勾，勾漏一条还会让句子残缺。
 * 用户自撰提示词由 `ProfileV2.P_CUSTOM_ENABLED` 单独控制，与这里无关。
 */
object EmotionInjectGate {

    fun shouldInject(c: Context, cid: String, engine: CharacterStateEngine): Boolean {
        val inject = ProfileV2.bool(c, cid, ProfileV2.C_INJECT, ConversationProfile.get(c, cid).inject)
        return engine.behaviorEnabled && inject
    }

    /** 返回待拼进系统提示的文本；不注入时返回空串。 */
    fun describe(c: Context, cid: String, engine: CharacterStateEngine): String {
        if (!shouldInject(c, cid, engine)) return ""
        return CharacterBehavior.describe(engine.currentMap(), engine.hungerHidden, engine.isAsleep())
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
