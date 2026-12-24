package com.wizard.wmb.ui.screens.profile

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType

/** 我的页里可独立打开的二级页面 */
internal enum class ProfilePage(val title: String) {
    Account("账号与套餐"),
    Kernel("内核组件"),
    Update("软件更新"),
    Routing("分应用代理"),
    Permissions("权限管理"),
    Appearance("主题"),
    Logs("运行日志"),
    About("关于 Wizard MagicBox"),
    AiProviders("AI 供应商"),
    Search("搜索服务"),
    AgentPrompt("Agent 指令"),
    LinuxEnv("Linux 环境"),
    Terminal("终端"),
}

/**
 * 二级页的统一外壳：顶部返回 + 页面标题，正文顺序往下排，
 * 末尾按底栏高度留白，保证最后一项不会被玻璃胶囊压住。
 */
@Composable
internal fun ProfileSubPage(
    title: String,
    onBack: () -> Unit,
    help: HelpContent? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize()) {
        // 标题行留在滚动容器之外：二级页翻到底时返回键也在原位
        WizardTopBar(title = title, onBack = onBack, help = help, actions = actions)
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = ScreenPadding),
        ) {
            content()
            Spacer(modifier = Modifier.height(WizardSpace.xl + LocalBarReserve.current))
        }
    }
}
