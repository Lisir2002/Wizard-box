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
 * Apple 实验环境入口进入 MagicBox 内置的环境管理页；只有启动后 iDroid 才在独立 :idroid 进程运行。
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
                    subtitle = "内置 iDroid · 独立进程 · 与虚拟机隔离",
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
            body = "内置 iDroid 0.14.0 运行环境已编入 MagicBox，配置、固件准备与启动全部在应用内完成；iDroid 运行在独立 :idroid 进程树中，不与本地 Linux 虚拟机共享进程、文件或端口。",
        ),
        HelpSection(
            heading = "节点去哪了",
            body = "节点卡片已合并到 VPN 页的推荐节点区域，可左右滑动查看；点「全部节点」可搜索、筛选和测速全部节点。",
        ),
    ),
)