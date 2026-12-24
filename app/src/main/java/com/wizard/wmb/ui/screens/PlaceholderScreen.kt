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
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens

/**
 * 待开发占位页：节点浏览与连接已合并到 VPN 页的推荐节点，
 * 这一栏留给后续新能力，先把预期和入口说明白。
 */
@Composable
fun PlaceholderScreen(onGoHome: () -> Unit) {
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
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            WizardCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Box(
                        modifier = Modifier
                            .size(72.dp)
                            .background(t.bgFill, androidx.compose.foundation.shape.CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = WizardIcons.cube,
                            contentDescription = null,
                            tint = t.textSecondary,
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(
                        text = "这里正在规划中",
                        style = TextStyle(
                            fontSize = 20.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = t.textPrimary,
                        ),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "节点浏览与连接已经合并到 VPN 页的推荐节点，左右滑动卡片即可查看详情并连接；完整节点列表也可以从推荐节点右上角进入。后续新功能会在这里陆续上线。",
                        style = TextStyle(fontSize = 14.sp, lineHeight = 22.sp, color = t.textSecondary),
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(24.dp))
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
            body = "这里预留给后续的新功能模块，目前还没有正式内容。",
        ),
        HelpSection(
            heading = "节点去哪了",
            body = "节点卡片已合并到 VPN 页的推荐节点区域，可左右滑动查看；点「全部节点」可搜索、筛选和测速全部节点。",
        ),
    ),
)
