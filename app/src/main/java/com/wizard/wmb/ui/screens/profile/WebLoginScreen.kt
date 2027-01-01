package com.wizard.wmb.ui.screens.profile

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Build
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.wizard.wmb.data.WebAccountCookieBridge
import com.wizard.wmb.core.web.WebAccountSites
import com.wizard.wmb.core.web.WebAccountState
import com.wizard.wmb.core.web.WebLoginOutcome
import com.wizard.wmb.core.web.WebLoginReason
import com.wizard.wmb.data.Repository
import com.wizard.wmb.ui.components.HelpContent
import com.wizard.wmb.ui.components.HelpSection
import com.wizard.wmb.ui.components.ScreenPadding
import com.wizard.wmb.ui.components.SectionTitle
import com.wizard.wmb.ui.components.WizardButton
import com.wizard.wmb.ui.components.WizardButtonStyle
import com.wizard.wmb.ui.components.WizardCard
import com.wizard.wmb.ui.components.WizardTopBar
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.theme.LocalTokens
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.dangerColor
import com.wizard.wmb.ui.theme.successColor
import com.wizard.wmb.ui.theme.warningColor
import kotlinx.coroutines.launch

/**
 * 网页账号：多站点登录中心的首期入口页。
 *
 * 只展示站点、登录状态与操作（登录 / 验证登录态 / 退出登录）；Cookie 与账号身份永不在此页面明文展示。
 */
@Composable
internal fun WebAccountsScreen(repo: Repository, onBack: () -> Unit) {
    val t = LocalTokens.current
    val states by repo.webAccountStates.collectAsState()
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    ProfileSubPage(title = "网页账号", onBack = onBack, help = WebAccountsHelp) {
        SectionTitle(text = "站点账号")
        Spacer(modifier = Modifier.height(WizardSpace.xs))
        WizardCard(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(WizardSpace.md)) {
                for (site in WebAccountSites.ALL) {
                    val state = states[site.id] ?: WebAccountState.LoggedOut
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = WizardIcons.globe,
                            contentDescription = null,
                            tint = t.textSecondary,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(modifier = Modifier.width(WizardSpace.sm))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(site.displayName + " 网页账号", style = WizardType.body, color = t.textPrimary)
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = accountStatusLine(state),
                                style = WizardType.footnote,
                                color = when (state) {
                                    is WebAccountState.LoggedIn -> t.successColor
                                    is WebAccountState.Expired -> t.warningColor
                                    WebAccountState.LoggedOut -> t.textTertiary
                                },
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "用于需要 GitHub 登录态的站点网页访问与后续工具扩展",
                                style = WizardType.caption,
                                color = t.textTertiary,
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.md))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm),
                    ) {
                        when (state) {
                            is WebAccountState.LoggedIn -> {
                                WizardButton(
                                    text = "验证登录态",
                                    onClick = {
                                        if (busy) return@WizardButton
                                        busy = true
                                        scope.launch {
                                            val result = repo.verifyWebAccount(site.id)
                                            busy = false
                                            repo.postNotice(
                                                when (result) {
                                                    is WebLoginOutcome.Success -> site.displayName + " 登录态有效：@" + result.identity.login
                                                    is WebLoginOutcome.Failure -> result.message
                                                },
                                            )
                                        }
                                    },
                                    style = WizardButtonStyle.Secondary,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                )
                                WizardButton(
                                    text = "退出登录",
                                    onClick = {
                                        if (busy) return@WizardButton
                                        busy = true
                                        scope.launch {
                                            repo.logoutWebAccount(site.id)
                                            busy = false
                                            repo.postNotice("已退出 " + site.displayName + " 并清除该站点 Cookie")
                                        }
                                    },
                                    style = WizardButtonStyle.Outline,
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            is WebAccountState.Expired -> WizardButton(
                                text = "重新登录 " + site.displayName,
                                onClick = { repo.requestWebLogin(site.id) },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            )
                            WebAccountState.LoggedOut -> WizardButton(
                                text = "登录 " + site.displayName,
                                onClick = { repo.requestWebLogin(site.id) },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(WizardSpace.md))
        Text(
            text = "登录态用于需要 Cookie 会话的工具。Cookie 经系统密钥加密后只保存在本机应用私有位置，" +
                "不会写入日志，也不会进入模型上下文或工具输出；容器工具通过权限为 0600 的私有 Cookie 文件复用会话。",
            style = WizardType.footnote,
            color = t.textTertiary,
        )
    }
}

private fun accountStatusLine(state: WebAccountState): String = when (state) {
    is WebAccountState.LoggedIn -> "已登录：@" + state.identity.login
    is WebAccountState.Expired -> "会话已失效" + if (state.identity != null) "（上次账号：@" + state.identity.login + "）" else ""
    WebAccountState.LoggedOut -> "未登录"
}

private val WebAccountsHelp = HelpContent(
    title = "网页账号",
    sections = listOf(
        HelpSection(
            heading = "用途",
            body = "为需要登录态才能访问的站点提供 Cookie 会话；网页搜索本身使用公开免密钥通道，不要求登录。",
        ),
        HelpSection(
            heading = "安全",
            body = "登录在应用内 WebView 完成，只允许 HTTPS 且主框架导航限制在站点白名单域名内；登录后校验账号并显示登录名。" +
                "Cookie 加密保存在应用私有存储，不写日志、不进模型上下文与工具输出；退出登录会同时清除加密存储与 WebView Cookie。",
        ),
    ),
)

/**
 * 站点 WebView 登录页（全屏覆盖层）。
 *
 * 打开 https://github.com/login，只允许 HTTPS 且主框架导航锁定在白名单域名；
 * 登录完成后 flush CookieManager，提取含 HttpOnly 的会话 Cookie 并请求站点身份页验证账号；
 * 验证成功显示账号并允许返回对话，卡片会据此切换为「已登录，继续搜索」。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WebLoginScreen(repo: Repository, siteId: String, onClose: () -> Unit) {
    val site = remember(siteId) { WebAccountSites.byId(siteId) }
    if (site == null) {
        LaunchedEffect(siteId) { onClose() }
        return
    }
    val t = LocalTokens.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val states by repo.webAccountStates.collectAsState()
    val state = states[site.id] ?: WebAccountState.LoggedOut
    val loggedIn = state as? WebAccountState.LoggedIn
    var webViewHolder by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableFloatStateOf(0.05f) }
    var notice by remember { mutableStateOf("正在打开 " + site.displayName + " 登录页…") }
    var error by remember { mutableStateOf<String?>(null) }
    var blocked by remember { mutableStateOf<String?>(null) }
    var verifying by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var manualCookie by remember { mutableStateOf("") }
    var autoSubmitted by remember { mutableStateOf(false) }

    fun submitCookie(header: String) {
        if (verifying) return
        verifying = true
        error = null
        notice = "正在验证 " + site.displayName + " 登录状态…"
        scope.launch {
            when (val result = repo.completeWebLogin(site.id, header)) {
                is WebLoginOutcome.Success -> {
                    notice = "已登录 " + site.displayName + "：@" + result.identity.login
                    manual = false
                    manualCookie = ""
                }
                is WebLoginOutcome.Failure -> {
                    error = result.message
                    notice = "未完成登录验证"
                    if (result.reason == WebLoginReason.SessionCookieMissing) manual = true
                }
            }
            verifying = false
        }
    }

    fun captureFromWebView() {
        if (verifying || loggedIn != null) return
        val captured = WebAccountCookieBridge.extract(site)
        if (captured.header.isBlank()) {
            notice = "尚未读取到 Cookie，请先在页面里完成登录"
            return
        }
        submitCookie(captured.header)
    }

    BackHandler {
        val view = webViewHolder
        if (view != null && view.canGoBack()) view.goBack() else onClose()
    }

    DisposableEffect(site.id) {
        onDispose {
            val view = webViewHolder
            webViewHolder = null
            if (view != null) {
                runCatching {
                    (view.parent as? ViewGroup)?.removeView(view)
                    view.stopLoading()
                    view.destroy()
                }
            }
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = t.bgBase) {
        Column(modifier = Modifier.fillMaxSize()) {
            WizardTopBar(
                title = "登录 " + site.displayName,
                subtitle = when {
                    loggedIn != null -> "已登录 @" + loggedIn.identity.login
                    else -> "仅允许 " + site.allowedHosts.joinToString("、") + " 白名单域名的 HTTPS 页面"
                },
                onBack = onClose,
            )
            if (loggedIn != null) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = ScreenPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Spacer(modifier = Modifier.height(WizardSpace.xl))
                    WizardCard(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(WizardSpace.lg)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = WizardIcons.check,
                                    contentDescription = null,
                                    tint = t.successColor,
                                    modifier = Modifier.size(22.dp),
                                )
                                Spacer(modifier = Modifier.width(WizardSpace.sm))
                                Column {
                                    Text("已登录 " + site.displayName, style = WizardType.title, color = t.textPrimary)
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text("账号：@" + loggedIn.identity.login, style = WizardType.body, color = t.textSecondary)
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        "Cookie 已加密保存在应用私有位置，只用于该站点的工具会话。现在可以返回继续搜索。",
                                        style = WizardType.caption,
                                        color = t.textTertiary,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.lg))
                    WizardButton(text = "完成", onClick = onClose, modifier = Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    WizardButton(
                        text = "退出登录并清除 Cookie",
                        onClick = {
                            if (verifying) return@WizardButton
                            verifying = true
                            scope.launch {
                                repo.logoutWebAccount(site.id)
                                verifying = false
                                autoSubmitted = false
                                notice = "已退出 " + site.displayName + " 并清除 Cookie"
                            }
                        },
                        style = WizardButtonStyle.Outline,
                        enabled = !verifying,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .background(androidx.compose.ui.graphics.Color.White),
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { ctx ->
                            WebView(ctx).apply {
                                settings.javaScriptEnabled = true
                                settings.domStorageEnabled = true
                                settings.userAgentString = site.userAgent
                                settings.allowFileAccess = false
                                settings.allowContentAccess = false
                                settings.javaScriptCanOpenWindowsAutomatically = false
                                settings.setSupportMultipleWindows(false)
                                settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    settings.safeBrowsingEnabled = true
                                }
                                setBackgroundColor(android.graphics.Color.WHITE)
                                webChromeClient = object : WebChromeClient() {
                                    override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                        progress = (newProgress.coerceIn(0, 100)) / 100f
                                    }
                                }
                                webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                                        // 只限制主框架导航：仅 HTTPS 且域名在白名单内，其它一律拦截
                                        if (!request.isForMainFrame) return false
                                        val target = request.url?.toString().orEmpty()
                                        if (target == "about:blank" || site.isAllowedNavigationUrl(target)) return false
                                        blocked = "已拦截离开 " + site.displayName + " 白名单域名的跳转"
                                        return true
                                    }

                                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                                        blocked = null
                                        val current = url.orEmpty()
                                        if (current.isNotEmpty() && current != "about:blank" && !site.isAllowedNavigationUrl(current)) {
                                            // 兜底：漏网的非白名单主框架地址立即停止并回到登录页
                                            runCatching { view?.stopLoading() }
                                            blocked = "已拦截非白名单地址，已返回登录页"
                                            runCatching { view?.loadUrl(site.loginUrl) }
                                        }
                                    }

                                    override fun onPageFinished(view: WebView?, url: String?) {
                                        val current = url.orEmpty()
                                        if (!site.isAllowedNavigationUrl(current)) return
                                        progress = 1f
                                        notice = if (verifying) notice else "请在页面内完成 " + site.displayName + " 登录"
                                        // 只认页面里的登录用户标记；登录页本身没有该标记，不会误触发
                                        view?.evaluateJavascript(
                                            "(function(){var m=document.querySelector('meta[name=\"user-login\"]');return m&&m.content?m.content:'';})()",
                                        ) { raw ->
                                            val login = raw?.trim('"')?.trim().orEmpty()
                                            if (login.isNotEmpty() && !autoSubmitted && !verifying) {
                                                autoSubmitted = true
                                                captureFromWebView()
                                            }
                                        }
                                    }
                                }
                                val cookieManager = CookieManager.getInstance()
                                cookieManager.setAcceptCookie(true)
                                cookieManager.setAcceptThirdPartyCookies(this, false)
                                webViewHolder = this
                                loadUrl(site.loginUrl)
                            }
                        },
                    )
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ScreenPadding)
                        .padding(top = WizardSpace.sm, bottom = WizardSpace.md),
                ) {
                    if (progress < 1f) {
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.xs))
                    Text(notice, style = WizardType.footnote, color = t.textSecondary)
                    error?.let { message ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(message, style = WizardType.footnote, color = t.dangerColor)
                    }
                    blocked?.let { message ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(message, style = WizardType.caption, color = t.warningColor)
                    }
                    Spacer(modifier = Modifier.height(WizardSpace.sm))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(WizardSpace.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        WizardButton(
                            text = if (verifying) "正在验证…" else "我已登录，验证",
                            onClick = { captureFromWebView() },
                            enabled = !verifying,
                            modifier = Modifier.weight(1f),
                        )
                        WizardButton(
                            text = if (manual) "收起手动" else "手动粘贴",
                            onClick = { manual = !manual },
                            style = WizardButtonStyle.Outline,
                            enabled = !verifying,
                        )
                    }
                    if (manual) {
                        Spacer(modifier = Modifier.height(WizardSpace.sm))
                        OutlinedTextField(
                            value = manualCookie,
                            onValueChange = { manualCookie = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text("Cookie 请求头（仅本地校验，不写日志）") },
                            maxLines = 4,
                            enabled = !verifying,
                        )
                        Spacer(modifier = Modifier.height(WizardSpace.xs))
                        WizardButton(
                            text = "提交 Cookie 并验证",
                            onClick = { submitCookie(manualCookie) },
                            enabled = !verifying && manualCookie.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
}