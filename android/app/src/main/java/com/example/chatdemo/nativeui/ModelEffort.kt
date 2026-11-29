package com.example.chatdemo.nativeui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 模型 + 思考强度：两个区的统一入口。
 *
 * 一个胶囊显示「当前模型 + 档位徽标」，点开是同一个对话框选模型、选档位；
 * 图标是自绘的「表盘」——指针偏左=轻、居中=平衡、偏右=重，和别家图标区分开。
 *
 * 这一轮优化的是可读性和可操作性：
 * - 胶囊用「模型名 + 高亮档位徽标 + 下拉箭头」表达「点我能换」，不再像一块静态标签；
 * - 对话框先列已缓存模型（点选即换），手动输入折叠起来，避免一打开就弹键盘；
 * - 三档改成等宽卡片，每档带一句人话说明，选中的档位有描边和底色。
 */
@Composable
fun ModelEffortPill(mode: String?, onClick: () -> Unit) {
    val accent = if (mode == "agent") DlaColors.Mint else DlaColors.Warm
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(14.dp))
                .background(DlaColors.Surface)
                .border(1.dp, accent.copy(alpha = 0.32f), RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(start = 10.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ModelDialGlyph(color = accent, size = 16.dp, level = ChatEngine.thinkingLevel)
            Spacer(Modifier.width(7.dp))
            Text(
                ChatEngine.model.ifBlank { Lang.t("选择模型") },
                color = DlaColors.Text,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 180.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                levelLabel(ChatEngine.thinkingLevel),
                color = accent,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(accent.copy(alpha = 0.15f))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )
            Spacer(Modifier.width(4.dp))
            Text("▾", color = accent.copy(alpha = 0.8f), fontSize = 11.sp)
        }
    }
}

fun levelLabel(level: String): String = when (level) {
    "low" -> Lang.t("低")
    "high" -> Lang.t("高")
    else -> Lang.t("中")
}

private fun effortHint(level: String): String = when (level) {
    "low" -> Lang.t("快 · 省")
    "high" -> Lang.t("深 · 慢")
    else -> Lang.t("平衡")
}

/** 自绘表盘图标：圆环 + 指针（指针角度随档位） */
@Composable
fun ModelDialGlyph(color: Color, size: Dp = 14.dp, level: String = "medium") {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val stroke = w * 0.12f
        val radius = w * 0.40f
        val center = Offset(w / 2f, this.size.height / 2f)
        drawCircle(color = color.copy(alpha = 0.85f), radius = radius, center = center, style = Stroke(width = stroke))
        val angle = when (level) {
            "low" -> -40f
            "high" -> 40f
            else -> 0f
        }
        val radians = Math.toRadians(angle.toDouble() - 90.0)
        drawLine(
            color = color,
            start = center,
            end = Offset(
                center.x + (radius * 0.72f * Math.cos(radians)).toFloat(),
                center.y + (radius * 0.72f * Math.sin(radians)).toFloat(),
            ),
            strokeWidth = stroke * 1.1f,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
fun ModelEffortDialog(onDismiss: () -> Unit, onApplied: () -> Unit) {
    var model by remember { mutableStateOf(ChatEngine.model) }
    var level by remember { mutableStateOf(ChatEngine.thinkingLevel) }
    var editing by remember { mutableStateOf(false) }
    // 每次打开都重新读缓存（设置页刚拉取完就能看到），不在 remember 里冻结
    val cached = ChatEngine.cachedModels
    val accent = DlaColors.Warm

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DlaColors.Surface,
        title = {
            Column {
                Text(Lang.t("模型与思考强度"), fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Spacer(Modifier.height(2.dp))
                Text(
                    Lang.t("一个入口切换本次对话的模型和推理档位"),
                    color = DlaColors.TextDim,
                    fontSize = 10.sp,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 470.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                SectionLabel(Lang.t("模型"))
                if (editing) {
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text(Lang.t("模型名（可直接输入）")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton(onClick = { editing = false }) {
                        Text(Lang.t("收起手动输入"), color = DlaColors.TextDim, fontSize = 11.sp)
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(DlaColors.SurfaceHigh)
                            .clickable { editing = true }
                            .padding(horizontal = 10.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                model.ifBlank { Lang.t("未设置模型") },
                                color = DlaColors.Text,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                Lang.t("点按手动输入模型名"),
                                color = DlaColors.TextDim,
                                fontSize = 9.sp,
                            )
                        }
                        Text("✎", color = accent, fontSize = 13.sp)
                    }
                }

                if (cached.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        Lang.t("已缓存 %d 个模型（点选切换）", cached.size),
                        color = DlaColors.TextDim,
                        fontSize = 10.sp,
                    )
                    Spacer(Modifier.height(5.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 190.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        cached.forEach { name ->
                            val active = name == model
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(
                                        if (active) accent.copy(alpha = 0.14f) else DlaColors.SurfaceHigh
                                    )
                                    .clickable { model = name; editing = false }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    name,
                                    color = if (active) accent else DlaColors.Text,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (active) {
                                    Text("✓", color = accent, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                } else {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        Lang.t("还没有缓存模型：可在设置页点「选择」拉取，或直接手动输入。"),
                        color = DlaColors.TextDim,
                        fontSize = 10.sp,
                    )
                }

                Spacer(Modifier.height(14.dp))
                SectionLabel(Lang.t("思考强度"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("low", "medium", "high").forEach { key ->
                        val active = key == level
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(11.dp))
                                .background(
                                    if (active) accent.copy(alpha = 0.16f) else DlaColors.SurfaceHigh
                                )
                                .border(
                                    1.dp,
                                    if (active) accent.copy(alpha = 0.55f) else Color.Transparent,
                                    RoundedCornerShape(11.dp),
                                )
                                .clickable { level = key }
                                .padding(vertical = 9.dp, horizontal = 4.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                levelLabel(key),
                                color = if (active) accent else DlaColors.Text,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                effortHint(key),
                                color = DlaColors.TextDim,
                                fontSize = 9.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(7.dp))
                Text(
                    Lang.t("低≈2K / 中≈4K / 高≈8K tokens；部分供应商由官方端点控制，档位只影响支持该参数的模型。"),
                    color = DlaColors.TextDim,
                    fontSize = 9.sp,
                    lineHeight = 13.sp,
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (model.isNotBlank()) ChatEngine.model = model.trim()
                    ChatEngine.thinkingLevel = level
                    onApplied()
                },
                enabled = model.isNotBlank(),
            ) {
                Text(Lang.t("应用"), color = if (model.isNotBlank()) accent else DlaColors.TextDim)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(Lang.t("取消"), color = DlaColors.TextDim) }
        },
    )
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        color = DlaColors.TextDim,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
    )
    Spacer(Modifier.height(6.dp))
}
