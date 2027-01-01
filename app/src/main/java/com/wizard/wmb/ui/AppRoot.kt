package com.wizard.wmb.ui

import android.annotation.SuppressLint
import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import com.wizard.wmb.R
import com.wizard.wmb.core.model.AuthState
import com.wizard.wmb.data.Repository
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.system.AppPermissions
import com.wizard.wmb.system.PermissionItem
import com.wizard.wmb.ui.components.BarChrome
import com.wizard.wmb.ui.components.GlassBarCanvas
import com.wizard.wmb.ui.components.GlassBarScrim
import com.wizard.wmb.ui.components.GlassBarItem
import com.wizard.wmb.ui.components.GlassBottomBar
import com.wizard.wmb.ui.components.glassActionBarReserve
import com.wizard.wmb.ui.components.LocalBarChrome
import com.wizard.wmb.ui.components.LocalBarReserve
import com.wizard.wmb.ui.components.PermissionDialog
import com.wizard.wmb.ui.components.WizardNotice
import com.wizard.wmb.ui.components.rememberPermissionRequester
import com.wizard.wmb.ui.components.rememberGlassBarTokens
import com.wizard.wmb.ui.fonts.FontCatalog
import com.wizard.wmb.ui.icons.WizardIcons
import com.wizard.wmb.ui.screens.AppRoutingScreen
import com.wizard.wmb.ui.screens.ConversationsScreen
import com.wizard.wmb.ui.screens.HomeScreen
import com.wizard.wmb.ui.screens.IDroidScreen
import com.wizard.wmb.ui.screens.LoginScreen
import com.wizard.wmb.ui.screens.NodesScreen
import com.wizard.wmb.ui.screens.LabScreen
import com.wizard.wmb.ui.screens.ProfileScreen
import com.wizard.wmb.ui.screens.profile.AccountScreen
import com.wizard.wmb.ui.screens.profile.ChatSettingsScreen
import com.wizard.wmb.ui.screens.profile.WebLoginScreen
import com.wizard.wmb.ui.screens.profile.VpnSettingsScreen
import com.wizard.wmb.ui.screens.SplashScreen
import com.wizard.wmb.ui.screens.SubscriptionScreen
import com.wizard.wmb.ui.theme.Appearance
import com.wizard.wmb.ui.theme.LocalAppFont
import com.wizard.wmb.ui.theme.LocalFontScale
import com.wizard.wmb.ui.theme.LocalTokens
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import com.wizard.wmb.ui.theme.WizardSpace
import com.wizard.wmb.ui.theme.WizardType
import com.wizard.wmb.ui.theme.rememberAppearance
import com.wizard.wmb.ui.theme.resolveTokens
import androidx.compose.runtime.CompositionLocalProvider
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.delay

/** 底部导航四栏 */
enum class MainTab(val label: String, val icon: ImageVector) {
    Home("VPN", WizardIcons.home),
    Lab("实验室", WizardIcons.cube),
    Chat("对话", WizardIcons.chat),
    Settings("设置", WizardIcons.settings),
}

@Composable
fun AppRoot(
    repo: Repository,
    appleLabRequest: Int = 0,
    onAppleLabHandled: () -> Unit = {},
) {
    val auth by repo.auth.collectAsState()
    val webLoginSite by repo.webLoginRequest.collectAsState()
    val (appearance, setAppearance) = rememberAppearance()
    val tokens = appearance.resolveTokens()
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = !tokens.isDark
    }

    // 字体目录先读本地缓存；在线清单刷新放到启动动画结束之后，避免和动画抢资源
    val appContext = LocalContext.current
    var splashDone by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        FontCatalog.loadCache(appContext)
    }
    LaunchedEffect(splashDone) {
        if (splashDone) {
            FontCatalog.refresh(appContext)
            // 线路选择、会话校验与数据同步都在进入主界面后后台进行，不阻塞启动
            repo.bootstrap()
        }
    }

    val barTokens = rememberGlassBarTokens()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // 滚动容器末尾留白：胶囊高度 + 与导航栏的间距 + 导航栏高度 + 一点呼吸
    val barReserve = glassActionBarReserve(barTokens, navBottom)
    // 屏蔽系统字体大小对 sp 的二次放大：界面尺寸按 dp 固定，
    // 字号只由应用内的字号设置决定，两处叠加会把固定高度的组件挤爆
    val baseDensity = LocalDensity.current
    // 游客模式下点登录入口时临时盖一层登录页，返回即回到主界面
    var loginOverlay by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(auth) {
        if (auth is AuthState.LoggedIn) loginOverlay = false
    }
    CompositionLocalProvider(
        LocalDensity provides Density(density = baseDensity.density, fontScale = 1f),
        LocalTokens provides tokens,
        LocalTextSelectionColors provides TextSelectionColors(
            handleColor = tokens.selection.handle,
            backgroundColor = tokens.selection.highlight,
        ),
        LocalAppFont provides appearance.fontId,
        LocalFontScale provides appearance.scale,
        LocalBarReserve provides barReserve,
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when (auth) {
                AuthState.LoggedIn -> MainScaffold(
                    repo = repo,
                    appearance = appearance,
                    onAppearance = setAppearance,
                    ready = splashDone,
                    appleLabRequest = appleLabRequest,
                    onAppleLabHandled = onAppleLabHandled,
                )
                // 首次启动、未登录、会话失效与退出登录都进入本地模式，不再出现强制登录页
                AuthState.Guest, AuthState.LoggedOut, AuthState.Checking -> {
                    if (loginOverlay) {
                        LoginScreen(repo = repo, onBack = { loginOverlay = false })
                    } else {
                        MainScaffold(
                            repo = repo,
                            appearance = appearance,
                            onAppearance = setAppearance,
                            isGuest = true,
                            onLogin = { loginOverlay = true },
                            ready = splashDone,
                            appleLabRequest = appleLabRequest,
                            onAppleLabHandled = onAppleLabHandled,
                        )
                    }
                }
            }
            // 网页账号登录页：设置页与对话登录卡片都通过 repo.requestWebLogin 打开此全屏覆盖层
            webLoginSite?.let { siteId ->
                WebLoginScreen(repo = repo, siteId = siteId, onClose = { repo.dismissWebLogin() })
            }
            if (!splashDone) {
                SplashScreen(
                    onFinished = { splashDone = true },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@SuppressLint("UnusedMaterial3ScaffoldPaddingParameter")
@Composable
private fun MainScaffold(
    repo: Repository,
    appearance: Appearance,
    onAppearance: (Appearance) -> Unit,
    isGuest: Boolean = false,
    onLogin: (() -> Unit)? = null,
    ready: Boolean = true,
    appleLabRequest: Int = 0,
    onAppleLabHandled: () -> Unit = {},
) {
    var tab by rememberSaveable { mutableStateOf(MainTab.Home) }
    var nodesOpen by rememberSaveable { mutableStateOf(false) }
    var accountOpen by rememberSaveable { mutableStateOf(false) }
    var vpnSettingsOpen by rememberSaveable { mutableStateOf(false) }
    var chatSettingsOpen by rememberSaveable { mutableStateOf(false) }
    var routingOpen by rememberSaveable { mutableStateOf(false) }
    var usageOpen by rememberSaveable { mutableStateOf(false) }
    var idroidOpen by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(appleLabRequest) {
        if (appleLabRequest > 0) {
            // 关机/停止 Apple 环境后统一回到 Apple 实验室，并关闭其他覆盖页。
            nodesOpen = false
            accountOpen = false
            routingOpen = false
            usageOpen = false
            vpnSettingsOpen = false
            chatSettingsOpen = false
            idroidOpen = true
            onAppleLabHandled()
        }
    }
    val notice by repo.notice.collectAsState()
    val context = LocalContext.current
    val hazeState = rememberHazeState()
    val tabs = MainTab.entries
    val barItems = remember(tabs) { tabs.map { GlassBarItem(title = it.label, icon = it.icon) } }
    var pendingPermission by remember { mutableStateOf<PermissionItem?>(null) }
    val permissionRequester = rememberPermissionRequester {
        // 从系统权限页回来后刷新日志目录缓存与界面状态
        WizardLogger.currentStore()?.refreshDir()
    }

    LaunchedEffect(ready) {
        if (!ready) return@LaunchedEffect
        // 通知权限只在首次启动提示一次，之后可在权限管理里主动开启，不反复打扰
        AppPermissions.launchPrompt(context)?.let { item ->
            pendingPermission = item
            AppPermissions.markPrompted(context, item.id)
        }
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(2600)
            repo.clearNotice()
        }
    }

    BackHandler(enabled = nodesOpen || accountOpen || routingOpen || usageOpen || vpnSettingsOpen || chatSettingsOpen || idroidOpen) {
        when {
            idroidOpen -> idroidOpen = false
            usageOpen -> usageOpen = false
            routingOpen -> routingOpen = false
            accountOpen -> accountOpen = false
            nodesOpen -> nodesOpen = false
            vpnSettingsOpen -> vpnSettingsOpen = false
            chatSettingsOpen -> chatSettingsOpen = false
        }
    }

    val tokens = LocalTokens.current
    val barTokens = rememberGlassBarTokens()
    val navBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val barChrome = remember { BarChrome() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.bgBase),
    ) {
        // 底栏显隐是根级共享状态：覆盖页（如全部节点、模块设置）不在底栏分支里，
        // 也必须能安全读取并释放，否则会在覆盖页打开时直接崩溃。
        CompositionLocalProvider(LocalBarChrome provides barChrome) {
            if (idroidOpen) {
                IDroidScreen(
                    onBack = { idroidOpen = false },
                    onAppleForeground = { repo.linuxRuntime.onAppleEnvironmentForeground() },
                    onAppleLeft = { repo.linuxRuntime.onAppleEnvironmentLeft() },
                )
            } else if (usageOpen) {
                SubscriptionScreen(repo = repo, onBack = { usageOpen = false })
            } else if (routingOpen) {
                AppRoutingScreen(repo = repo, onBack = { routingOpen = false })
            } else if (accountOpen) {
                AccountScreen(
                    repo = repo,
                    onBack = { accountOpen = false },
                    isGuest = isGuest,
                    onLogin = { onLogin?.invoke() },
                )
            } else if (nodesOpen) {
                NodesScreen(
                    repo = repo,
                    onBack = { nodesOpen = false },
                    isGuest = isGuest,
                    onLogin = onLogin,
                )
            } else if (vpnSettingsOpen) {
                VpnSettingsScreen(
                    repo = repo,
                    onBack = { vpnSettingsOpen = false },
                    isGuest = isGuest,
                    onLogin = onLogin,
                )
            } else if (chatSettingsOpen) {
                ChatSettingsScreen(
                    repo = repo,
                    onBack = { chatSettingsOpen = false },
                )
            } else {
                // 系统栏内边距不在这里处理：顶栏让状态栏、底栏让导航栏，各自负责一层
                Scaffold(
                    containerColor = tokens.bgBase,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                ) { _ ->
                    // 内容铺到屏幕底部，底栏背后才有可折射的画面；
                    // 末尾留白交给各页滚动容器按 LocalBarReserve 处理
                    Box(modifier = Modifier.fillMaxSize()) {
                        // 采样层只包页面内容：画布和底栏在这一层外面，
                        // 否则玻璃会把画布的渐变压平，材质看上去只剩一块实色
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .hazeSource(state = hazeState),
                        ) {
                            when (tab) {
                                MainTab.Home -> HomeScreen(
                                    repo = repo,
                                    onOpenAllNodes = { nodesOpen = true },
                                    onOpenAccount = { accountOpen = true },
                                    onOpenSettings = { vpnSettingsOpen = true },
                                    onOpenRouting = { routingOpen = true },
                                    onOpenUsage = { usageOpen = true },
                                    isGuest = isGuest,
                                    onLogin = onLogin,
                                )
                                MainTab.Lab -> LabScreen(
                                    onOpenIDroid = { idroidOpen = true },
                                )
                                MainTab.Chat -> ConversationsScreen(
                                    repo = repo,
                                    onOpenSettings = { chatSettingsOpen = true },
                                )
                                MainTab.Settings -> ProfileScreen(
                                    repo = repo,
                                    appearance = appearance,
                                    onAppearance = onAppearance,
                                    isGuest = isGuest,
                                    onLogin = onLogin,
                                )
                            }

                            // 压暗和内容同属一层：玻璃只采样这一层，
                            // 放在外面它就看不到，胶囊会比两侧亮出一截
                            if (!barChrome.hidden) {
                                GlassBarScrim(tokens = barTokens)
                            }
                        }

                        // 画布只收拾胶囊下方那段，胶囊区域由上面的压暗负责
                        if (!barChrome.hidden) {
                            GlassBarCanvas(tokens = barTokens)
                        }
                    }
                }

                if (!barChrome.hidden) {
                    GlassBottomBar(
                        items = barItems,
                        selectedIndex = tabs.indexOf(tab),
                        onSelect = { tab = tabs[it] },
                        hazeState = hazeState,
                        modifier = Modifier.align(Alignment.BottomCenter),
                    )
                }
            }
        }

        notice?.let { message ->
            WizardNotice(
                text = message,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 96.dp),
            )
        }

        pendingPermission?.let { item ->
            PermissionDialog(
                item = item,
                onConfirm = {
                    pendingPermission = null
                    permissionRequester.request(item)
                },
                onDismiss = { pendingPermission = null },
            )
        }
    }
}
