package com.wizard.wmb.ui.screens

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wizard.wmb.apple.IDroidBridge
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Apple 启动诊断独立页：完整展示最近一次启动现场，支持刷新、分段复制、全部复制/分享与折叠。
 */
@Composable
internal fun IDroidDiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val t = LocalTokens.current
    val clipboard = LocalClipboardManager.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var sections by remember { mutableStateOf<List<IDroidBridge.AppleDiagnosticSection>>(emptyList()) }
    var collapsed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var loaded by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshKey by remember { mutableStateOf(0) }
    var updatedAt by remember { mutableStateOf(0L) }
    var copied by remember { mutableStateOf<String?>(null) }

    BackHandler(onBack = onBack)

    LaunchedEffect(refreshKey) {
        refreshing = true
        val next = withContext(Dispatchers.IO) { IDroidBridge.diagnosticSections(context) }
        sections = next
        updatedAt = System.currentTimeMillis()
        loaded = true
        refreshing = false
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshKey += 1
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(copied) {
        if (copied != null) {
            delay(1800)
            copied = null
        }
    }

    val report = remember(sections) {
        sections.joinToString("\n\n") { "--- ${it.title} ---\n${it.body}" }.trim()
    }
    val allCollapsed = sections.isNotEmpty() && sections.all { it.title in collapsed }
    val time = remember(updatedAt) {
        if (updatedAt <= 0L) null else SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(updatedAt))
    }

    fun copyText(label: String, text: String) {
        if (text.isBlank()) return
        clipboard.setText(AnnotatedString(text))
        copied = label
    }

    fun shareReport() {
        if (report.isBlank()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "MagicBox Apple 启动诊断")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        val ok = runCatching {
            context.startActivity(Intent.createChooser(send, "分享启动诊断")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        copied = if (ok) "已打开分享面板" else "没有可用于分享的应用"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(
            title = "启动诊断",
            subtitle = time?.let { "最近刷新 $it" },
            onBack = onBack,
            help = DiagnosticsHelp,
            actions = {
                WizardIconButton(
                    icon = WizardIcons.share,
                    contentDescription = "分享启动诊断",
                    onClick = { shareReport() },
                    tint = if (report.isBlank()) t.textTertiary else t.textSecondary,
                )
                WizardIconButton(
                    icon = WizardIcons.refresh,
                    contentDescription = "刷新诊断",
                    onClick = { if (!refreshing) refreshKey += 1 },
                    tint = if (refreshing) t.textTertiary else t.textPrimary,
                )
            },
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = ScreenPadding,
                end = ScreenPadding,
                top = WizardSpace.sm,
                bottom = WizardSpace.xl + LocalBarReserve.current,
            ),
        ) {
            item(key = "summary") {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(WizardSpace.md)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(t.bgFill),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = if (sections.isEmpty()) WizardIcons.warning else WizardIcons.layers,
                                    contentDescription = null,
                                    tint = if (sections.isEmpty()) t.warningColor else t.textPrimary,
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Spacer(modifier = Modifier.width(WizardSpace.sm))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "最近一次 Apple 启动现场",
                                    style = WizardType.bodyStrong,
                                    color = t.textPrimary,
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = when {
                                        refreshing && !loaded -> "正在读取诊断记录…"
                                        sections.isEmpty() -> "暂无诊断记录"
                                        else -> "已捕获 ${sections.size} 个片段"
                                    },
                                    style = WizardType.captionLarge,
                                    color = if (sections.isEmpty()) t.textSecondary else t.successColor,
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        Text(
                            text = if (sections.isEmpty()) {
                                "若无法进入 iOS，请先复现一次启动或崩溃，再回到这里刷新；" +
                                    "页面会汇总崩溃快照、启动链路、启动报告、Apple 进程日志以及 ikernel / GPU 原生日志尾部。"
                            } else {
                                "包含崩溃快照、启动链路、启动报告、Apple 进程日志与 ikernel / gpu-host 原生日志；" +
                                    "只保留最近一次启动的现场，旧崩溃不会混入。"
                            },
                            style = WizardType.caption,
                            color = t.textTertiary,
                        )
                        copied?.let { message ->
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            Text(
                                text = message,
                                style = WizardType.captionLarge,
                                color = t.successColor,
                            )
                        }
                        Spacer(modifier = Modifier.height(WizardSpace.md))
                        Row(modifier = Modifier.fillMaxWidth()) {
                            WizardButton(
                                text = "复制启动诊断",
                                onClick = { copyText("已复制全部启动诊断", report) },
                                modifier = Modifier.weight(1f),
                                style = WizardButtonStyle.Primary,
                                enabled = report.isNotBlank(),
                            )
                            if (sections.size > 1) {
                                Spacer(modifier = Modifier.width(WizardSpace.xs))
                                WizardButton(
                                    text = if (allCollapsed) "全部展开" else "全部收起",
                                    onClick = {
                                        collapsed = if (allCollapsed) emptySet() else sections.map { it.title }.toSet()
                                    },
                                    modifier = Modifier.weight(1f),
                                    style = WizardButtonStyle.Secondary,
                                )
                            }
                        }
                        if (sections.isEmpty() && !refreshing) {
                            Spacer(modifier = Modifier.height(WizardSpace.xs))
                            WizardButton(
                                text = "刷新诊断",
                                onClick = { refreshKey += 1 },
                                modifier = Modifier.fillMaxWidth(),
                                style = WizardButtonStyle.Outline,
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(WizardSpace.md))
            }

            itemsIndexed(sections, key = { _, item -> item.title }) { _, section ->
                val expanded = section.title !in collapsed
                DiagnosticSectionCard(
                    section = section,
                    expanded = expanded,
                    onToggle = {
                        collapsed = if (expanded) collapsed + section.title else collapsed - section.title
                    },
                    onCopy = { copyText("已复制「${section.title}」", section.body) },
                )
                Spacer(modifier = Modifier.height(WizardSpace.sm))
            }
        }
    }
}

@Composable
private fun DiagnosticSectionCard(
    section: IDroidBridge.AppleDiagnosticSection,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCopy: () -> Unit,
) {
    val t = LocalTokens.current
    val lines = remember(section.body) { section.body.lines().size }
    val sizeLabel = remember(section.body) {
        val bytes = section.body.toByteArray(Charsets.UTF_8).size
        if (bytes >= 1024) String.format(Locale.US, "%.1f KB", bytes / 1024f) else "$bytes B"
    }
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = WizardSpace.md, top = WizardSpace.sm, bottom = WizardSpace.sm),
                ) {
                    Text(
                        text = section.title,
                        style = WizardType.bodyStrong,
                        color = t.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "$lines 行 · $sizeLabel",
                        style = WizardType.caption,
                        color = t.textTertiary,
                    )
                }
                WizardIconButton(
                    icon = WizardIcons.copy,
                    contentDescription = "复制${section.title}",
                    onClick = onCopy,
                    tint = t.textSecondary,
                )
                Box(
                    modifier = Modifier
                        .padding(end = WizardSpace.md)
                        .size(20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = WizardIcons.chevronDown,
                        contentDescription = if (expanded) "收起" else "展开",
                        tint = t.textSecondary,
                        modifier = Modifier
                            .size(20.dp)
                            .rotate(if (expanded) 180f else 0f),
                    )
                }
            }
            if (expanded) {
                WizardDivider()
                SelectionContainer {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                            .horizontalScroll(rememberScrollState())
                            .padding(WizardSpace.md),
                    ) {
                        Text(
                            text = section.body,
                            style = WizardType.captionLarge.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 18.sp,
                            ),
                            color = t.textSecondary,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }
}

private val DiagnosticsHelp = HelpContent(
    title = "启动诊断",
    sections = listOf(
        HelpSection(
            heading = "记录范围",
            body = "只汇总最近一次 Apple 启动的现场：崩溃快照、启动链路、启动报告、Apple 进程日志，以及 ikernel 与 GPU Host 原生日志尾部。旧版本或更早启动留下的崩溃快照不会混入。",
        ),
        HelpSection(
            heading = "如何使用",
            body = "点击某个片段标题可展开或收起，横向滑动查看长行日志，长按可选择文本；点击片段右侧复制按钮只复制该片段，顶部按钮可一次复制或分享全部诊断。",
        ),
        HelpSection(
            heading = "刷新时机",
            body = "从 Apple 环境返回、重新复现启动失败或修改配置后，点右上角刷新按钮重新读取；在独立页面停留时不会覆盖已展开状态。",
        ),
    ),
)
