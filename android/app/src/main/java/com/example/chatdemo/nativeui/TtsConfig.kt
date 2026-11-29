package com.example.chatdemo.nativeui

import android.content.Context

/** 朗读引擎：系统 TTS、Qwen3-TTS（阿里云百炼）或 OpenAI 兼容 TTS。 */
enum class TtsEngineKind(val id: String) {
    SYSTEM("system"),
    QWEN("qwen"),
    OPENAI("openai");

    companion object {
        fun of(id: String?): TtsEngineKind = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

/**
 * Qwen3-TTS 配置。
 *
 * 走 DashScope 原生接口：
 * `POST https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation`
 * Body `{ model, input: { text, voice, language_type } }`，返回 `output.audio.url`（WAV，24 小时有效），
 * 需要再下载一次。单次文本上限 600 字，长回复按句子切成多段依次合成与播放。
 */
data class QwenTtsConfig(
    val apiKey: String = "",
    val voice: String = "Cherry",
    /** beijing | singapore */
    val region: String = "beijing",
    val model: String = "qwen3-tts-flash",
) {
    fun endpoint(): String = if (region == "singapore") {
        "https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"
    } else {
        "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"
    }

    fun summary(): String = voice + " · " + model + " · " + if (region == "singapore") "新加坡" else "北京"
}

/**
 * OpenAI 兼容 TTS 配置（`/audio/speech`）。
 *
 * 任何兼容 OpenAI 的服务（官方、中转站、本地 TTS 网关）都填 baseUrl 即可：
 * `POST {baseUrl}/audio/speech`，Body `{ model, input, voice, response_format: "mp3" }`，
 * 响应体直接是音频字节。默认值按 OpenAI 官方写，可改。
 */
data class OpenAiTtsConfig(
    val baseUrl: String = "https://api.openai.com/v1",
    val apiKey: String = "",
    val model: String = "tts-1",
    val voice: String = "alloy",
) {
    /** 去尾斜杠再拼 /audio/speech：用户填不填尾斜杠都能用 */
    fun endpoint(): String {
        val base = baseUrl.trim().trimEnd('/').ifBlank { "https://api.openai.com/v1" }
        return base + "/audio/speech"
    }

    /** 摘要只显示音色 / 模型 / 主机名，永远不带 Key */
    fun summary(): String = voice.ifBlank { "alloy" } + " · " +
        model.ifBlank { "tts-1" } + " · " + hostLabel()

    private fun hostLabel(): String = runCatching {
        java.net.URI(baseUrl.trim().ifBlank { "https://api.openai.com/v1" }).host.orEmpty()
    }.getOrNull().orEmpty().ifBlank { "api.openai.com" }
}

/**
 * Key 脱敏：长度 ≤ 8 一律显示 `****`，否则「前 3 + … + 后 4」。
 *
 * 任何需要在界面/状态/摘要里展示 Key 的地方都必须经过这里，
 * 保证完整 Key 只存在于输入框（且是密码态）与 prefs。
 */
fun maskKey(raw: String): String {
    val key = raw.trim()
    return if (key.length <= 8) "****" else key.take(3) + "…" + key.takeLast(4)
}

/** 朗读设置：引擎选择 + Qwen / OpenAI 配置，全部存在 dla-native。 */
object TtsStore {

    private const val PREFS = "dla-native"
    private const val KEY_ENGINE = "ttsEngine"
    private const val KEY_QWEN_KEY = "qwenTtsApiKey"
    private const val KEY_QWEN_VOICE = "qwenTtsVoice"
    private const val KEY_QWEN_REGION = "qwenTtsRegion"
    private const val KEY_QWEN_MODEL = "qwenTtsModel"
    // OpenAI 兼容用新键名：旧 qwen 键保持原样，切回 Qwen 时一个字都不会丢
    private const val KEY_OPENAI_BASE = "openaiTtsBaseUrl"
    private const val KEY_OPENAI_KEY = "openaiTtsApiKey"
    private const val KEY_OPENAI_MODEL = "openaiTtsModel"
    private const val KEY_OPENAI_VOICE = "openaiTtsVoice"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun engine(context: Context): TtsEngineKind =
        TtsEngineKind.of(prefs(context).getString(KEY_ENGINE, null))

    fun selectEngine(context: Context, kind: TtsEngineKind) {
        prefs(context).edit().putString(KEY_ENGINE, kind.id).apply()
    }

    fun qwen(context: Context): QwenTtsConfig {
        val prefs = prefs(context)
        return QwenTtsConfig(
            apiKey = prefs.getString(KEY_QWEN_KEY, "").orEmpty(),
            voice = prefs.getString(KEY_QWEN_VOICE, "Cherry").orEmpty().ifBlank { "Cherry" },
            region = prefs.getString(KEY_QWEN_REGION, "beijing").orEmpty().ifBlank { "beijing" },
            model = prefs.getString(KEY_QWEN_MODEL, "qwen3-tts-flash").orEmpty()
                .ifBlank { "qwen3-tts-flash" },
        )
    }

    fun saveQwen(context: Context, config: QwenTtsConfig) {
        prefs(context).edit()
            .putString(KEY_QWEN_KEY, config.apiKey.trim())
            .putString(KEY_QWEN_VOICE, config.voice.trim().ifBlank { "Cherry" })
            .putString(KEY_QWEN_REGION, config.region)
            .putString(KEY_QWEN_MODEL, config.model.trim().ifBlank { "qwen3-tts-flash" })
            .apply()
    }

    fun openai(context: Context): OpenAiTtsConfig {
        val prefs = prefs(context)
        return OpenAiTtsConfig(
            baseUrl = prefs.getString(KEY_OPENAI_BASE, "https://api.openai.com/v1")
                .orEmpty().ifBlank { "https://api.openai.com/v1" },
            apiKey = prefs.getString(KEY_OPENAI_KEY, "").orEmpty(),
            model = prefs.getString(KEY_OPENAI_MODEL, "tts-1").orEmpty().ifBlank { "tts-1" },
            voice = prefs.getString(KEY_OPENAI_VOICE, "alloy").orEmpty().ifBlank { "alloy" },
        )
    }

    fun saveOpenai(context: Context, config: OpenAiTtsConfig) {
        prefs(context).edit()
            .putString(KEY_OPENAI_BASE, config.baseUrl.trim().ifBlank { "https://api.openai.com/v1" })
            .putString(KEY_OPENAI_KEY, config.apiKey.trim())
            .putString(KEY_OPENAI_MODEL, config.model.trim().ifBlank { "tts-1" })
            .putString(KEY_OPENAI_VOICE, config.voice.trim().ifBlank { "alloy" })
            .apply()
    }
}
