package com.yoruprism.app.ui.settings

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.yoruprism.app.data.ConversationProfile
import com.yoruprism.app.memory.MemoryPrefs
import com.yoruprism.app.data.ProfileOverrides
import com.yoruprism.app.net.ApiConfig
import com.yoruprism.app.net.ApiSettings
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL


class SettingsViewModel(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("yoruprism_settings", Context.MODE_PRIVATE)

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
    val ttsVoiceProb = MutableStateFlow(ttsFloat("tts_voice_prob", 0.3f))
    fun setTtsVoiceProb(v: Float) { putTtsFloat("tts_voice_prob", v); ttsVoiceProb.value = v }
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

    val api = MutableStateFlow(ApiConfig.load(app))
    fun saveApi(s: ApiSettings) {
        val c = getApplication<Application>()
        ApiConfig.save(c, s)
        val cid = ProfileOverrides.cid(c)
        fun putIfOverride(key: String, value: String) {
            if (ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_API, key) != null) {
                ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, key, value)
            }
        }
        putIfOverride("base_url", s.baseUrl)
        putIfOverride("api_key", s.apiKey)
        putIfOverride("model", s.model)
        putIfOverride("api_format", s.apiFormat.id)
        putIfOverride("vision_api_format", s.visionApiFormat.id)
        putIfOverride("enabled", if (s.enabled) "1" else "0")
        putIfOverride("vision_base_url", s.visionBaseUrl)
        putIfOverride("vision_api_key", s.visionApiKey)
        putIfOverride("vision_model", s.visionModel)
        putIfOverride("vision_enabled", if (s.visionEnabled) "1" else "0")
        putIfOverride("main_multimodal", if (s.multimodalEnabled) "1" else "0")
        runCatching { ApiConfig.apply(c) }
        api.value = ApiConfig.load(c)
    }

    val memEnabled = MutableStateFlow(MemoryPrefs.enabled(app))
    fun setMemEnabled(v: Boolean) {
        MemoryPrefs.setEnabled(getApplication(), v)
        memEnabled.value = v
    }

    val summaryEvery = MutableStateFlow(MemoryPrefs.summaryEvery(app))
    fun setSummaryEvery(v: Int) {
        MemoryPrefs.setSummaryEvery(getApplication(), v)
        summaryEvery.value = v
    }
}
