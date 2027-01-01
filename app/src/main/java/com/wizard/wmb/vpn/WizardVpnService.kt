package com.wizard.wmb.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import com.wizard.wmb.WizardApp
import com.wizard.wmb.core.model.VpnStatus
import com.wizard.wmb.core.model.formatBytes
import com.wizard.wmb.core.model.formatDuration
import com.wizard.wmb.core.model.formatSpeed
import com.wizard.wmb.core.tunnel.TunnelStateHolder
import com.github.kr328.clash.core.bridge.TunInterface
import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.WebSocket

/**
 * 隧道服务。
 *
 * 路由与地址由 VpnService 建立，描述符交给内核接管；
 * 本应用自身始终排除在隧道之外，避免控制接口/节点出站连接绕回虚拟网卡形成回环。
 * 连接期间以常驻通知驻留前台，避免系统后台管控回收隧道。
 */
class WizardVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 真实节点会话：连接自动选点、热切换成功、自检恢复成功统一经这里
     * 同步 lastConnectedNode、偏好 markSelected 与 TunnelStateHolder 状态。
     */
    private val nodeSession by lazy {
        VpnNodeSession(
            markSelected = { (applicationContext as WizardApp).container.nodeRepository.markSelected(it) },
            applyStatus = { TunnelStateHolder.setStatus(it) },
        )
    }

    private var logSocket: WebSocket? = null

    /** 交给内核的隧道描述符，用于确认系统建的网卡是否还活着 */
    private var tunnelFd: Int? = null

    override fun onCreate() {
        super.onCreate()
        // 覆盖安装或旧进程残留时，通知中心可能还挂着上一版的旧卡片；
        // 新通知挂上前先把同编号卡片撤掉，避免新旧图标叠在一起
        runCatching {
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == null) {
            // 进程被系统按粘性重建：隧道描述符与内核都随旧进程一起没了，
            // 留一个没有前台通知的空服务只会被再次清理，直接退出
            stopSelf(startId)
            return START_STICKY
        }
        // 无论用 startForegroundService 还是 startService 拉起，入口先满足前台服务契约：
        // 先驻留前台再处理动作，避免系统判定「未及时 startForeground」而杀进程
        when (action) {
            ACTION_CONNECT -> {
                // 进服务先挂常驻通知升到前台，再去拉订阅、建网卡，
                // 避免连接窗口期内服务还留在后台被系统回收
                promoteToForeground("正在连接…")
                connect(intent.getStringExtra(EXTRA_NODE), startId)
            }
            ACTION_SWITCH -> {
                promoteToForeground("正在切换…")
                switchNode(intent.getStringExtra(EXTRA_NODE), startId)
            }
            ACTION_DISCONNECT -> {
                promoteToForeground("正在断开…")
                WizardLogger.i("VpnService", "收到断开指令")
                disconnect("收到断开指令", startId)
            }
            ACTION_RECONNECT -> {
                promoteToForeground("正在重建…")
                reconnect(intent.getStringExtra(EXTRA_NODE), startId)
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onRevoke() {
        // 系统收回隧道使用权：用户撤销授权、其他应用接管、或隧道接口失效
        WizardLogger.w(
            "VpnService",
            "系统收回了隧道：内核${if (CoreManager.running()) "仍在运行" else "已退出"}",
        )
        // 系统回调拿不到 startId，shutdown 里走 stopSelf() 兜底
        disconnect("系统收回隧道", null)
    }

    override fun onDestroy() {
        WizardLogger.i("VpnService", "服务销毁")
        logSocket?.cancel()
        logSocket = null
        CoreManager.stop()
        // 服务被系统回收时界面可能还停在「已连接」，这里让状态如实回落；
        // 但连接失败留下的 Failed 文案不能被覆盖成简单的「未连接」
        val current = TunnelStateHolder.status.value
        if (current is VpnStatus.Connecting || current is VpnStatus.Connected) {
            TunnelStateHolder.setStatus(VpnStatus.Disconnected)
        }
        TunnelStateHolder.endSession()
        scope.cancel()
        super.onDestroy()
    }

    private fun connect(node: String?, startId: Int) {
        val current = TunnelStateHolder.status.value
        // UI 会在点击瞬间先把状态置为 Connecting，因此这里只防真正的并发重复启动
        if (connectInFlight || current is VpnStatus.Connected) return
        if (coreStartHung) {
            abandon("上次内核启动卡死，请彻底退出应用后重试", startId)
            return
        }
        connectInFlight = true
        WizardLogger.i("VpnService", "发起隧道连接，节点 ${node ?: "默认"}")
        TunnelStateHolder.setStatus(VpnStatus.Connecting)
        val attempt = ++connectAttempt
        connectStage = STAGE_PREPARE
        startWatchdog(attempt, startId)
        scope.launch {
            if (AppRouting.mode(applicationContext) == AppRoutingMode.Allow &&
                AppRouting.allowed(applicationContext).isEmpty()
            ) {
                abandon("「仅选定」模式还没有选择应用，请先选择或改用全局模式", startId)
                return@launch
            }
            val container = (applicationContext as WizardApp).container
            if (!CoreManager.ensureConfig(applicationContext)) {
                abandon("本地没有订阅配置，请先同步订阅", startId)
                return@launch
            }
            // 出站 socket 必须交回 VpnService.protect，否则内核自己的代理连接会被路由回 TUN 形成回环
            val tunInterface = object : TunInterface {
                override fun markSocket(fd: Int) {
                    if (!protect(fd)) {
                        WizardLogger.w("VpnService", "protect socket 失败：fd=$fd")
                    }
                }

                override fun querySocketUid(protocol: Int, source: String, target: String): Int = -1
            }

            // 第一步只加载内核配置，不建立虚拟网卡：此时系统状态栏不会出现 VPN 图标，
            // 节点探测与控制接口都可用，等节点选定后再建网卡，避免图标先于可用状态出现
            connectStage = STAGE_START_CORE
            val loaded = CoreManager.load(applicationContext, container.secretStore)
            if (!loaded.ok) {
                CoreManager.stop()
                abandon("内核启动失败：${loaded.error ?: "未知原因"}", startId)
                return@launch
            }
            val api = container.coreApi
            val group = CoreManager.mainGroup(applicationContext)
            // 节点域名解析失败、节点下线时内核仍会显示已连接，必须真实探测后再判定连接成功
            connectStage = STAGE_PROBE
            promoteToForeground("正在检测节点…")
            val picked = pickWorkingNode(api, group, node)
            if (picked == null) {
                val reason = lastNodeError ?: "节点探测全部失败"
                WizardLogger.e("VpnService", "没有可用节点：$reason")
                CoreManager.stop()
                abandon("没有可用节点：$reason", startId)
                return@launch
            }
            if (!node.isNullOrBlank() && NodeGroupPlanner.normalize(picked.node) != NodeGroupPlanner.normalize(node)) {
                WizardLogger.w("VpnService", "所选节点 $node 不可用，已自动切换到 ${picked.node}（${picked.delayMs}ms）")
            }
            WizardLogger.i("VpnService", "节点已验证：${picked.node}（${picked.delayMs}ms，主分组 ${group ?: "自动识别"}）")
            connectStage = STAGE_HEAL
            // 其它按规则分流的选择分组若还指向死节点，一并切到已验证节点
            healDeadGroups(api, picked.node)

            // 节点已就绪，才正式建立系统隧道并接管描述符；VPN 图标从这一刻起出现
            connectStage = STAGE_TUN
            val descriptor = runCatching { establish() }.getOrNull()
            if (descriptor == null) {
                CoreManager.stop()
                abandon("无法建立隧道，请确认已授予 VPN 权限", startId)
                return@launch
            }
            // 描述符的所有权随 detachFd 转移给内核，由内核在关闭时释放
            val fd = descriptor.detachFd()
            tunnelFd = fd
            WizardLogger.i("VpnService", "隧道描述符 $fd 初始状态：${NativeWorkDir.inspectFd(fd)}")
            val started = CoreManager.startTun(fd, tunInterface)
            if (!started.ok) {
                CoreManager.stop()
                runCatching { ParcelFileDescriptor.adoptFd(fd).close() }
                abandon("虚拟网卡启动失败：${started.error ?: "未知原因"}", startId)
                return@launch
            }
            connectStage = STAGE_SELF_TEST
            // 应用自身始终排除在隧道外，不能再用应用自身发起的 HTTPS 请求验证隧道；
            // 这里校验描述符有效、内核运行中且节点经内核出口仍可达，内核 TUN 启动错误已在 startTun 内拦截
            if (!verifyDataPlane(api, picked.node)) {
                WizardLogger.w("VpnService", "接管网卡后数据面校验未通过（stack=mips），尝试切换协议栈 mixed 重建隧道")
                if (switchStackAndRetry(tunInterface, "mixed") && verifyDataPlane(api, picked.node)) {
                    WizardLogger.i("VpnService", "协议栈 mixed 下数据面校验通过")
                } else {
                    val detail = lastDataPlaneError ?: "虚拟网卡未就绪或节点在接管网卡后不可达"
                    WizardLogger.e("VpnService", "数据面校验失败：$detail")
                    CoreManager.stop()
                    tunnelFd = null
                    abandon("隧道未能转发流量：$detail", startId)
                    return@launch
                }
            }
            connectStage = STAGE_CONNECTED
            connectInFlight = false
            watchCoreLogs()
            // 自动选点可能改连了其它节点：把真实节点同步回偏好选中项与状态，避免首页/通知分叉
            val connectedNode = nodeSession.applyConnected(picked.node) ?: picked.node
            TunnelStateHolder.beginSession()
            startTelemetry(connectedNode)
            watchTunnel()
        }
    }

    private data class NodePick(val node: String, val delayMs: Int)

    /** 最近一次数据面校验失败的具体原因，用于错误日志与界面提示 */
    @Volatile
    private var lastDataPlaneError: String? = null

    /**
     * 接管网卡后的数据面校验。
     *
     * 应用自身始终排除在 VPN 之外，因此不能从本进程发起「经隧道」的 HTTPS 探针；改为确认：
     * 1. 系统虚拟网卡描述符仍然指向有效对象；
     * 2. 内核仍在运行（startTun 的失败已由 CoreManager 从内核日志识别并拦截）；
     * 3. 经内核控制接口重新探测当前节点，确认节点在网卡接管后仍可出站。
     * 控制接口与内核出站都走底层网络，不会被虚拟网卡再次捕获形成回环。
     */
    private suspend fun verifyDataPlane(api: CoreApi, node: String): Boolean {
        val started = System.currentTimeMillis()
        lastDataPlaneError = null
        val fd = tunnelFd
        val fdInfo = fd?.let { NativeWorkDir.inspectFd(it) } ?: "unavailable"
        if (fd == null || fdInfo == "unavailable" || fdInfo.startsWith("error:")) {
            val reason = "虚拟网卡描述符无效（fd=${fd ?: "无"}，状态=$fdInfo）"
            lastDataPlaneError = reason
            WizardLogger.e("VpnService", "数据面校验失败：$reason")
            return false
        }
        if (!CoreManager.running()) {
            val reason = "内核未在运行"
            lastDataPlaneError = reason
            WizardLogger.e("VpnService", "数据面校验失败：$reason（fd=$fd $fdInfo）")
            return false
        }
        val delay = api.delayDetail(node, PROBE_TIMEOUT_MILLIS)
        if (!delay.ok) {
            val reason = "节点 $node 在网卡接管后不可达（${delay.error ?: "超时"}）"
            lastDataPlaneError = reason
            WizardLogger.e("VpnService", "数据面校验失败：$reason（fd=$fd $fdInfo）")
            return false
        }
        WizardLogger.i(
            "VpnService",
            "数据面校验通过（${System.currentTimeMillis() - started}ms）：虚拟网卡 fd=$fd $fdInfo 有效，节点 $node ${delay.delayMs}ms",
        )
        return true
    }

    /** 重建系统隧道并用指定协议栈重新挂接内核，用于数据面不通时切换 mips/mixed */
    private suspend fun switchStackAndRetry(tunInterface: TunInterface, stack: String): Boolean {
        val descriptor = runCatching { establish() }.getOrNull() ?: run {
            WizardLogger.w("VpnService", "切换协议栈失败：无法重建隧道")
            return false
        }
        val newFd = descriptor.detachFd()
        tunnelFd = newFd
        val result = CoreManager.restartTun(newFd, tunInterface, stack)
        if (!result.ok) {
            WizardLogger.w("VpnService", "切换协议栈 $stack 失败：${result.error}")
            runCatching { ParcelFileDescriptor.adoptFd(newFd).close() }
            return false
        }
        WizardLogger.i("VpnService", "已切换协议栈 $stack（fd=$newFd）")
        return true
    }

    @Volatile
    private var lastNodeError: String? = null

    /** 当前连接进行到哪一步，供看门狗与日志定位卡住的位置 */
    @Volatile
    private var connectStage: String = STAGE_IDLE

    /** 每次连接递增，避免旧连接的看门狗误伤新一次连接 */
    @Volatile
    private var connectAttempt: Int = 0

    /** 服务侧是否已有连接流程在执行（UI 预置的 Connecting 状态不算） */
    @Volatile
    private var connectInFlight: Boolean = false

    /** 内核启动调用曾经卡死不返回：同一进程内重试没有意义，提示用户重启应用 */
    @Volatile
    private var coreStartHung: Boolean = false

    /**
     * 逐个批量探测候选节点，选出第一个真实可用的节点并写入主分组。
     * 指定节点优先，其次当前生效节点，再按订阅分组顺序遍历其余节点。
     */
    private suspend fun pickWorkingNode(api: CoreApi, mainGroup: String?, requested: String?): NodePick? {
        lastNodeError = null
        val proxies = api.proxies() ?: run {
            lastNodeError = "控制接口不可用"
            return null
        }
        val candidates = NodeGroupPlanner.candidateOrder(proxies, mainGroup, requested)
        if (candidates.isEmpty()) {
            lastNodeError = "订阅里没有可选择的节点"
            return null
        }
        WizardLogger.i("VpnService", "开始探测节点，共 ${candidates.size} 个候选，优先：${candidates.first()}")
        // 官方公告明确提醒避免批量测速：先单独验证首选节点，可用就直接连上
        val first = candidates.first()
        val firstResult = api.delayDetail(first, PROBE_TIMEOUT_MILLIS)
        if (firstResult.ok && api.selectNode(mainGroup, first)) {
            return NodePick(first, firstResult.delayMs ?: 0)
        }
        if (!firstResult.ok) {
            lastNodeError = "$first：${firstResult.error ?: "超时"}"
            WizardLogger.w("VpnService", "节点不可用：$first（${firstResult.error ?: "超时"}）")
        }
        // 其余节点小批量试探，找到可用节点立即停止，不再扫全量
        val rest = candidates.drop(1)
        var batchIndex = 0
        for (batch in rest.chunked(PROBE_BATCH_SIZE)) {
            batchIndex++
            WizardLogger.i("VpnService", "探测第 $batchIndex 批（${batch.size} 个）")
            val results = coroutineScope {
                batch.map { name ->
                    async { name to api.delayDetail(name, PROBE_TIMEOUT_MILLIS) }
                }.awaitAll()
            }
            val working = results.filter { it.second.ok }.sortedBy { it.second.delayMs ?: Int.MAX_VALUE }
            for ((name, result) in working) {
                if (api.selectNode(mainGroup, name)) {
                    return NodePick(name, result.delayMs ?: 0)
                }
                lastNodeError = "节点选择未生效：$name"
                WizardLogger.w("VpnService", lastNodeError ?: "")
            }
            results.firstOrNull { !it.second.ok && !it.second.error.isNullOrBlank() }?.let { (name, result) ->
                lastNodeError = "$name：${result.error}"
                WizardLogger.w("VpnService", "节点不可用：$name（${result.error}）")
            }
        }
        return null
    }

    /** 独立看门狗：连接阶段卡住时不再无限停在「正在连接」，超时后明确失败并释放内核 */
    private fun startWatchdog(attempt: Int, startId: Int) {
        scope.launch {
            var stage = connectStage
            var elapsed = 0L
            while (TunnelStateHolder.status.value is VpnStatus.Connecting && attempt == connectAttempt) {
                delay(WATCHDOG_TICK_MILLIS)
                if (TunnelStateHolder.status.value !is VpnStatus.Connecting || attempt != connectAttempt) return@launch
                // 阶段切换后重新计时，每个阶段只看自己停留了多久
                if (connectStage != stage) {
                    stage = connectStage
                    elapsed = 0L
                    continue
                }
                elapsed += WATCHDOG_TICK_MILLIS
                val limit = when (stage) {
                    STAGE_PREPARE, STAGE_START_CORE -> START_TIMEOUT_MILLIS
                    STAGE_PROBE -> PROBE_OVERALL_TIMEOUT_MILLIS
                    STAGE_TUN, STAGE_SELF_TEST -> SELF_TEST_TIMEOUT_MILLIS
                    else -> HEAL_TIMEOUT_MILLIS
                }
                if (elapsed > limit) {
                    WizardLogger.e("VpnService", "连接超时：在「$stage」停留 $elapsed ms")
                    if (stage == STAGE_START_CORE) coreStartHung = true
                    // 先让界面和通知明确失败，再异步停内核：
                    // Start 卡住时 stateMu 被它占着，同步调 Mobilecore.stop() 会一起卡死
                    abandon("连接超时：卡在「$stage」", startId)
                    runCatching { Thread { CoreManager.stop() }.start() }
                    return@launch
                }
            }
        }
    }

    /**
     * 检查每个规则分组的当前节点：已指向死节点且包含可用节点的，切到可用节点。
     * 订阅通常按服务拆多个选择分组（如 Google/Telegram），只改主分组时这些分组仍走死节点。
     */
    private suspend fun healDeadGroups(api: CoreApi, working: String) {
        val proxies = api.proxies() ?: return
        val targets = NodeGroupPlanner.selectorGroups(proxies).mapNotNull { group ->
            val current = NodeGroupPlanner.currentNode(proxies, group) ?: return@mapNotNull null
            if (current == working) return@mapNotNull null
            if (NodeGroupPlanner.planFrom(proxies, group, working) == null) return@mapNotNull null
            group to current
        }
        if (targets.isEmpty()) return
        val results = coroutineScope {
            targets.map { (group, current) ->
                async { Triple(group, current, api.delayDetail(current, PROBE_TIMEOUT_MILLIS)) }
            }.awaitAll()
        }
        for ((group, current, probe) in results) {
            if (probe.ok) continue
            if (api.selectFrom(group, working)) {
                WizardLogger.w("VpnService", "分组 $group 的节点 $current 不可用，已切换到 $working")
            }
        }
    }

    /**
     * 连接期间换节点：只改内核代理组的选中项，隧道与网卡保持不动。
     * 内核对新连接立即生效，已有的长连接会自然重连，用户不需要先断开。
     */
    private fun switchNode(node: String?, startId: Int) {
        if (node.isNullOrBlank()) return
        val current = TunnelStateHolder.status.value
        if (current !is VpnStatus.Connected) {
            WizardLogger.w("VpnService", "未连接时收到切换指令，忽略：$node")
            // 未连接无隧道可切：撤前台并回收服务本体，不留空壳
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return
        }
        if (current.node == node) return
        WizardLogger.i("VpnService", "热切换节点：${current.node} → $node")
        scope.launch {
            val api = (applicationContext as WizardApp).container.coreApi
            val group = CoreManager.mainGroup(applicationContext)
            val proxies = api.proxies()
            val target = if (proxies != null) NodeGroupPlanner.matchNode(proxies, node) else node
            if (proxies != null && target == null) {
                WizardLogger.w("VpnService", "节点切换失败，订阅里没有该节点：$node")
                return@launch
            }
            val probe = api.delayDetail(target ?: node)
            if (!probe.ok) {
                WizardLogger.w("VpnService", "节点切换失败，节点不可用：$node（${probe.error ?: "超时"}）")
                return@launch
            }
            val ok = api.selectNode(group, target ?: node)
            if (!ok) {
                WizardLogger.w("VpnService", "节点切换失败，保留原连接：$node")
                return@launch
            }
            // 探测与选点都成功才更新真实节点、偏好与通知；失败路径不改偏好
            val landed = nodeSession.applySwitch(node, target ?: node, probe.ok, ok)
            if (landed == null) {
                WizardLogger.w("VpnService", "节点切换失败，保留原连接：$node")
                return@launch
            }
            startTelemetry(landed)
        }
    }

    /** 常驻通知：隧道期间驻留前台，提示用户 VPN 正在运行 */
    private fun promoteToForeground(text: String) {
        runCatching {
            val notification = buildNotification("Wizard MagicBox", text)
            // 带类型的重载在高版本系统上才存在，低版本退回普通前台服务
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure {
            WizardLogger.e("VpnService", "驻留前台失败", it)
        }
    }

    /**
     * 通知栏实时读数：上下行速率、本次已用流量、本次连接时长。
     *
     * 速率来自内核对外的流量回调，每秒推一次；通知已在前台，
     * 只更新文案不带提示音，避免每秒响一次。
     */
    private var telemetryJob: Job? = null

    private fun startTelemetry(node: String?) {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (true) {
                val connected = TunnelStateHolder.status.value as? VpnStatus.Connected ?: break
                // 标题始终取真实连接节点并清洗掉门户推广尾巴，与应用页「地区+编号」一致
                val title = VpnNodeSync.notificationTitle(connected.node.ifBlank { node })
                val session = TunnelStateHolder.session.value
                val elapsed = if (session.startedAt > 0L) System.currentTimeMillis() - session.startedAt else 0L
                val sub = "${formatDuration(elapsed)} · 已用 ${formatBytes(session.totalBytes)}"
                val text = "上行 ${formatSpeed(session.speedUp)} · 下行 ${formatSpeed(session.speedDown)}"
                publish(buildNotification(title, text, sub))
                delay(TELEMETRY_INTERVAL_MILLIS)
            }
        }
    }

    private fun stopTelemetry() {
        telemetryJob?.cancel()
        telemetryJob = null
    }

    private fun publish(notification: Notification) {
        // 通知权限是可选权限：未授予时只跳过状态栏更新，不影响隧道本身；前台服务仍持有通知对象
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
        }.onFailure { WizardLogger.w("VpnService", "通知更新失败：${it.message}") }
    }

    private fun buildNotification(
        title: String,
        text: String,
        sub: String? = null,
    ): Notification {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "隧道状态",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply { setShowBadge(false) },
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = com.wizard.wmb.util.NotificationCompatUtil.builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            // 展开后与应用图标保持一致，避免通知里还是旧标识
            .setLargeIcon(android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_momo_avatar))
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            // 每秒刷新读数，只有首次允许提示
            .setOnlyAlertOnce(true)
        if (sub != null) builder.setSubText(sub)
        return builder.build()
    }

    /** 把内核运行日志转存到应用日志，隧道出问题时能直接看到内核说了什么 */
    private fun watchCoreLogs() {
        val api = (applicationContext as WizardApp).container.coreApi
        logSocket?.cancel()
        logSocket = api.logs { line -> WizardLogger.i("core", line) }
        scope.launch {
            // 订阅里把日志级别关掉的话内核不会产生日志，运行期临时调到 info
            val level = api.logLevel()
            WizardLogger.i("VpnService", "内核日志级别：${level ?: "读取失败"}")
            if (level != null && level != "info" && level != "debug") {
                if (api.setLogLevel("info")) {
                    WizardLogger.i("VpnService", "内核日志级别已临时调到 info")
                }
            }
            WizardLogger.i("VpnService", "内核日志已订阅，数据面以描述符与节点探测实时校验")
        }
    }

    /**
     * 连接后盯着隧道两侧的体征。
     *
     * 系统建的虚拟网卡必须有内核持续读写，否则会被系统判定为失效而回收，
     * 状态栏的 VPN 标志会一闪而过。这里分别记录：
     * 描述符是否还有效、内核是否还在运行、内核是否真的开了隧道监听。
     * 只在状态变化时写日志，避免刷屏。
     */
    private fun watchTunnel() {
        val api = (applicationContext as WizardApp).container.coreApi
        scope.launch {
            var lastAlive = true
            var lastFd: String? = null
            var failCount = 0
            var tick = 0
            while (TunnelStateHolder.status.value is VpnStatus.Connected) {
                delay(2000)
                val alive = CoreManager.running()
                if (alive != lastAlive) {
                    WizardLogger.w("VpnService", if (alive) "内核恢复运行" else "内核在连接后退出")
                    lastAlive = alive
                }
                tunnelFd?.let { fd ->
                    val target = NativeWorkDir.inspectFd(fd)
                    if (target != lastFd) {
                        WizardLogger.i("VpnService", "隧道描述符 $fd 状态：$target")
                        lastFd = target
                    }
                }
                tick++
                // 连接后每 20 秒校验一次：描述符有效、内核运行且经内核出口探测节点可达
                if (tick % 10 == 0) {
                    val current = (TunnelStateHolder.status.value as? VpnStatus.Connected)?.node
                        ?: nodeSession.lastConnectedNode.orEmpty()
                    if (current.isNotBlank() && verifyDataPlane(api, current)) {
                        if (failCount > 0) WizardLogger.i("VpnService", "数据面自检恢复正常")
                        failCount = 0
                    } else if (current.isNotBlank()) {
                        failCount++
                        WizardLogger.w("VpnService", "数据面自检失败（连续 $failCount 次）")
                        if (failCount == 2) {
                            WizardLogger.w("VpnService", "尝试自动探测并切换可用节点以恢复连接")
                            val group = CoreManager.mainGroup(applicationContext)
                            val picked = pickWorkingNode(api, group, null)
                            if (picked != null && verifyDataPlane(api, picked.node)) {
                                WizardLogger.i("VpnService", "已自动切换到 ${picked.node}，数据面恢复")
                                val recovered = nodeSession.applyConnected(picked.node) ?: picked.node
                                startTelemetry(recovered)
                                failCount = 0
                            } else {
                                WizardLogger.w("VpnService", "自动恢复未成功：${lastNodeError ?: "节点仍不可达"}")
                            }
                        } else if (failCount >= 4) {
                            WizardLogger.e("VpnService", "数据面连续多次自检失败，结束本次连接")
                            TunnelStateHolder.setStatus(VpnStatus.Failed("网络自检持续失败，请检查网络后重连"))
                            shutdown("数据面自检连续失败", null)
                            break
                        }
                    }
                }
            }
        }
    }

    private fun disconnect(reason: String, startId: Int?) {
        scope.launch { shutdown(reason, startId) }
    }

    /** 连接中途失败：撤掉前台通知并退出服务，不留一个空壳驻留 */
    private fun abandon(message: String, startId: Int) {
        connectInFlight = false
        connectStage = STAGE_FAILED
        tunnelFd = null
        WizardLogger.w("VpnService", "连接放弃：$message")
        stopTelemetry()
        TunnelStateHolder.setStatus(VpnStatus.Failed(message))
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        // 只停本次 startId：期间若来了新的 start，系统不会销毁服务
        stopSelf(startId)
    }

    /**
     * 断开动作本身：停内核、撤通知、状态回落，供断开与重连共用。
     * 普通断开完成后回收服务本体，避免空壳 started Service 常驻；
     * 重连路径传 stopWhenDone = false，继续复用本服务完成重建。
     */
    private suspend fun shutdown(reason: String, startId: Int?, stopWhenDone: Boolean = true) {
        connectInFlight = false
        tunnelFd = null
        WizardLogger.i("VpnService", "断开隧道（${reason}）")
        stopTelemetry()
        logSocket?.cancel()
        logSocket = null
        CoreManager.stop()
        val current = TunnelStateHolder.status.value
        if (current is VpnStatus.Connecting || current is VpnStatus.Connected) {
            TunnelStateHolder.setStatus(VpnStatus.Disconnected)
        }
        TunnelStateHolder.endSession()
        // 撤掉前台通知；普通断开再连服务本体一起回收
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        if (stopWhenDone) {
            if (startId != null) {
                // 只停本次 startId：DISCONNECT 异步收尾与紧随的 CONNECT 互不踩
                stopSelf(startId)
            } else {
                // 非 onStartCommand 触发（如 onRevoke）拿不到 startId，兜底直接停
                stopSelf()
            }
        }
    }

    /**
     * 应用名单变更后重建隧道：系统只在建立隧道那一刻登记包名，
     * 名单要生效必须重新建立，节点与内核配置沿用当前连接。
     */
    private fun reconnect(node: String?, startId: Int) {
        WizardLogger.i("VpnService", "重建隧道以应用新的分流名单")
        scope.launch {
            // 重连仍要复用本服务，中途不能 stopSelf 把后续 connect 踩掉
            shutdown("应用名单变更", startId, stopWhenDone = false)
            delay(500)
            // shutdown 已撤掉前台通知，建隧道前再挂回来
            promoteToForeground("正在重建…")
            connect(node, startId)
        }
    }

    private fun establish(): ParcelFileDescriptor? {
        // 对齐 CMFA TunService：172.19.0.1/30 + 虚拟 DNS/网关 172.19.0.2，
        // 只声明 IPv4 默认路由（订阅 DNS 已关闭 ipv6，避免无 IPv6 网络时直连失败）；
        // 网关/portal/DNS 与 CoreManager 传给原生 startTun 的参数严格一致；
        // 自身始终排除在隧道外，避免内核出站连接与宿主流量回环
        val builder = Builder()
            .setSession("Wizard MagicBox")
            .setMtu(TUN_MTU)
            .addAddress(TUN_IPV4, 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(TUN_DNS)
            .setBlocking(false)
            .allowBypass()
        AppRouting.apply(builder, this)
        return builder.establish()
    }

    companion object {
        const val ACTION_CONNECT = "com.wizard.wmb.action.CONNECT"
        const val ACTION_SWITCH = "com.wizard.wmb.action.SWITCH"
        const val ACTION_DISCONNECT = "com.wizard.wmb.action.DISCONNECT"
        const val ACTION_RECONNECT = "com.wizard.wmb.action.RECONNECT"
        const val EXTRA_NODE = "node"

        private const val CHANNEL_ID = "tunnel_status"
        private const val NOTIFICATION_ID = 1
        private const val TELEMETRY_INTERVAL_MILLIS = 1_000L

        /** 与原生 startTun 的网关保持一致（172.19.0.1/30） */
        private const val TUN_IPV4 = "172.19.0.1"

        /** 与原生 startTun 的虚拟 DNS/网关保持一致（CMFA TunService 约定） */
        private const val TUN_DNS = "172.19.0.2"

        /** 与 CMFA 原生 tun.Start 中硬编码的 MTU 9000 保持一致 */
        private const val TUN_MTU = 9000

        /** 节点探测：每批并发数与单节点超时（毫秒）。官方公告提醒避免批量测速，控制在 3 个以内 */
        private const val PROBE_BATCH_SIZE = 3
        private const val PROBE_TIMEOUT_MILLIS = 2500

        /** 连接各阶段的看门狗上限，避免界面永远停在「正在连接」 */
        private const val WATCHDOG_TICK_MILLIS = 500L
        private const val START_TIMEOUT_MILLIS = 30_000L
        private const val PROBE_OVERALL_TIMEOUT_MILLIS = 150_000L
        private const val HEAL_TIMEOUT_MILLIS = 45_000L
        private const val SELF_TEST_TIMEOUT_MILLIS = 30_000L

        private const val STAGE_IDLE = "空闲"
        private const val STAGE_PREPARE = "准备隧道"
        private const val STAGE_START_CORE = "启动内核"
        private const val STAGE_PROBE = "检测节点"
        private const val STAGE_HEAL = "修正分流分组"
        private const val STAGE_TUN = "建立虚拟网卡"
        private const val STAGE_SELF_TEST = "数据面自检"
        private const val STAGE_CONNECTED = "已连接"
        private const val STAGE_FAILED = "连接失败"
    }
}
