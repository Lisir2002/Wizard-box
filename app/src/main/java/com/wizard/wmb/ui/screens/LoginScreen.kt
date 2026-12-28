package com.wizard.wmb.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpIconButton
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.TopBarIconOverhang
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCheckbox
import com.wizard.wmb.ui.components.WizardErrorBanner
import com.wizard.wmb.ui.components.WizardIconButton
import com.wizard.wmb.ui.components.WizardTextField
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardShape
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.vm.AuthViewModel

/**
 * 登录页：账号密码、游客入口与帮助，说明文字收进右上角问号。
 *
 * 交互约定：邮箱 IME「下一步」跳到密码，密码 IME「完成」直接登录；密码可切换可见；
 * 校验错误定位到具体输入框，登录中按钮 loading 且禁止重复提交；
 * 键盘弹出时用 imePadding 顶起内容，小屏/横屏可滚动不溢出；点击空白收起键盘。
 */
@OptIn(ExperimentalComposeUiApi::class)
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
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    var validation by remember { mutableStateOf<LoginValidation?>(null) }
    var serverError by rememberSaveable { mutableStateOf<String?>(null) }
    val emailFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val t = LocalTokens.current

    // 用户重新输入时清掉上一次的错误提示，避免旧错误停留在新内容上
    LaunchedEffect(email, password) {
        validation = null
        serverError = null
    }

    val submit: () -> Unit = {
        if (!busy) {
            val invalid = LoginFormPolicy.validate(email, password)
            if (invalid != null) {
                validation = invalid
                serverError = null
                when (LoginFormPolicy.focusTarget(invalid)) {
                    LoginField.Email -> emailFocus.requestFocus()
                    LoginField.Password -> passwordFocus.requestFocus()
                }
            } else {
                validation = null
                serverError = null
                focusManager.clearFocus()
                keyboard?.hide()
                vm.login(email.trim(), password, rememberMe) { message -> serverError = message }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(t.bgBase)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = {
                    focusManager.clearFocus()
                    keyboard?.hide()
                },
            ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState()),
        ) {
            // 与全局顶栏同一边距：48dp 图标按钮压在收窄后的行留白上，图标边缘对齐正文
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = WizardSpace.md - TopBarIconOverhang,
                        end = WizardSpace.md - TopBarIconOverhang,
                        top = WizardSpace.lg,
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
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = if (onBack == null) TopBarIconOverhang else 0.dp),
                )
                HelpIconButton(content = LoginHelp)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = WizardSpace.md, vertical = WizardSpace.lg),
            ) {
                WizardTextField(
                    value = email,
                    onValueChange = {
                        email = it
                        if (validation?.field == LoginField.Email) validation = null
                    },
                    placeholder = "邮箱",
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                    onImeAction = { passwordFocus.requestFocus() },
                    enabled = !busy,
                    isError = validation?.field == LoginField.Email,
                    modifier = Modifier
                        .focusRequester(emailFocus)
                        .semantics { contentType = ContentType.EmailAddress },
                )
                Spacer(modifier = Modifier.height(WizardSpace.sm))
                WizardTextField(
                    value = password,
                    onValueChange = {
                        password = it
                        if (validation?.field == LoginField.Password) validation = null
                    },
                    placeholder = "密码",
                    keyboardType = KeyboardType.Password,
                    visualTransformation = if (passwordVisible) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                    imeAction = ImeAction.Done,
                    onImeAction = {
                        if (LoginFormPolicy.canSubmitByIme(email, password, busy)) submit()
                    },
                    enabled = !busy,
                    isError = validation?.field == LoginField.Password,
                    modifier = Modifier
                        .focusRequester(passwordFocus)
                        .semantics { contentType = ContentType.Password },
                    trailing = {
                        Box(
                            modifier = Modifier
                                .size(width = 40.dp, height = 48.dp)
                                .clip(WizardShape.pill)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                    enabled = !busy,
                                    onClick = { passwordVisible = !passwordVisible },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (passwordVisible) WizardIcons.eyeOff else WizardIcons.eye,
                                contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                                tint = t.textTertiary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    },
                )
                Spacer(modifier = Modifier.height(WizardSpace.xs))
                WizardCheckbox(
                    checked = rememberMe,
                    onCheckedChange = { rememberMe = it },
                    label = "记住账号，下次自动登录",
                )

                val errorMessage = validation?.message ?: serverError
                errorMessage?.let { message ->
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardErrorBanner(text = message)
                }

                Spacer(modifier = Modifier.height(WizardSpace.lg))

                WizardButton(
                    text = if (busy) "正在登录…" else "登录",
                    onClick = submit,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = LoginFormPolicy.canSubmit(email, password, busy),
                    loading = busy,
                )
                if (busy) {
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
                    ) {
                        Text(
                            text = "正在验证账号并同步订阅，首次登录可能需要几秒",
                            style = WizardType.captionLarge,
                            color = t.textSecondary,
                        )
                    }
                }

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
