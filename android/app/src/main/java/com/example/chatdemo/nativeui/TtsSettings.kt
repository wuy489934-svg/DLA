package com.example.chatdemo.nativeui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 设置页「朗读」区块：开关 + 引擎（系统 / Qwen3-TTS / OpenAI 兼容）+ 对应配置。
 *
 * 朗读默认关闭；系统 TTS 免配置，云端引擎需要用户自己的 API Key。
 * Key 一律以密码态显示（行尾可切换「显示 / 隐藏」），摘要/状态文本走 [maskKey]，
 * 界面上不会出现完整 Key。
 */
@Composable
fun TtsSettings() {
    val context = LocalContext.current
    var ttsOn by remember { mutableStateOf(ChatEngine.ttsEnabled) }
    var engine by remember { mutableStateOf(TtsStore.engine(context)) }
    var qwen by remember { mutableStateOf(TtsStore.qwen(context)) }
    var openai by remember { mutableStateOf(TtsStore.openai(context)) }
    var savedHint by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testFailed by remember { mutableStateOf(false) }
    val systemState by Speaker.state.collectAsState()
    val engineStatus by TtsEngine.status.collectAsState()

    fun selectEngine(kind: TtsEngineKind) {
        // 换引擎就作废上一次试听的结果：否则从 Qwen 切到 OpenAI 还挂着上一家的
        // 「合成并播放成功」，看起来像是这一家也试听成功了。
        testing = false
        testMessage = null
        testFailed = false
        engine = kind
        TtsStore.selectEngine(context, kind)
        if (kind == TtsEngineKind.SYSTEM && ttsOn) Speaker.ensure(context)
    }

    fun saveQwen() {
        TtsStore.saveQwen(context, qwen)
        savedHint = Lang.t("已保存 Qwen3-TTS 设置")
    }

    fun saveOpenai() {
        TtsStore.saveOpenai(context, openai)
        savedHint = Lang.t("已保存 OpenAI 兼容 TTS 设置")
    }

    fun runPreview(start: ((Result<Unit>) -> Unit) -> Unit) {
        testing = true
        testMessage = null
        // 记下发起试听的引擎：合成/播放是异步的，中途切了引擎就不要把旧结果回写到新面板
        val forEngine = engine
        start { result ->
            // 引擎已经切走（用户中途换了引擎）：旧结果丢弃，不回写新面板
            if (engine == forEngine) {
                testing = false
                result.onSuccess {
                    testFailed = false
                    testMessage = Lang.t("合成并播放成功")
                }.onFailure {
                    testFailed = true
                    testMessage = Lang.t("失败：%s", it.message ?: it.javaClass.simpleName)
                }
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(Lang.t("朗读回答（TTS）"), color = DlaColors.Text, fontSize = 14.sp)
                Text(
                    Lang.t("默认关闭；打开后回复结束会自动朗读"),
                    color = DlaColors.TextDim,
                    fontSize = 11.sp,
                )
            }
            Switch(checked = ttsOn, onCheckedChange = {
                ttsOn = it
                ChatEngine.ttsEnabled = it
                if (!it) {
                    ChatEngine.stopSpeak()
                } else if (engine == TtsEngineKind.SYSTEM) {
                    Speaker.ensure(context)
                }
            })
        }

        Text(Lang.t("朗读引擎"), color = DlaColors.TextDim, fontSize = 11.sp)
        // 三个芯片横滑：窄屏也不会被挤成一团
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EngineChip(Lang.t("系统语音（本机）"), engine == TtsEngineKind.SYSTEM) {
                selectEngine(TtsEngineKind.SYSTEM)
            }
            EngineChip(Lang.t("Qwen3-TTS（百炼）"), engine == TtsEngineKind.QWEN) {
                selectEngine(TtsEngineKind.QWEN)
            }
            EngineChip(Lang.t("OpenAI 兼容"), engine == TtsEngineKind.OPENAI) {
                selectEngine(TtsEngineKind.OPENAI)
            }
        }

        when (engine) {
            TtsEngineKind.SYSTEM -> {
                when (val state = systemState) {
                    is TtsState.Unavailable -> {
                        Text(
                            Lang.t("系统语音不可用：%s", state.reason),
                            color = DlaColors.Warm,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                        )
                        TextButton(onClick = { openSystemTtsSettings(context) }) {
                            Text(Lang.t("打开语音设置"), color = DlaColors.Mint, fontSize = 12.sp)
                        }
                    }
                    is TtsState.Ready -> Text(Lang.t("系统语音已就绪"), color = DlaColors.TextDim, fontSize = 11.sp)
                    is TtsState.Initializing -> Text(Lang.t("正在初始化系统语音…"), color = DlaColors.TextDim, fontSize = 11.sp)
                    TtsState.Idle -> Text(
                        Lang.t("打开朗读或点「试听」时才会初始化系统语音。"),
                        color = DlaColors.TextDim,
                        fontSize = 11.sp,
                    )
                }
                // Ready / Idle（含正在初始化）都给「试听」：系统语音没有合成等待，
                // 引擎就绪后立即念；不可用时连按钮都不显示，避免点了没反应。
                if (systemState !is TtsState.Unavailable) {
                    TextButton(
                        onClick = {
                            // 先 ensure 再 speakWhenReady：初始化中就排队，就绪后自动念
                            Speaker.ensure(context)
                            Speaker.speakWhenReady(
                                context,
                                Lang.t("你好，我是你的伙伴，今天想聊点什么？"),
                            )
                        },
                    ) {
                        Text(Lang.t("试听"), color = DlaColors.Mint, fontSize = 12.sp)
                    }
                }
            }

            TtsEngineKind.QWEN -> {
                SecretField(
                    label = Lang.t("百炼 API Key（只存本机）"),
                    value = qwen.apiKey,
                    onChange = { qwen = qwen.copy(apiKey = it) },
                )
                if (qwen.apiKey.isNotBlank()) {
                    Text(
                        Lang.t("当前 Key：%s", maskKey(qwen.apiKey)),
                        color = DlaColors.TextDim,
                        fontSize = 10.sp,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RegionChip(Lang.t("北京"), qwen.region == "beijing") {
                        qwen = qwen.copy(region = "beijing")
                    }
                    RegionChip(Lang.t("新加坡"), qwen.region == "singapore") {
                        qwen = qwen.copy(region = "singapore")
                    }
                }
                Text(Lang.t("音色"), color = DlaColors.TextDim, fontSize = 11.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Cherry", "Serena", "Ethan", "Chelsie").forEach { voice ->
                        RegionChip(voice, qwen.voice == voice) {
                            qwen = qwen.copy(voice = voice)
                        }
                    }
                }
                OutlinedTextField(
                    value = qwen.voice,
                    onValueChange = { qwen = qwen.copy(voice = it) },
                    label = { Text(Lang.t("音色名（可自定义）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = qwen.model,
                    onValueChange = { qwen = qwen.copy(model = it) },
                    label = { Text(Lang.t("模型（qwen3-tts-flash）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { saveQwen() }) {
                        Text(Lang.t("保存"), color = DlaColors.Mint, fontSize = 12.sp)
                    }
                    TextButton(
                        enabled = !testing,
                        onClick = {
                            runPreview { done ->
                                TtsEngine.preview(
                                    context,
                                    TtsEngineKind.QWEN,
                                    qwen,
                                    Lang.t("你好，我是你的伙伴，今天想聊点什么？"),
                                    done,
                                )
                            }
                        },
                    ) { Text(if (testing) Lang.t("合成中…") else Lang.t("试听"), color = DlaColors.Warm, fontSize = 12.sp) }
                    Text(qwen.summary(), color = DlaColors.TextDim, fontSize = 10.sp)
                }
                Text(
                    Lang.t("Qwen3-TTS 走百炼接口：单次最多 600 字，长回复按句子分段合成后连续播放；Key 只存本机。"),
                    color = DlaColors.TextDim,
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                )
            }

            TtsEngineKind.OPENAI -> {
                OutlinedTextField(
                    value = openai.baseUrl,
                    onValueChange = { openai = openai.copy(baseUrl = it) },
                    label = { Text(Lang.t("Base URL（OpenAI 兼容）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecretField(
                    label = Lang.t("API Key（只存本机）"),
                    value = openai.apiKey,
                    onChange = { openai = openai.copy(apiKey = it) },
                )
                if (openai.apiKey.isNotBlank()) {
                    Text(
                        Lang.t("当前 Key：%s", maskKey(openai.apiKey)),
                        color = DlaColors.TextDim,
                        fontSize = 10.sp,
                    )
                }
                OutlinedTextField(
                    value = openai.model,
                    onValueChange = { openai = openai.copy(model = it) },
                    label = { Text(Lang.t("模型（tts-1）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = openai.voice,
                    onValueChange = { openai = openai.copy(voice = it) },
                    label = { Text(Lang.t("音色（alloy / nova / shimmer…）")) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { saveOpenai() }) {
                        Text(Lang.t("保存"), color = DlaColors.Mint, fontSize = 12.sp)
                    }
                    TextButton(
                        enabled = !testing,
                        onClick = {
                            runPreview { done ->
                                TtsEngine.preview(
                                    context,
                                    TtsEngineKind.OPENAI,
                                    openai,
                                    Lang.t("你好，我是你的伙伴，今天想聊点什么？"),
                                    done,
                                )
                            }
                        },
                    ) { Text(if (testing) Lang.t("合成中…") else Lang.t("试听"), color = DlaColors.Warm, fontSize = 12.sp) }
                    Text(openai.summary(), color = DlaColors.TextDim, fontSize = 10.sp)
                }
                Text(
                    Lang.t("OpenAI 兼容：直接 POST {baseUrl}/audio/speech，拿回 mp3 播放；长回复按句子分段合成后连续播放；Key 只存本机。"),
                    color = DlaColors.TextDim,
                    fontSize = 10.sp,
                    lineHeight = 15.sp,
                )
            }
        }

        if (engine != TtsEngineKind.SYSTEM) {
            val engineName = if (engine == TtsEngineKind.OPENAI) "OpenAI 兼容 TTS" else "Qwen3-TTS"
            when (val state = engineStatus) {
                is TtsEngine.Status.Unavailable -> Text(
                    Lang.t("%s 不可用：%s", engineName, state.reason),
                    color = DlaColors.Warm,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
                is TtsEngine.Status.Synthesizing -> Text(
                    Lang.t("正在合成语音…"),
                    color = DlaColors.TextDim,
                    fontSize = 11.sp,
                )
                else -> Unit
            }
            testMessage?.let {
                Text(
                    it,
                    color = if (testFailed) DlaColors.Error else DlaColors.TextDim,
                    fontSize = 11.sp,
                    lineHeight = 16.sp,
                )
            }
            savedHint?.let {
                Text(it, color = DlaColors.TextDim, fontSize = 11.sp)
            }
        }
    }
}

/**
 * 密码态输入框：默认遮住内容，行尾「显示 / 隐藏」切换。
 *
 * Qwen 与 OpenAI 的 Key 都走这里，保证两条路径的隐藏行为一致。
 */
@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) {
            VisualTransformation.None
        } else {
            PasswordVisualTransformation()
        },
        trailingIcon = {
            Text(
                if (visible) Lang.t("隐藏") else Lang.t("显示"),
                color = DlaColors.TextDim,
                fontSize = 11.sp,
                modifier = Modifier
                    .clickable { visible = !visible }
                    .padding(8.dp),
            )
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun EngineChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (active) DlaColors.Mint else DlaColors.TextDim,
        fontSize = 12.sp,
        fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) DlaColors.Mint.copy(alpha = 0.14f) else DlaColors.Surface)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 8.dp),
    )
}

@Composable
private fun RegionChip(label: String, active: Boolean, onClick: () -> Unit) {
    Text(
        label,
        color = if (active) DlaColors.Mint else DlaColors.TextDim,
        fontSize = 11.sp,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) DlaColors.Mint.copy(alpha = 0.12f) else DlaColors.Surface)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** 系统 TTS 设置页；部分 ROM 用非标准 action，失败后退回系统设置首页。 */
fun openSystemTtsSettings(context: android.content.Context) {
    val opened = runCatching {
        context.startActivity(
            android.content.Intent("com.android.settings.TTS_SETTINGS")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
    if (!opened) {
        runCatching {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}
