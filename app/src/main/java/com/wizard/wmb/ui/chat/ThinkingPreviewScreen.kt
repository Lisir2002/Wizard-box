package com.wizard.wmb.ui.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.model.ChatThinking
import com.wizard.wmb.ui.components.LiveElapsedText
import com.wizard.wmb.ui.components.formatElapsed
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardType

/**
 * 思考过程全屏阅读页：与数学卡片的全屏预览一致，从思考标签行的放大按钮进入。
 * 放大字号、去掉 7 行高度限制，整段内容可自由滚动、选取和复制，公式沿用统一渲染器。
 */
@Composable
internal fun ThinkingPreviewScreen(
    thinking: ChatThinking,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val text = remember(thinking.text) { thinking.text.trim() }
    BackHandler(onBack = onDismiss)
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val enterAlpha by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(180),
        label = "thinkingPreviewEnter",
    )
    val thinkingStreaming = thinking.durationMs <= 0L && thinking.startedAtMs > 0L

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(t.bgBase)
            .graphicsLayer { alpha = enterAlpha }
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = WizardIcons.back,
                    contentDescription = "返回",
                    tint = t.textPrimary,
                    modifier = Modifier.size(21.dp),
                )
            }
            Spacer(Modifier.width(4.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "思考过程",
                    style = WizardType.bodyStrong.copy(fontSize = 17.sp, lineHeight = 23.sp),
                    color = t.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(text = "完整过程", style = WizardType.caption, color = t.textTertiary)
                    if (thinkingStreaming) {
                        Text(text = " · 用时 ", style = WizardType.caption, color = t.textTertiary)
                        LiveElapsedText(
                            startedAtMs = thinking.startedAtMs,
                            finishedDurationMs = thinking.durationMs,
                            active = true,
                            style = WizardType.caption,
                            color = t.textTertiary,
                        )
                    } else if (thinking.durationMs > 0L) {
                        Text(
                            text = " · 用时 " + formatElapsed(thinking.durationMs),
                            style = WizardType.caption,
                            color = t.textTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (text.isNotEmpty()) {
                        Text(
                            text = " · " + text.length + " 字",
                            style = WizardType.caption,
                            color = t.textTertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (text.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("思考过程", text))
                            Toast.makeText(context, "已复制思考过程", Toast.LENGTH_SHORT).show()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = WizardIcons.copy,
                        contentDescription = "复制思考过程",
                        tint = t.textSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        if (text.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                Text("没有可显示的思考内容", style = WizardType.body, color = t.textTertiary)
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 28.dp),
            ) {
                SelectionContainer {
                    MarkdownText(
                        markdown = text,
                        baseStyle = WizardType.body,
                        color = t.textPrimary,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
