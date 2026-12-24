package com.wizard.wmb.ui.screens

import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardTopBar
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.compose.ui.Alignment
import com.wizard.wmb.ui.vm.ProfileViewModel
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.wizard.wmb.core.model.FlowRecord
import com.wizard.wmb.data.Repository
import com.wizard.wmb.core.model.trafficText
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardDivider
import com.wizard.wmb.ui.components.WizardEmptyState
import com.wizard.wmb.ui.components.WizardInfoRow
import com.wizard.wmb.ui.components.WizardMetric
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.enterUp
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/**
 * 使用：用量合计与流量明细。
 *
 * 订阅的更新与地址归节点页管，这里只回答「用了多少流量」。
 * 整页只有一条滚动容器，内容铺到屏幕底部，底栏背后始终有可折射的画面。
 */
@Composable
fun SubscriptionScreen(repo: Repository, onBack: (() -> Unit)? = null) {
    // T-Profile：3 处 collectAsState 聚合为单一 ProfileUiState，交互与视觉零变化
    val vm: ProfileViewModel = viewModel(factory = ProfileViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val records = state.flowRecords
    val user = state.user
    val t = LocalTokens.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase),
    ) {
        WizardTopBar(
            title = "使用",
            subtitle = if (records.isEmpty()) null else "${records.size} 条记录",
            onBack = onBack,
            help = UsageHelp,
        )

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .weight(1f),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 4.dp,
                bottom = 16.dp + LocalBarReserve.current,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item(key = "summary") {
                WizardCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(WizardSpace.md)) {
                        WizardInfoRow(label = "已用流量", value = user.trafficText())
                        WizardDivider()
                        WizardInfoRow(label = "流量记录", value = "${records.size} 条")
                    }
                }
            }

            item(key = "detailTitle") {
                SectionTitle(text = "流量明细")
            }

            if (records.isEmpty()) {
                item(key = "empty") {
                    WizardEmptyState(
                        title = "还没有流量记录",
                        description = "连接并使用节点后，这里会显示每条扣费明细",
                    )
                }
            } else {
                itemsIndexed(
                    items = records,
                    key = { index, record -> "${record.date}-$index" },
                ) { index, record ->
                    FlowRecordCard(record = record, modifier = Modifier.enterUp(index))
                }
            }
        }
    }
}

/** 单条扣费明细：首行日期与合计对齐两端，上下行与倍率在下面一行，放不下时自动换行 */
@Composable
private fun FlowRecordCard(record: FlowRecord, modifier: Modifier = Modifier) {
    val t = LocalTokens.current
    WizardCard(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = WizardSpace.md, vertical = WizardSpace.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = record.date,
                    style = WizardType.body,
                    color = t.textPrimary,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = record.total,
                    style = WizardType.label,
                    color = t.textPrimary,
                    maxLines = 1,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                WizardMetric(icon = WizardIcons.upload, text = record.upload)
                WizardMetric(icon = WizardIcons.download, text = record.download)
                Text(
                    text = "${record.rate} 倍",
                    style = WizardType.caption,
                    color = t.textTertiary,
                    maxLines = 1,
                )
            }
        }
    }
}

private val UsageHelp = HelpContent(
    title = "使用与流量明细",
    sections = listOf(
        HelpSection(
            heading = "流量明细",
            body = "每条记录显示日期、上下行流量、倍率与合计，按节点倍率扣减套餐流量。",
        ),
        HelpSection(
            heading = "数据来源",
            body = "用量合计与明细来自门户，登录后自动同步；未登录或没有记录时显示为空。",
        ),
    ),
)
