package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardNavRow
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace

/**
 * 待开发页：顶部放已经开放的实验性入口，下方保留后续模块的说明。
 * Apple 实验环境只跳转到 MagicBox 自己的说明与启动页，不会在本页创建任何运行进程。
 */
@Composable
fun PlaceholderScreen(
    onGoHome: () -> Unit,
    onOpenIDroid: () -> Unit,
) {
    val t = LocalTokens.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(title = "待开发", help = PlaceholderHelp)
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
                    subtitle = "iDroid 独立沙盒 · 与虚拟机进程完全隔离",
                    value = "实验",
                    icon = WizardIcons.spark,
                    onClick = onOpenIDroid,
                )
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(64.dp)
                            .background(t.bgFill, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = WizardIcons.cube,
                            contentDescription = null,
                            tint = t.textSecondary,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(18.dp))
                    Text(
                        text = "更多模块正在规划中",
                        style = TextStyle(
                            fontSize = 19.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = t.textPrimary,
                        ),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "节点浏览与连接已经合并到 VPN 页的推荐节点；后续新功能会在这里陆续上线。",
                        style = TextStyle(fontSize = 14.sp, lineHeight = 22.sp, color = t.textSecondary),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(22.dp))
                    WizardButton(
                        text = "回到 VPN",
                        onClick = onGoHome,
                        modifier = Modifier.fillMaxWidth(),
                        style = WizardButtonStyle.Secondary,
                    )
                }
            }
        }
    }
}

private val PlaceholderHelp = HelpContent(
    title = "待开发",
    sections = listOf(
        HelpSection(
            heading = "这一栏放什么",
            body = "这里预留给后续的新功能模块。目前开放了 Apple 实验环境入口，更多模块会陆续上线。",
        ),
        HelpSection(
            heading = "Apple 实验环境",
            body = "通过第三方 iDroid 在独立 App 沙盒中体验 iOS 用户态。MagicBox 只做设备提示、安装引导和启动，不与本地 Linux 虚拟机共享任何进程、内存、文件或端口。",
        ),
        HelpSection(
            heading = "节点去哪了",
            body = "节点卡片已合并到 VPN 页的推荐节点区域，可左右滑动查看；点「全部节点」可搜索、筛选和测速全部节点。",
        ),
    ),
)