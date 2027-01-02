package com.yoruprism.app.domain.character

import android.content.Context
import com.yoruprism.app.data.ConversationProfile
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.ProfileCheckout
import com.yoruprism.app.data.ProfileV2
import com.yoruprism.app.net.ApiConfig

object EmotionInjectGate {

    fun shouldInject(c: Context, cid: String, engine: CharacterStateEngine): Boolean {
        val p = ConversationProfile.get(c, cid)
        val behavior = ProfileV2.bool(c, cid, ProfileV2.C_BEHAVIOR, engine.behaviorEnabled)
        val inject = ProfileV2.bool(c, cid, ProfileV2.C_INJECT, p.inject)
        return behavior && inject
    }

    fun describe(c: Context, cid: String, engine: CharacterStateEngine): String {
        if (!shouldInject(c, cid, engine)) return ""
        val p = ConversationProfile.get(c, cid)
        val hungerHidden = ProfileV2.bool(c, cid, ProfileV2.C_HUNGER, engine.hungerHidden)
        return CharacterBehavior.describe(engine.currentMap(), hungerHidden, p.allowSet(), engine.isAsleep())
    }

    fun describeCurrent(c: Context, engine: CharacterStateEngine): String =
        describe(c, ConversationPrefs.currentId(c), engine)
}

object ConversationScope {

    fun onSwitch(c: Context, from: String, to: String) {
        if (from == to) return
        val engine = CharacterHolder.current()
        val values = engine?.snapshotSerialized() ?: ""
        ProfileCheckout.checkout(c, from, "切换对话", values)
        ConversationPrefs.setCurrentId(c, to)
        engine?.loadConversationValues(c, to)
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
