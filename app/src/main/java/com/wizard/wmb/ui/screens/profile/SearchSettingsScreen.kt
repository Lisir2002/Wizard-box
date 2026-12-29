package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 搜索服务设置：网页搜索固定使用公开免密钥的 Parallel 搜索通道，
 * 不提供需要 API Key 或实例地址的搜索服务，也不再保留主搜索源切换。
 */
@Composable
internal fun SearchSettingsScreen(repo: Repository, onBack: () -> Unit) {
    val t = LocalTokens.current
    val config by repo.searchProviders.config.collectAsState()

    ProfileSubPage(title = "搜索服务", onBack = onBack, help = SearchSettingsHelp) {
        SectionTitle(text = "当前搜索服务")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                Text(
                    text = config.primaryLabel(),
                    style = WizardType.bodyStrong,
                    color = t.textPrimary,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "免 API Key，返回标题、链接、发布日期与摘要摘录",
                    style = WizardType.caption,
                    color = t.textTertiary,
                )
            }
        }
        Spacer(modifier = Modifier.height(WizardSpace.md))
        Text(
            text = "网页搜索固定使用公开免密钥的 Parallel 搜索接口，不需要填写任何 API Key。" +
                "抓取网页正文和文件内容搜索也都不依赖外部密钥。",
            style = WizardType.footnote,
            color = t.textTertiary,
        )
        Spacer(modifier = Modifier.height(WizardSpace.lg))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = 12.dp)) {
                Text(text = "已启用", style = WizardType.bodyStrong, color = t.textPrimary)
                Spacer(modifier = Modifier.height(2.dp))
                Text(text = "无需保存设置，旧版本保存的搜索源会自动归一化为当前通道。", style = WizardType.caption, color = t.textTertiary)
            }
        }
    }
}

private val SearchSettingsHelp = HelpContent(
    title = "搜索服务",
    sections = listOf(
        HelpSection(
            heading = "网页搜索",
            body = "web_search 固定使用公开免密钥的 Parallel 搜索接口，只需要 query 参数，返回编号结果、链接、发布日期与摘录。",
        ),
        HelpSection(
            heading = "网页抓取",
            body = "web_fetch 在宿主侧直接抓取网页，默认提取可读正文，也可传 format=html 查看原始 HTML。",
        ),
        HelpSection(
            heading = "免密钥",
            body = "网页搜索、网页抓取和文件内容搜索都不需要 API Key；旧版本保存的外部搜索地址与密钥配置会自动清理。",
        ),
    ),
)
