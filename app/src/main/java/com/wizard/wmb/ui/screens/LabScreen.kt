package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wizard.wmb.apple.IDroidBridge
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.successColor
import kotlinx.coroutines.delay

/**
 * 实验室入口页：把彼此隔离的内置实验环境放在同一处。
 * 每个实验室都有独立模块、独立进程与独立数据目录；主进程只展示状态并进入对应管理页。
 */
@Composable
fun LabScreen(
    onOpenIDroid: () -> Unit,
) {
    val t = LocalTokens.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var appleRunning by remember { mutableStateOf(false) }
    var appleInstalled by remember { mutableStateOf(false) }

    fun refresh() {
        val apple = IDroidBridge.runtimeState(context)
        appleRunning = apple.running
        appleInstalled = apple.firmwareInstalled
    }

    LaunchedEffect(Unit) {
        refresh()
        while (true) {
            delay(1600)
            refresh()
        }
    }

    androidx.compose.runtime.DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(title = "实验室", help = LabHelp)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding)
                .padding(bottom = 16.dp + LocalBarReserve.current),
        ) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))

            SectionTitle(text = "实验功能")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                WizardNavRow(
                    title = "Apple 实验环境",
                    subtitle = "内置 iDroid · 独立进程 · 与虚拟机隔离",
                    value = when {
                        appleRunning -> "运行中"
                        appleInstalled -> "已就绪"
                        else -> "未配置"
                    },
                    valueColor = if (appleRunning || appleInstalled) t.successColor else t.textSecondary,
                    icon = WizardIcons.spark,
                    onClick = onOpenIDroid,
                )
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            Text(
                text = "后续实验环境会在这里陆续加入",
                style = WizardType.caption,
                color = t.textTertiary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private val LabHelp = HelpContent(
    title = "实验室",
    sections = listOf(
        HelpSection(
            heading = "这一栏放什么",
            body = "实验室收纳 MagicBox 内置的独立实验环境。每个环境都有自己的模块、进程、数据目录与原生库，未启动时不会常驻。",
        ),
        HelpSection(
            heading = "Apple 实验环境",
            body = "内置 iDroid，运行在独立的 :idroid 进程树中；固件与数据位于 files/apple，与主应用、Linux 虚拟机隔离。",
        ),
        HelpSection(
            heading = "资源与边界",
            body = "Apple 实验环境与 Linux 虚拟机同一时间只运行一个环境。进程隔离用于避免崩溃、生命周期与数据互相污染，不等同于系统级安全沙箱。",
        ),
    ),
)
