package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.wizard.wmb.apple.DeviceProfile
import com.wizard.wmb.apple.IDroidBridge
import com.wizard.wmb.apple.IDroidEnvironment
import com.wizard.wmb.apple.IDroidInstallState
import com.wizard.wmb.apple.IDroidReadiness
import com.wizard.wmb.apple.ReadinessItem
import com.wizard.wmb.apple.ReadinessLevel
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor

/**
 * Apple 实验环境入口页。
 *
 * 运行环境不是 MagicBox 内的新进程或新引擎，而是独立安装的第三方 App iDroid：
 * 它拥有独立包名、独立 UID、独立沙盒与独立进程树，和本地 QEMU/Alpine 虚拟机没有任何共享进程、
 * 内存、文件、端口或环境变量。MagicBox 只做设备情况提示、安装引导和系统 Intent 启动。
 */
@Composable
internal fun IDroidScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val t = LocalTokens.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var installed by remember { mutableStateOf(IDroidBridge.installState(context)) }
    var profile by remember { mutableStateOf(IDroidBridge.deviceProfile(context)) }
    var hint by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        installed = IDroidBridge.installState(context)
        profile = IDroidBridge.deviceProfile(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val readiness = remember(profile) { IDroidEnvironment.evaluate(profile) }

    fun openUrl(url: String) {
        hint = if (IDroidBridge.openUrl(context, url)) {
            null
        } else {
            "没有可用的浏览器来打开这个链接"
        }
    }

    fun primaryAction() {
        hint = if (installed.installed) {
            if (IDroidBridge.launch(context)) null else "无法启动 iDroid，请确认它已正确安装"
        } else {
            if (IDroidBridge.openUrl(context, IDroidEnvironment.OFFICIAL_SITE)) {
                null
            } else {
                "没有可用的浏览器来打开下载页"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(
            title = "Apple 实验环境",
            onBack = onBack,
            help = IDroidHelp,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            Spacer(modifier = Modifier.height(WizardSpace.sm))

            HeroCard(
                installed = installed,
                onPrimary = { primaryAction() },
                onRefresh = {
                    hint = null
                    refresh()
                },
                hint = hint,
            )

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "进程与数据隔离")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            IsolationCard(installed = installed)

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "设备条件")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            ReadinessCard(readiness = readiness)

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "使用步骤")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            StepsCard()

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            NoticeCard()

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            SectionTitle(text = "官方资源")
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            ResourcesCard(
                onOpenSite = { openUrl(IDroidEnvironment.OFFICIAL_SITE) },
                onOpenReleases = { openUrl(IDroidEnvironment.RELEASES_PAGE) },
                onOpenSource = { openUrl(IDroidEnvironment.SOURCE_CODE) },
            )

            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }
}

@Composable
private fun HeroCard(
    installed: IDroidInstallState,
    onPrimary: () -> Unit,
    onRefresh: () -> Unit,
    hint: String?,
) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(t.bgFill),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = WizardIcons.layers,
                        contentDescription = null,
                        tint = t.textPrimary,
                        modifier = Modifier.size(28.dp),
                    )
                }
                Spacer(modifier = Modifier.width(WizardSpace.sm))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "iDroid 实验环境",
                        style = WizardType.headline,
                        color = t.textPrimary,
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "独立 App 沙盒 · iOS 用户态",
                        style = WizardType.captionLarge,
                        color = t.textSecondary,
                    )
                }
            }

            Spacer(modifier = Modifier.height(WizardSpace.sm))
            Text(
                text = "通过第三方开源项目 iDroid，在 Android 上原生运行 iOS 用户态。MagicBox 只负责设备提示、安装引导和启动，不打包 iDroid 代码，也不下载或托管 Apple 固件。",
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )

            Spacer(modifier = Modifier.height(WizardSpace.md))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.bgFill)
                    .padding(horizontal = WizardSpace.sm, vertical = 12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = if (installed.installed) "iDroid 已安装" else "尚未安装 iDroid",
                        style = WizardType.bodyStrong,
                        color = t.textPrimary,
                        modifier = Modifier.weight(1f),
                    )
                    if (installed.installed) {
                        Text(
                            text = installed.versionName?.let { "v$it" } ?: "版本未知",
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (installed.installed) {
                        if (installed.independentUid) {
                            "独立沙盒校验通过 · UID ${installed.uid ?: "未知"}"
                        } else {
                            "隔离校验异常：检测到与 MagicBox 相同的 UID"
                        }
                    } else {
                        "安装官方 APK 后，返回本页会自动刷新；也可随时点击“重新检测”。"
                    },
                    style = WizardType.captionLarge,
                    color = if (installed.installed && !installed.independentUid) t.dangerColor else t.textSecondary,
                )
            }

            Spacer(modifier = Modifier.height(WizardSpace.md))
            WizardButton(
                text = if (installed.installed) "启动 iDroid" else "下载 iDroid",
                onClick = onPrimary,
                modifier = Modifier.fillMaxWidth(),
                style = WizardButtonStyle.Primary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardButton(
                text = "重新检测",
                onClick = onRefresh,
                modifier = Modifier.fillMaxWidth(),
                style = WizardButtonStyle.Secondary,
            )
            hint?.let {
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                Text(
                    text = it,
                    style = WizardType.captionLarge,
                    color = t.warningColor,
                )
            }
        }
    }
}

@Composable
private fun IsolationCard(installed: IDroidInstallState) {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Text(
                text = "与本地虚拟机完全隔离",
                style = WizardType.bodyStrong,
                color = t.textPrimary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            IsolationPoint(
                title = "独立应用与 UID",
                body = "iDroid 使用包名 ${IDroidEnvironment.PACKAGE_NAME} 单独安装，由 Android 分配独立应用 UID；与 com.wizard.wmb 不共享进程、内存、私有文件或环境变量。",
            )
            IsolationPoint(
                title = "独立进程树",
                body = "iOS 的所有进程都是 iDroid 的子进程。MagicBox 的 QEMU 与 Alpine 进程不会进入这棵进程树，iDroid 也不会挂载或读写我们的虚拟磁盘和 rootfs。",
            )
            IsolationPoint(
                title = "只通过系统 Intent 启动",
                body = "本页只查询包信息并通过 Android 启动接口打开 iDroid；不在 MagicBox 进程内加载它的原生库、不执行它的二进制，也不传递任何文件描述符、端口或 QEMU 参数。",
            )
            IsolationPoint(
                title = "卸载互不影响",
                body = "卸载 MagicBox 不会删除 iDroid 的系统与数据；卸载 iDroid 也不会触碰我们的 Linux 环境、工作区或镜像。",
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardDivider()
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            Text(
                text = if (installed.installed) {
                    if (installed.independentUid) {
                        "当前校验：独立包名 + 独立 UID，满足进程级隔离边界。"
                    } else {
                        "当前校验失败：检测到同一应用 UID，请停止使用并检查安装来源。"
                    }
                } else {
                    "安装 iDroid 后会自动校验其独立 UID；不安装时不会创建任何相关进程。"
                },
                style = WizardType.captionLarge,
                color = when {
                    installed.installed && !installed.independentUid -> t.dangerColor
                    installed.installed -> t.successColor
                    else -> t.textTertiary
                },
            )
        }
    }
}

@Composable
private fun IsolationPoint(title: String, body: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 7.dp)
                .size(5.dp)
                .clip(CircleShape)
                .background(t.textTertiary),
        )
        Spacer(modifier = Modifier.width(WizardSpace.xs))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(text = body, style = WizardType.captionLarge, color = t.textSecondary)
        }
    }
}

@Composable
private fun ReadinessCard(readiness: IDroidReadiness) {
    val t = LocalTokens.current
    val summaryColor = when {
        readiness.blockers > 0 -> t.dangerColor
        readiness.checks > 0 -> t.warningColor
        else -> t.successColor
    }
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(t.bgFill)
                    .padding(horizontal = WizardSpace.sm, vertical = 10.dp),
            ) {
                Text(
                    text = readiness.summary,
                    style = WizardType.bodyStrong,
                    color = summaryColor,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "这里只做前置提示，最终结果以 iDroid 首次启动向导的逐项检测为准。",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            readiness.items.forEachIndexed { index, item ->
                if (index > 0) {
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardDivider()
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                }
                ReadinessRow(item = item)
            }
        }
    }
}

@Composable
private fun ReadinessRow(item: ReadinessItem) {
    val t = LocalTokens.current
    val (label, color, fill) = when (item.level) {
        ReadinessLevel.READY -> Triple("满足", t.successColor, t.status.successFill)
        ReadinessLevel.CHECK -> Triple("需确认", t.warningColor, t.status.warningFill)
        ReadinessLevel.BLOCKED -> Triple("不满足", t.dangerColor, t.status.dangerFill)
        ReadinessLevel.UNKNOWN -> Triple("待检测", t.textSecondary, t.bgFill)
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = item.title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = item.actual,
                style = WizardType.captionLarge,
                color = t.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = item.detail,
                style = WizardType.caption,
                color = t.textTertiary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "要求：${item.requirement}",
                style = WizardType.caption,
                color = t.textTertiary,
            )
        }
        Spacer(modifier = Modifier.width(WizardSpace.xs))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(100.dp))
                .background(fill)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(text = label, style = WizardType.caption, color = color)
        }
    }
}

@Composable
private fun StepsCard() {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            StepRow(
                number = "1",
                title = "下载并安装官方 iDroid",
                body = "打开官方页面或 GitHub Releases 下载 APK，用系统安装器安装。MagicBox 不会代为静默安装。",
            )
            StepRow(
                number = "2",
                title = "在 iDroid 内完成首次配置",
                body = "按它自己的向导解除子进程限制、允许后台运行并下载准备 iOS 固件（约 11 GB，iOS 需要约 50 GB 可用空间）。",
            )
            StepRow(
                number = "3",
                title = "回到本页启动",
                body = "本页检测到安装后可直接启动。iOS 运行在独立应用沙盒中，与本地 Linux 虚拟机互不共享进程。",
            )
        }
    }
}

@Composable
private fun StepRow(number: String, title: String, body: String) {
    val t = LocalTokens.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(26.dp)
                .clip(CircleShape)
                .background(t.bgFill),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = number, style = WizardType.captionLarge, color = t.textPrimary)
        }
        Spacer(modifier = Modifier.width(WizardSpace.sm))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = WizardType.bodyStrong, color = t.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(text = body, style = WizardType.captionLarge, color = t.textSecondary)
        }
    }
}

@Composable
private fun NoticeCard() {
    val t = LocalTokens.current
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(WizardSpace.md)) {
            Text(
                text = "实验性提示",
                style = WizardType.bodyStrong,
                color = t.warningColor,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "iDroid 仍在快速开发中：部分系统服务、Apple 账户登录、视频解码和实验系统可能不可用；App Store 下载的加密应用不能运行。",
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "固件由 iDroid 从其官方渠道下载，不随 MagicBox 分发；使用 Apple 软件需自行遵守其许可协议。iDroid 0.14.0 的包环境带有默认 SSH 密码，安装后请先在 iDroid 设置中修改。",
                style = WizardType.captionLarge,
                color = t.textSecondary,
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            Text(
                text = "MagicBox 与 iDroid、Apple、Google 均无关联。",
                style = WizardType.caption,
                color = t.textTertiary,
            )
        }
    }
}

@Composable
private fun ResourcesCard(
    onOpenSite: () -> Unit,
    onOpenReleases: () -> Unit,
    onOpenSource: () -> Unit,
) {
    WizardCard(modifier = Modifier.fillMaxWidth()) {
        Column {
            WizardNavRow(
                title = "iDroid 官网（中文）",
                subtitle = "设备要求、使用说明与下载入口",
                onClick = onOpenSite,
            )
            WizardDivider()
            WizardNavRow(
                title = "GitHub Releases",
                subtitle = "官方 APK 与版本更新",
                onClick = onOpenReleases,
            )
            WizardDivider()
            WizardNavRow(
                title = "项目源码",
                subtitle = "tiann/iDroid · GPL-3.0",
                onClick = onOpenSource,
            )
        }
    }
}

private val IDroidHelp = HelpContent(
    title = "Apple 实验环境",
    sections = listOf(
        HelpSection(
            heading = "这是什么",
            body = "这是通过第三方开源项目 iDroid 体验 iOS 的入口。iDroid 不是虚拟机，也不使用 QEMU；它在 Android 普通应用沙盒内运行未经修改的 iOS 用户态。",
        ),
        HelpSection(
            heading = "为什么完全隔离",
            body = "iDroid 作为独立 APK 安装，包名为 dev.idroid.panel，拥有独立应用 UID、独立数据目录与独立进程树。MagicBox 只通过系统 Intent 启动它，不会把任何 QEMU/Alpine 进程、文件、端口或环境变量传过去。",
        ),
        HelpSection(
            heading = "为什么需要自己安装",
            body = "iDroid 使用 GPL-3.0 协议，且 Apple 固件由它自己在首次配置时下载。MagicBox 不打包它的代码、APK 或固件，只提供设备检查、安装引导和启动入口。",
        ),
        HelpSection(
            heading = "设备条件",
            body = "官方要求 arm64 且支持 LSE 原子指令、Linux 5.13+（部分 5.10 内核回移也可）、Android 11+、6 GB 内存（8 GB 推荐）、iOS 约 50 GB 可用空间以及受支持的 GPU。最终以 iDroid 首次启动向导的检测为准。",
        ),
    ),
)