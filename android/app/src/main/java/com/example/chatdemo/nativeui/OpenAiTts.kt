package com.example.chatdemo.nativeui

import android.content.Context
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * OpenAI 兼容 TTS（`POST {baseUrl}/audio/speech`）合成与播放。
 *
 * 与 Qwen3-TTS 的差别只在「拿音频」这一步：这里响应体直接就是音频字节（mp3），
 * 不需要再下第二次；其余（切句、分段、顺序连续播放、停止）与 QwenTts 保持同一体验。
 * 切句复用 [QwenTts.split]：单段 ≤480 字、最多 5 段，长回复不会把一次请求撑爆。
 *
 * 播放队列独立于 QwenTts（那边按 wav 命名落盘），这里写 `cache/tts/openai-<seq>.mp3`，
 * 用同一套「一段放完自动接下一段」的 MediaPlayer 队列，播完/出错只回调一次。
 *
 * 日志纪律：不打印任何请求头/Key；异常信息只含「HTTP 状态码 + 响应体截断 300 字」。
 */
object OpenAiTts {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val MAX_ERROR_CHARS = 300
    private const val MIN_AUDIO_BYTES = 512

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var playingFile: File? = null
    private var fileSeq = 0L

    class OpenAiTtsException(message: String) : Exception(message)

    /** 合成一段（≤480 字），返回 mp3 字节。调用方放在后台线程。 */
    fun synthesize(config: OpenAiTtsConfig, text: String): ByteArray {
        val key = config.apiKey.trim()
        if (key.isBlank()) throw OpenAiTtsException("还没有填 OpenAI 兼容 TTS 的 API Key")
        val payload = JSONObject().apply {
            put("model", config.model.trim().ifBlank { "tts-1" })
            put("input", text)
            put("voice", config.voice.trim().ifBlank { "alloy" })
            put("response_format", "mp3")
        }
        val connection = (URL(config.endpoint()).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer " + key)
        }
        try {
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                // 错误体可能是 JSON / HTML / 纯文本：统一读成字符串截 300 字。
                // 响应体本身不会回显 Authorization，Key 不会进到这里。
                val body = runCatching {
                    connection.errorStream?.bufferedReader()?.readText().orEmpty()
                }.getOrDefault("")
                throw OpenAiTtsException(
                    "HTTP $code" + if (body.isBlank()) "" else "：" + body.take(MAX_ERROR_CHARS),
                )
            }
            val bytes = connection.inputStream.use { it.readBytes() }
            if (bytes.size < MIN_AUDIO_BYTES) {
                throw OpenAiTtsException("音频为空（" + bytes.size + " B）")
            }
            return bytes
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    /** 长文本 → 多段音频（阻塞，后台线程调用）；切句与截断规则与 QwenTts 一致。 */
    fun synthesizeAll(config: OpenAiTtsConfig, text: String): Pair<List<ByteArray>, Boolean> {
        val (chunks, truncated) = QwenTts.split(text)
        val audios = ArrayList<ByteArray>(chunks.size)
        chunks.forEach { chunk ->
            audios.add(synthesize(config, chunk))
        }
        return audios to truncated
    }

    /** 主线程按顺序播放多段音频；全部放完或出错时回调一次。 */
    fun playQueue(context: Context, audios: List<ByteArray>, onDone: (() -> Unit)?) {
        if (audios.isEmpty()) {
            onDone?.invoke()
            return
        }
        mainHandler.post {
            stopLocked()
            playAt(context, audios, 0, onDone)
        }
    }

    private fun playAt(context: Context, audios: List<ByteArray>, index: Int, onDone: (() -> Unit)?) {
        if (index >= audios.size) {
            onDone?.invoke()
            return
        }
        val dir = File(context.cacheDir, "tts")
        if (!dir.isDirectory) dir.mkdirs()
        // 文件名就是需求里的 openai-<seq>.mp3；seq 单调递增，不会覆盖正在播的那一段
        val file = File(dir, "openai-" + (++fileSeq) + ".mp3")
        runCatching { file.writeBytes(audios[index]) }.onFailure {
            onDone?.invoke()
            return
        }
        playingFile = file
        val mp = MediaPlayer()
        player = mp
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            runCatching { mp.release() }
            if (player === mp) player = null
            runCatching { file.delete() }
            if (playingFile === file) playingFile = null
            if (index + 1 < audios.size) {
                playAt(context, audios, index + 1, onDone)
            } else {
                onDone?.invoke()
            }
        }
        runCatching {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener { finish() }
            mp.setOnErrorListener { _, _, _ ->
                finish()
                true
            }
            mp.prepare()
            mp.start()
        }.onFailure { finish() }
    }

    fun stop() {
        mainHandler.post { stopLocked() }
    }

    private fun stopLocked() {
        val mp = player
        player = null
        runCatching { mp?.stop() }
        runCatching { mp?.release() }
        playingFile?.let { runCatching { it.delete() } }
        playingFile = null
    }
}
