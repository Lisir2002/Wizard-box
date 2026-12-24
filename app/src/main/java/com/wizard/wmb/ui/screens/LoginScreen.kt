package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpIconButton
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCheckbox
import com.wizard.wmb.ui.components.WizardErrorBanner
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardTextField
import com.wizard.wmb.ui.components.TopBarIconOverhang
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.vm.AuthViewModel

/** 登录页：账号密码、游客入口与帮助，说明文字收进右上角问号 */
@Composable
fun LoginScreen(
    repo: Repository,
    onBack: (() -> Unit)? = null,
    onGuest: (() -> Unit)? = null,
) {
    val vm: AuthViewModel = viewModel(factory = AuthViewModel.factory(repo))
    val state by vm.uiState.collectAsState()
    val busy = state.busy

    var email by rememberSaveable { mutableStateOf(vm.savedEmail().orEmpty()) }
    var password by rememberSaveable { mutableStateOf("") }
    var rememberMe by rememberSaveable { mutableStateOf(true) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    val t = LocalTokens.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase)
            .statusBarsPadding()
            .verticalScroll(rememberScrollState()),
    ) {
        // 与全局顶栏同一边距：48dp 图标按钮压在收窄后的行留白上，图标边缘对齐正文
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = WizardSpace.md - TopBarIconOverhang,
                    end = WizardSpace.md - TopBarIconOverhang,
                    top = WizardSpace.xl,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                WizardIconButton(
                    icon = WizardIcons.back,
                    contentDescription = "返回",
                    onClick = onBack,
                )
            }
            Text(
                text = "Wizard MagicBox",
                style = WizardType.display,
                color = t.textPrimary,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = if (onBack == null) TopBarIconOverhang else 0.dp),
            )
            HelpIconButton(content = LoginHelp)
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = WizardSpace.md, vertical = WizardSpace.xl),
        ) {
            WizardTextField(
                value = email,
                onValueChange = { email = it },
                placeholder = "邮箱",
                keyboardType = KeyboardType.Email,
            )
            Spacer(modifier = Modifier.height(WizardSpace.sm))
            WizardTextField(
                value = password,
                onValueChange = { password = it },
                placeholder = "密码",
                keyboardType = KeyboardType.Password,
                visualTransformation = PasswordVisualTransformation(),
            )
            Spacer(modifier = Modifier.height(WizardSpace.xs))
            WizardCheckbox(
                checked = rememberMe,
                onCheckedChange = { rememberMe = it },
                label = "记住账号，下次自动登录",
            )

            error?.let { message ->
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                WizardErrorBanner(text = message)
            }

            Spacer(modifier = Modifier.height(WizardSpace.lg))

            WizardButton(
                text = if (busy) "正在连接站点" else "登录",
                onClick = {
                    vm.login(email.trim(), password, rememberMe) { message -> error = message }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy && email.isNotBlank() && password.isNotEmpty(),
            )

            if (onGuest != null) {
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                WizardButton(
                    text = "暂不登录，先进入应用",
                    onClick = onGuest,
                    modifier = Modifier.fillMaxWidth(),
                    style = WizardButtonStyle.Outline,
                    enabled = !busy,
                )
            }
        }
    }
}

private val LoginHelp = HelpContent(
    title = "登录与游客模式",
    sections = listOf(
        HelpSection(
            heading = "登录",
            body = "登录后会自动读取账号套餐、订阅里的节点与流量明细。首次登录需要等待几秒，用于通过站点的人机校验。",
        ),
        HelpSection(
            heading = "游客模式",
            body = "不登录也能直接进入应用，先熟悉界面与本地设置。节点列表、套餐余量与用量记录在登录后才会同步，后续也会支持在游客模式下导入自己的订阅。",
        ),
        HelpSection(
            heading = "记住账号",
            body = "勾选后下次启动会自动登录。账号信息加密保存在应用私有目录，退出登录会一并清除。",
        ),
    ),
)
