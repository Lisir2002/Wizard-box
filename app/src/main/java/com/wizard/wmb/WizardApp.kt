package com.wizard.wmb

import android.app.Application
import android.content.Context
import android.content.res.Resources
import android.os.Build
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
import com.wizard.wmb.log.LogLevel
import com.wizard.wmb.apple.IDroidBridge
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
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy

class WizardApp : Application() {

    lateinit var container: AppContainer
        private set

    private var processNameValue: String = ""
    private var appleProcess: Boolean = false
    private var appleRuntimeReady: Boolean = false
    private var wrapResourcesMethod: Method? = null
    private var wrapFailureLogged: Boolean = false

    /**
     * 通过 /proc/self/cmdline 识别进程，避免主进程为了判断进程名而加载内置 iDroid 的类。
     * 读取失败时再回退到 API 28+ 的 Application.getProcessName。
     */
    private fun resolveProcessName(): String {
        runCatching {
            File("/proc/self/cmdline").readText().substringBefore('\u0000').trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { Application.getProcessName() }.getOrNull()
                ?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return packageName
    }

    private fun isAppleProcessName(name: String): Boolean =
        name.endsWith(":idroid") || name.endsWith(":idroid_watch")

    private fun logPrefixFor(name: String): String = when {
        name.endsWith(":idroid_watch") -> "apple-watch"
        name.endsWith(":idroid") -> "apple"
        else -> "app"
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // 日志与崩溃捕获必须在任何业务/模块初始化之前就位；:idroid 与 :idroid_watch 同样落盘，
        // 并写入独立前缀文件，日志页统一合并展示，崩溃快照也带进程名与最近的模块日志。
        processNameValue = resolveProcessName()
        appleProcess = isAppleProcessName(processNameValue)
        val prefix = logPrefixFor(processNameValue)
        WizardLogger.init(this, prefix)
        CrashHandler.install(this)
        WizardLogger.i("App", "进程附加 process=$processNameValue log=$prefix")
        if (appleProcess) {
            runCatching { installAppleLogBridge() }
                .onFailure { WizardLogger.w("AppleEnv", "iDroid 日志桥接安装失败", it) }
            runCatching { IDroidBridge.traceStartup(this, "idroid-attach") }
        }
    }

    /**
     * 只有 :idroid / :idroid_watch 进程才通过反射访问 iDroid 类；主进程代码路径中不出现任何
     * com.wizard.wmb.idroid 类的直接引用，避免主进程启动时触发该模块的类校验与隐藏 API 依赖加载。
     */
    private fun installAppleLogBridge() {
        val host = Class.forName("com.wizard.wmb.idroid.IdroidLog\$Host")
        val proxy = Proxy.newProxyInstance(
            host.classLoader,
            arrayOf(host),
            InvocationHandler { _, method, args ->
                if (method.name == "log") {
                    val level = when (args?.getOrNull(0) as? String) {
                        "DEBUG" -> LogLevel.DEBUG
                        "WARN" -> LogLevel.WARN
                        "ERROR" -> LogLevel.ERROR
                        "FATAL" -> LogLevel.FATAL
                        else -> LogLevel.INFO
                    }
                    val tag = args?.getOrNull(1) as? String ?: "AppleEnv"
                    val message = args?.getOrNull(2) as? String ?: ""
                    val throwable = args?.getOrNull(3) as? Throwable
                    WizardLogger.log(level, tag, message, throwable)
                }
                null
            },
        )
        Class.forName("com.wizard.wmb.idroid.IdroidLog").getMethod("install", host).invoke(null, proxy)
    }

    override fun getResources(): Resources {
        val base = super.getResources()
        if (!appleProcess || !appleRuntimeReady) return base
        return runCatching {
            val method = wrapResourcesMethod ?: Class.forName("com.wizard.wmb.idroid.IdroidProcess")
                .getMethod("wrapResources", Application::class.java, Resources::class.java)
                .also { wrapResourcesMethod = it }
            method.invoke(null, this, base) as? Resources ?: base
        }.getOrElse { error ->
            if (!wrapFailureLogged) {
                wrapFailureLogged = true
                WizardLogger.w("AppleEnv", "包装 iDroid 语言资源失败，回退系统资源", error)
            }
            base
        }
    }

    override fun onCreate() {
        super.onCreate()
        WizardLogger.i("App", "Application onCreate process=$processNameValue")
        // 内置 iDroid 的 Activity / Service / Provider 全部运行在 :idroid / :idroid_watch 进程。
        // 这些进程只初始化 Apple 实验环境：绝不创建 AppContainer、不自动启动 QEMU/Linux 虚拟机、
        // 不初始化 VPN/ADB/对话数据库，避免与 MagicBox 主进程的虚拟机进程树发生任何耦合。
        if (appleProcess) {
            runCatching { IDroidBridge.traceStartup(this, "idroid-onCreate-begin") }
            try {
                val cls = Class.forName("com.wizard.wmb.idroid.IdroidProcess")
                cls.getMethod("onCreate", Application::class.java).invoke(null, this)
                appleRuntimeReady = true
                WizardLogger.i("AppleEnv", "Apple 环境进程初始化完成 process=$processNameValue")
                runCatching { IDroidBridge.traceStartup(this, "idroid-onCreate-ok") }
            } catch (error: Throwable) {
                runCatching { IDroidBridge.traceStartup(this, "idroid-onCreate-fail: ${error.javaClass.name}: ${error.message}") }
                WizardLogger.f("AppleEnv", "Apple 环境进程初始化失败", error)
                throw RuntimeException("Apple 环境进程初始化失败", error)
            }
            return
        }
        // 公式渲染依赖的应用上下文；ContentProvider 也会初始化一次，这里再兜底一次
        runCatching { ru.noties.jlatexmath.JLatexMathAndroid.init(this) }
        DownloadMirrors.init(this)
        runCatching {
            WizardLogger.i("App", "应用启动，版本 ${packageManager.getPackageInfo(packageName, 0).versionName}")
        }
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
