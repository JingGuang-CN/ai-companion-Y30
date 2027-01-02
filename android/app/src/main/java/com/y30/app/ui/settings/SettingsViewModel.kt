package com.y30.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.y30.app.data.ConversationProfile
import com.y30.app.memory.MemoryPrefs
import com.y30.app.data.ProfileOverrides
import com.y30.app.net.ApiConfig
import com.y30.app.net.ApiSettings
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

class SettingsViewModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("y30_settings", Context.MODE_PRIVATE)

    // —— 按对话覆盖的读写规则（C 类修正）——
    // 运行时（Tts.kt / ChatViewModel / ApiConfig.load）读取时优先用本对话覆盖，
    // 设置页必须显示同一个值、写到同一层，否则会出现「显示全局值、实际用覆盖值」
    // 以及「改了没反应」的错觉。
    private fun ttsBool(key: String, def: Boolean) =
        ProfileOverrides.ttsBool(app, key, prefs.getBoolean(key, def))

    private fun ttsFloat(key: String, def: Float) =
        ProfileOverrides.ttsFloat(app, key, prefs.getFloat(key, def))

    private fun putTtsBool(key: String, v: Boolean) {
        if (ProfileOverrides.raw(app, ConversationProfile.DOMAIN_TTS, key) != null) {
            ProfileOverrides.put(
                app, ProfileOverrides.cid(app), ConversationProfile.DOMAIN_TTS, key, if (v) "1" else "0"
            )
        } else prefs.edit().putBoolean(key, v).apply()
    }

    private fun putTtsFloat(key: String, v: Float) {
        if (ProfileOverrides.raw(app, ConversationProfile.DOMAIN_TTS, key) != null) {
            ProfileOverrides.put(
                app, ProfileOverrides.cid(app), ConversationProfile.DOMAIN_TTS, key, v.toString()
            )
        } else prefs.edit().putFloat(key, v).apply()
    }

    // —— 日志管理 ——
    val logLevel = MutableStateFlow(prefs.getString("log_level", "常规") ?: "常规")
    fun setLogLevel(v: String) {
        prefs.edit().putString("log_level", v).apply()
        logLevel.value = v
    }

    // —— TTS ——
    val ttsEnabled = MutableStateFlow(ttsBool("tts_enabled", true))
    val ttsRate = MutableStateFlow(ttsFloat("tts_rate", 1.0f))
    val ttsPitch = MutableStateFlow(ttsFloat("tts_pitch", 1.0f))
    fun setTtsEnabled(v: Boolean) { putTtsBool("tts_enabled", v); ttsEnabled.value = v }
    fun setTtsRate(v: Float) { putTtsFloat("tts_rate", v); ttsRate.value = v }
    fun setTtsPitch(v: Float) { putTtsFloat("tts_pitch", v); ttsPitch.value = v }

    // Kuki(Genie 服务端)可选音源：与 Tts.kt 运行时一样走按对话覆盖层，
    // 否则会出现「设置页已关闭、运行时仍读全局 true，先请求一次云端再回退本地」。
    private fun ttsStr(key: String, def: String) =
        ProfileOverrides.ttsStr(app, key, prefs.getString(key, def) ?: def)

    private fun putTtsStr(key: String, v: String) {
        if (ProfileOverrides.raw(app, ConversationProfile.DOMAIN_TTS, key) != null) {
            ProfileOverrides.put(app, ProfileOverrides.cid(app), ConversationProfile.DOMAIN_TTS, key, v)
        } else prefs.edit().putString(key, v).apply()
    }

    val ttsKukiEnabled = MutableStateFlow(ttsBool("tts_kuki_enabled", false))
    val ttsKukiUrl = MutableStateFlow(ttsStr("tts_kuki_url", ""))
    fun setTtsKukiEnabled(v: Boolean) { putTtsBool("tts_kuki_enabled", v); ttsKukiEnabled.value = v }
    fun setTtsKukiUrl(v: String) { putTtsStr("tts_kuki_url", v); ttsKukiUrl.value = v }
    // 单轮语音输出概率（开发实验）：0=从不强制；>0 时每轮抽签命中则强制 AI 本条发一条语音。持久化到共享偏好。
    val ttsVoiceProb = MutableStateFlow(ttsFloat("tts_voice_prob", 0.3f))
    fun setTtsVoiceProb(v: Float) { putTtsFloat("tts_voice_prob", v); ttsVoiceProb.value = v }
    // 连接自检：GET 服务端 /docs，返回 2xx 视为可达。只诊断连通性，不触发模型加载。
    val kukiConn = MutableStateFlow<String?>(null)
    fun testKukiConnection() {
        val url = ttsKukiUrl.value?.trim()?.trimEnd('/') ?: ""
        if (url.isEmpty()) { kukiConn.value = "请先填写服务器地址"; return }
        viewModelScope.launch {
            kukiConn.value = "检测中…"
            val code = try {
                val c = (URL("$url/docs").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"; connectTimeout = 4000; readTimeout = 6000
                }
                try { c.responseCode } finally { c.disconnect() }
            } catch (e: Throwable) { -1 }
            kukiConn.value = if (code in 200..299) "可 达（HTTP $code）"
                else if (code == -1) "不可达：连接失败（检查地址/手机是否同网）"
                else "不可达（HTTP $code）"
        }
    }

    // —— API 配置 ——
    val api = MutableStateFlow(ApiConfig.load(app))
    fun saveApi(s: ApiSettings) {
        val c = getApplication<Application>()
        ApiConfig.save(c, s)   // 持久化到全局 + 立即注入真实/占位客户端
        // 页面显示的是「覆盖后」的值，保存就必须落到同一层：
        // 本对话存在该字段覆盖时更新覆盖，否则沿用上面的全局写入。
        val cid = ProfileOverrides.cid(c)
        fun putIfOverride(key: String, value: String) {
            if (ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_API, key) != null) {
                ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, key, value)
            }
        }
        putIfOverride("base_url", s.baseUrl)
        putIfOverride("api_key", s.apiKey)
        putIfOverride("model", s.model)
        putIfOverride("enabled", if (s.enabled) "1" else "0")
        putIfOverride("vision_base_url", s.visionBaseUrl)
        putIfOverride("vision_api_key", s.visionApiKey)
        putIfOverride("vision_model", s.visionModel)
        putIfOverride("vision_enabled", if (s.visionEnabled) "1" else "0")
        putIfOverride("main_multimodal", if (s.multimodalEnabled) "1" else "0")
        // 覆盖层可能刚被改写，重建客户端后回读真实生效值，避免 UI 与运行时再次分叉。
        runCatching { ApiConfig.apply(c) }
        api.value = ApiConfig.load(c)
    }

    // —— 向量记忆 ——
    val memEnabled = MutableStateFlow(MemoryPrefs.enabled(app))
    fun setMemEnabled(v: Boolean) {
        MemoryPrefs.setEnabled(getApplication(), v)
        memEnabled.value = v
    }

    // —— 向量记忆 · 总结间隔（轮数，存入独立 pref）——
    val summaryEvery = MutableStateFlow(MemoryPrefs.summaryEvery(app))
    fun setSummaryEvery(v: Int) {
        MemoryPrefs.setSummaryEvery(getApplication(), v)
        summaryEvery.value = v
    }
}
