package com.wizard.wmb

import android.app.Application
import android.content.res.Resources
import com.wizard.wmb.idroid.IdroidProcess
import com.wizard.wmb.data.AccountRepository
import com.wizard.wmb.data.AiProviderRepository
import com.wizard.wmb.data.AppUpdateRepository
import com.wizard.wmb.data.ConversationRepository
import com.wizard.wmb.data.KernelRepository
import com.wizard.wmb.data.NodeRepository
import com.wizard.wmb.data.Repository
import com.wizard.wmb.data.RoutingRepository
import com.wizard.wmb.data.WorkspaceRepository
import com.wizard.wmb.log.CrashHandler
import com.wizard.wmb.log.Diagnostics
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.net.PersistentCookieJar
import com.wizard.wmb.net.PortalClient
import com.wizard.wmb.net.SecretStore
import com.wizard.wmb.vpn.ArchiveAnchorRepository
import com.wizard.wmb.vpn.CoreApi
import com.wizard.wmb.vpn.CoreManager
import com.wizard.wmb.vpn.DownloadMirrors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class WizardApp : Application() {

    lateinit var container: AppContainer
        private set

    override fun getResources(): Resources {
        val base = super.getResources()
        return if (IdroidProcess.isIdroidProcess(this)) {
            IdroidProcess.wrapResources(this, base)
        } else {
            base
        }
    }

    override fun onCreate() {
        super.onCreate()
        // 内置 iDroid 的 Activity / Service / Provider 全部运行在 :idroid / :idroid_watch 进程。
        // 这些进程只初始化 Apple 实验环境：绝不创建 AppContainer、不自动启动 QEMU/Linux 虚拟机、
        // 不初始化 VPN/ADB/对话数据库，避免与 MagicBox 主进程的虚拟机进程树发生任何耦合。
        if (IdroidProcess.isIdroidProcess(this)) {
            IdroidProcess.onCreate(this)
            return
        }
        // 日志与崩溃捕获要在任何业务初始化之前就位
        WizardLogger.init(this)
        // 公式渲染依赖的应用上下文；ContentProvider 也会初始化一次，这里再兜底一次
        runCatching { ru.noties.jlatexmath.JLatexMathAndroid.init(this) }
        CrashHandler.install(this)
        DownloadMirrors.init(this)
        WizardLogger.i("App", "应用启动，版本 ${packageManager.getPackageInfo(packageName, 0).versionName}")
        container = AppContainer(this)
        // 应用进程启动后自动拉起 QEMU 虚拟机：系统镜像已安装时后台开机并初始化内置记忆库；
        // 未安装时只刷新状态，等待用户在「Linux 环境」页点击下载。
        runCatching { container.repository.linuxRuntime.onAppStarted() }
        // 设备控制已开启且配对过时，后台沿用已保存密钥自动发现并重连无线调试，不弹配对码、
        // 不要求用户每次重启应用都重新配对。
        runCatching { container.repository.adbDeviceManager.onAppStarted() }
        // 回到前台时刷新后台任务保活状态（QEMU 单一引擎下该入口为兼容保留的空操作）
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: android.app.Activity) {
                runCatching { container.repository.linuxRuntime.syncBackgroundKeepAlive() }
                runCatching { container.repository.chatOverlayController.onActivityStarted() }
            }
            override fun onActivityCreated(activity: android.app.Activity, savedInstanceState: android.os.Bundle?) {}
            override fun onActivityResumed(activity: android.app.Activity) {
                // 从系统「显示在其他应用上层」权限页返回时 onActivityStarted 不会再次触发，必须在这里刷新权限
                runCatching { container.repository.chatOverlayController.onActivityResumed() }
            }
            override fun onActivityPaused(activity: android.app.Activity) {}
            override fun onActivityStopped(activity: android.app.Activity) {
                runCatching { container.repository.chatOverlayController.onActivityStopped() }
            }
            override fun onActivitySaveInstanceState(activity: android.app.Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: android.app.Activity) {}
        })
        // 站点有访问校验，启动时就把挑战请求发出去，让等待和界面展示重叠
        val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        background.launch {
            runCatching { container.portal.warmUp() }
        }
        // 归档锚点与日常清单解耦：启动时后台刷新（24 小时 TTL），失败不阻塞启动与连接
        background.launch {
            ArchiveAnchorRepository.refreshIfStale(this@WizardApp)
        }
    }
}

/**
 * 手写依赖容器：组件数量少，不引入注入框架。
 *
 * 按域装配：自包含域（内核/应用更新/分流）与核心域（账号/节点）各自独立，
 * Repository 只做 facade 转发；UI 反馈三态注入各域，保证同一引用。
 */
class AppContainer(context: android.content.Context) {

    val secretStore = SecretStore(context)
    private val cookieJar = PersistentCookieJar(secretStore)
    val portal = PortalClient(cookieJar, secretStore)
    val coreApi = CoreApi(CoreManager.secret(secretStore))

    init {
        Diagnostics.init(context)
    }

    /** UI 共享反馈三态：notice/lastError/busy，注入各域与 facade 同一引用 */
    private val notice = MutableStateFlow<String?>(null)
    private val lastError = MutableStateFlow<String?>(null)
    private val busy = MutableStateFlow(false)

    // 自包含域
    val kernelRepository = KernelRepository(context)
    val routingRepository = RoutingRepository(context)
    val appUpdateRepository = AppUpdateRepository(context, notice)
    val workspaceRepository = WorkspaceRepository(secretStore)
    val conversationRepository = ConversationRepository(context, secretStore, workspaceRepository)
    val aiProviderRepository = AiProviderRepository(secretStore)

    // 核心域
    val nodeRepository = NodeRepository(context, secretStore, portal, coreApi, notice, lastError, busy)
    val accountRepository = AccountRepository(
        context = context,
        portal = portal,
        store = secretStore,
        notice = notice,
        lastError = lastError,
        busy = busy,
        nodes = nodeRepository,
        appUpdate = appUpdateRepository,
    )

    val repository = Repository(
        appContext = context,
        notice = notice,
        lastError = lastError,
        busy = busy,
        account = accountRepository,
        node = nodeRepository,
        kernel = kernelRepository,
        appUpdater = appUpdateRepository,
        routing = routingRepository,
        conversation = conversationRepository,
        workspace = workspaceRepository,
        aiProvider = aiProviderRepository,
        coreApi = coreApi,
    )
}
