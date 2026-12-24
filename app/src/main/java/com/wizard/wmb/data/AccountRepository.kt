package com.wizard.wmb.data

import android.content.Context
import com.wizard.wmb.core.model.AuthState
import com.wizard.wmb.core.model.FlowRecord
import com.wizard.wmb.core.model.UserSummary
import com.wizard.wmb.core.model.PortalResult
import com.wizard.wmb.log.Diagnostics
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.net.LineProbe
import com.wizard.wmb.net.LoginOutcome
import com.wizard.wmb.net.PortalClient
import com.wizard.wmb.net.PortalParser
import com.wizard.wmb.net.SecretStore
import com.wizard.wmb.vpn.CoreManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject

/** refreshUser 的三态返回：区分网络失败与会话失效，调用方据此决定是否登出 */
enum class RefreshOutcome { Ok, NetworkError, SessionExpired }

/**
 * 账号域仓储：登录 / 会话 / 用户 / 签到 / 流量明细 / 线路 / 快照缓存。
 *
 * 三态（Ok / NetworkError / Denied）下只有业务确认（Denied）才登出，
 * 网络瞬断一律保留本地状态与快照；退出登录会清掉本地订阅配置。
 */
class AccountRepository(
    private val context: Context,
    private val portal: PortalClient,
    private val store: SecretStore,
    val notice: MutableStateFlow<String?>,
    val lastError: MutableStateFlow<String?>,
    val busy: MutableStateFlow<Boolean>,
    private val nodes: NodeRepository,
    private val appUpdate: AppUpdateRepository,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 冷启动快照：账号先拿上次的顶上，站点校验在后台慢慢跑 */
    private val cachePrefs = context.getSharedPreferences("riolu_cache", Context.MODE_PRIVATE)

    /** 游客模式偏好：单独存放，退出登录清缓存时不会把它一起清掉 */
    private val guestPrefs = context.getSharedPreferences("riolu_guest", Context.MODE_PRIVATE)

    /**
     * 本地身份同步解析：保存过账号先按缓存身份进入，其余情况直接本地模式。
     * 启动不再停在检查态，也不以网络或线路结果决定能否进入应用。
     */
    val auth = MutableStateFlow<AuthState>(
        if (portal.savedEmail() != null) AuthState.LoggedIn else AuthState.Guest,
    )
    val user = MutableStateFlow<UserSummary?>(null)
    val flowRecords = MutableStateFlow<List<FlowRecord>>(emptyList())
    val planRefreshing = MutableStateFlow(false)
    val planUpdatedAt = MutableStateFlow(0L)
    val subscriptionUrl = MutableStateFlow<String?>(null)

    /** 当前线路名与全部线路的探测结果 */
    val lineName = MutableStateFlow(portal.activeLineName)
    val lineProbes = MutableStateFlow<List<LineProbe>>(emptyList())

    private var planJob: Job? = null

    init {
        restoreUserCache()
    }

    /** 上次校验通过距今是否还在可信期内 */
    fun cacheTrusted(): Boolean {
        val verified = cachePrefs.getLong(KEY_VERIFIED, 0L)
        return user.value != null && System.currentTimeMillis() - verified < CACHE_TRUST_MILLIS
    }

    fun markVerified() {
        cachePrefs.edit().putLong(KEY_VERIFIED, System.currentTimeMillis()).apply()
    }

    /** 把上次看到的账号读回内存，界面可以先显示内容再等刷新 */
    private fun restoreUserCache() {
        store.get(KEY_USER_CACHE)?.let { raw ->
            runCatching {
                val json = JSONObject(raw)
                user.value = UserSummary(
                    email = json.optString("email"),
                    balance = json.optString("balance"),
                    plan = json.optString("plan"),
                    expiredAt = json.optString("expiredAt"),
                    usedGb = json.optString("usedGb"),
                    totalGb = json.optString("totalGb"),
                )
            }.onFailure { WizardLogger.w("Repository", "账号快照读取失败：${it.message}") }
        }
    }

    fun saveUserCache(summary: UserSummary?) {
        if (summary == null) {
            store.remove(KEY_USER_CACHE)
            return
        }
        store.put(
            KEY_USER_CACHE,
            JSONObject()
                .put("email", summary.email)
                .put("balance", summary.balance)
                .put("plan", summary.plan)
                .put("expiredAt", summary.expiredAt)
                .put("usedGb", summary.usedGb)
                .put("totalGb", summary.totalGb)
                .toString(),
        )
    }

    /**
     * 后台启动同步。
     *
     * 主界面在本地身份解析完成后就已经可用；线路选择、会话校验与数据刷新
     * 全部放在这里异步执行。任何一步失败都只保持/回落到本地模式，不再跳全屏登录。
     */
    suspend fun bootstrap() {
        if (portal.savedEmail() == null) {
            if (auth.value !is AuthState.LoggedIn) auth.value = AuthState.Guest
            WizardLogger.i("Repository", "本地模式启动，后台准备线路")
            scope.launch { selectLineInBackground() }
            return
        }
        // 保存过账号：先用本地快照进入，在线校验放后台
        auth.value = AuthState.LoggedIn
        startPlanWatch()
        appUpdate.scheduleSilentUpdateCheck()
        WizardLogger.i("Repository", "后台启动同步开始")
        scope.launch {
            selectLineInBackground()
            if (cacheTrusted()) {
                verifySession()
            } else {
                verifySessionOrRelogin()
            }
            backgroundLineOptimize()
        }
    }

    /** 后台探测并选择线路；失败只记录日志，界面不受影响 */
    private suspend fun selectLineInBackground() {
        runCatching { portal.selectLine() }
            .onSuccess { lineName.value = it }
            .onFailure { WizardLogger.w("Repository", "后台选线失败：${it.message}") }
    }

    /** 首次启动/本地模式预热站点校验，方便后续登录与同步更快就绪 */
    private suspend fun verifySessionOrRelogin() {
        try {
            if (!portal.prepare()) {
                WizardLogger.w("Repository", "站点暂不可达，沿用本地登录态")
                return
            }
            when (val alive = portal.sessionAlive()) {
                is PortalResult.Ok -> {
                    if (alive.value) {
                        proceedToMain("会话有效，进入后台同步")
                    } else {
                        when (silentRelogin()) {
                            LoginOutcome.Success -> proceedToMain("静默重登成功，进入后台同步")
                            LoginOutcome.NetworkError -> keepLocal("校验网络异常，沿用本地登录态")
                            is LoginOutcome.Failure -> fallbackToLocal("会话已失效，已切换到本地模式")
                        }
                    }
                }
                is PortalResult.NetworkError -> keepLocal("校验网络异常，沿用本地登录态")
                is PortalResult.Denied -> {
                    when (silentRelogin()) {
                        LoginOutcome.Success -> proceedToMain("静默重登成功，进入后台同步")
                        LoginOutcome.NetworkError -> keepLocal("校验网络异常，沿用本地登录态")
                        is LoginOutcome.Failure -> fallbackToLocal("会话已失效，已切换到本地模式")
                    }
                }
            }
        } catch (error: Exception) {
            // 网络 IO 边界：弱网时保持本地登录态，不影响已进入的主界面
            WizardLogger.w("Repository", "后台校验异常，沿用本地登录态", error)
        }
    }

    /** 后台校验通过：标记可信并同步数据 */
    private fun proceedToMain(log: String) {
        WizardLogger.i("Repository", log)
        auth.value = AuthState.LoggedIn
        markVerified()
        startPlanWatch()
        appUpdate.scheduleSilentUpdateCheck()
        scope.launch { refreshAll() }
    }

    /** 暂时性网络失败：保持缓存的登录身份，只记日志 */
    private fun keepLocal(log: String) {
        WizardLogger.w("Repository", log)
        if (portal.savedEmail() != null) {
            auth.value = AuthState.LoggedIn
        } else {
            auth.value = AuthState.Guest
        }
    }

    /** 会话确认失效：回落本地模式，账号入口再引导重新登录 */
    private fun fallbackToLocal(log: String) {
        WizardLogger.w("Repository", log)
        stopPlanWatch()
        auth.value = AuthState.Guest
        if (notice.value == null) notice.value = "登录已失效，请在账号中重新登录"
    }

    /**
     * 后台补校验：先过站点校验，再读账号确认会话。
     * 站点暂时不可达时保留本地快照，不把用户踢回登录页。
     */
    private suspend fun verifySession() {
        try {
            if (!portal.prepare()) {
                WizardLogger.w("Repository", "站点暂不可达，沿用本地快照")
                return
            }
            when (refreshUser(quiet = true)) {
                RefreshOutcome.Ok -> {
                    markVerified()
                    nodes.refreshNodes()
                    refreshFlow()
                }
                RefreshOutcome.NetworkError -> {
                    // 瞬断不登出，沿用本地快照，下次周期再验
                    WizardLogger.w("Repository", "后台校验遇网络异常，沿用本地快照")
                }
                RefreshOutcome.SessionExpired -> {
                    fallbackToLocal("后台校验确认会话失效，已切换到本地模式")
                }
            }
        } catch (error: Exception) {
            // 保持本地登录态与快照，只记日志
            WizardLogger.w("Repository", "后台校验异常，沿用本地快照", error)
        }
    }

    private suspend fun silentRelogin(): LoginOutcome {
        if (portal.savedEmail() == null) return LoginOutcome.Failure("未保存账号")
        return portal.loginWithSaved()
    }

    /** 登录页预填用：上次记住的账号 */
    fun savedEmail(): String? = portal.savedEmail()

    /** 是否处于游客模式：不登录也能进入应用 */
    fun guestMode(): Boolean = guestPrefs.getBoolean(KEY_GUEST, false)

    /** 不登录直接进入应用；已登录时忽略 */
    fun enterGuest() {
        if (auth.value is AuthState.LoggedIn) return
        guestPrefs.edit().putBoolean(KEY_GUEST, true).apply()
        stopPlanWatch()
        WizardLogger.i("Repository", "选择游客模式，不登录进入应用")
        auth.value = AuthState.Guest
    }

    suspend fun login(email: String, password: String, remember: Boolean): String? {
        busy.value = true
        val error: String? = try {
            when (val outcome = portal.login(email, password, remember)) {
                is LoginOutcome.Success -> {
                    WizardLogger.i("Repository", "登录成功")
                    guestPrefs.edit().putBoolean(KEY_GUEST, false).apply()
                    auth.value = AuthState.LoggedIn
                    startPlanWatch()
                    refreshAll()
                    null
                }
                is LoginOutcome.Failure -> {
                    WizardLogger.w("Repository", "登录失败：${outcome.message}")
                    outcome.message
                }
                LoginOutcome.NetworkError -> {
                    WizardLogger.w("Repository", "登录网络异常")
                    "网络异常，请检查网络后重试"
                }
            }
        } catch (error: Exception) {
            // 网络 IO 边界：把异常转成登录页可展示的失败文案
            WizardLogger.e("Repository", "登录异常", error)
            "网络异常，请稍后重试"
        } finally {
            busy.value = false
        }
        if (error == null) {
            // 换账号登录后强制用新账号的订阅覆盖本地配置，不沿用旧账号的节点
            nodes.updateSubscription()
        }
        return error
    }

    suspend fun refreshAll() {
        busy.value = true
        try {
            refreshUser()
            nodes.refreshNodes()
            refreshFlow()
            nodes.refreshSubscribedAt()
        } catch (error: Exception) {
            report("数据刷新失败：${error.message}")
            WizardLogger.w("Repository", "刷新异常", error)
        } finally {
            busy.value = false
        }
    }

    /** 只读账号信息：我的页面与签到后只需要这一项；quiet 时不弹错误提示 */
    suspend fun refreshUser(quiet: Boolean = false): RefreshOutcome {
        planRefreshing.value = true
        try {
            return when (val r = fetchDashboard()) {
                is PortalResult.Ok -> {
                    user.value = PortalParser.userSummary(r.value)
                    subscriptionUrl.value = PortalParser.subscriptionUrl(r.value)
                    planUpdatedAt.value = System.currentTimeMillis()
                    saveUserCache(user.value)
                    RefreshOutcome.Ok
                }
                is PortalResult.NetworkError -> {
                    if (!quiet) report("账号信息读取失败：网络异常，已保留上次数据")
                    RefreshOutcome.NetworkError
                }
                is PortalResult.Denied -> {
                    if (!quiet) report("账号信息读取失败，会话可能已失效")
                    RefreshOutcome.SessionExpired
                }
            }
        } catch (error: Exception) {
            if (!quiet) report("账号信息读取失败：${error.message}")
            WizardLogger.w("Repository", "账号信息读取异常", error)
            return RefreshOutcome.NetworkError
        } finally {
            planRefreshing.value = false
        }
    }

    suspend fun refreshFlow(): Boolean = when (val r = portal.flowHtml()) {
        is PortalResult.Ok -> {
            flowRecords.value = PortalParser.flowRecords(r.value)
            true
        }
        is PortalResult.NetworkError -> {
            // 瞬断保留旧列表，不清空、不报会话失效
            report("流量明细刷新失败（网络异常），已保留上次数据")
            false
        }
        is PortalResult.Denied -> {
            // 会话异常交由 verifySession 统一裁决，这里同样保留旧数据
            report("流量明细读取失败，会话可能已失效")
            false
        }
    }

    /**
     * 套餐余量与节点订阅一起同步。
     *
     * 两件事都从门户来，分两次点没有意义；结果按实际成败给一句话，
     * 一项失败不拖累另一项。
     */
    suspend fun syncAccountAndSubscription(): Boolean {
        if (busy.value || planRefreshing.value) return false
        val userOutcome = refreshUser(quiet = true)
        val userOk = userOutcome == RefreshOutcome.Ok
        val subResult = nodes.updateSubscription()
        val subOk = subResult is com.wizard.wmb.net.SubscriptionOutcome.Success
        val subMessage = (subResult as? com.wizard.wmb.net.SubscriptionOutcome.Failed)
            ?.failure
            ?.message
        notice.value = when {
            userOk && subOk -> "套餐与订阅已同步"
            subOk -> "订阅已更新，账号信息稍后重试"
            userOk -> "套餐已刷新，订阅更新失败"
            else -> subMessage ?: when (userOutcome) {
                RefreshOutcome.NetworkError -> "网络异常，请检查网络后重试"
                RefreshOutcome.SessionExpired -> "登录态已过期，请重新登录"
                RefreshOutcome.Ok -> "同步失败，请稍后重试"
            }
        }
        return userOk || subOk
    }

    suspend fun checkin(): String {
        return try {
            val result = portal.checkin()
            WizardLogger.i("Repository", "签到：${result.message}")
            if (result.ok) refreshUser()
            notice.value = result.message
            result.message
        } catch (error: Exception) {
            val message = "签到失败：${error.message}"
            WizardLogger.w("Repository", "签到异常", error)
            notice.value = message
            message
        }
    }

    fun logout() {
        WizardLogger.i("Repository", "退出登录，回到本地模式")
        guestPrefs.edit().putBoolean(KEY_GUEST, true).apply()
        stopPlanWatch()
        nodes.clearOnLogout()
        CoreManager.stop()
        portal.logout()
        user.value = null
        flowRecords.value = emptyList()
        subscriptionUrl.value = null
        planUpdatedAt.value = 0L
        store.remove(KEY_USER_CACHE)
        cachePrefs.edit().clear().apply()
        lastError.value = null
        auth.value = AuthState.Guest
    }

    /** 套餐余量与门户保持同步：登录期间每半分钟读一次 */
    fun startPlanWatch() {
        if (planJob?.isActive == true) return
        planJob = scope.launch {
            while (isActive) {
                delay(PLAN_REFRESH_MILLIS)
                if (auth.value is AuthState.LoggedIn) refreshUser(quiet = true)
            }
        }
    }

    fun stopPlanWatch() {
        planJob?.cancel()
        planJob = null
    }

    /** 逐条探测线路，设置页打开时刷新一次 */
    suspend fun refreshLineProbes() {
        lineProbes.value = portal.probeLines()
        lineName.value = portal.activeLineName
    }

    /**
     * 进主界面后的后台线路优化：全量探测刷新快照；
     * 当前线路探测不通时才切到延迟最低的可达通道，避免会话中途无谓重建。
     */
    fun backgroundLineOptimize() {
        scope.launch {
            runCatching {
                val probes = portal.probeLines()
                lineProbes.value = probes
                val currentAlive = probes
                    .firstOrNull { it.base == portal.activeBase }?.latencyMs != null
                if (!currentAlive) {
                    val best = probes.filter { it.latencyMs != null }.minByOrNull { it.latencyMs!! }
                    if (best != null && best.base != portal.activeBase) {
                        WizardLogger.w("Repository", "后台探测发现当前线路不可达，切换到 ${best.name}")
                        switchLine(best.base)
                    }
                }
            }.onFailure { WizardLogger.w("Repository", "后台线路探测失败：${it.message}") }
        }
    }

    /** 手动切换线路：换通道等于换站点，重新过校验并静默重登 */
    suspend fun switchLine(target: String) {
        if (!portal.switchLine(target)) return
        lineName.value = portal.activeLineName
        val name = portal.activeLineName
        busy.value = true
        try {
            if (portal.prepare()) {
                when (val alive = portal.sessionAlive()) {
                    is PortalResult.Ok -> {
                        val ok = alive.value || silentRelogin() is LoginOutcome.Success
                        if (ok) {
                            markVerified()
                            refreshAll()
                            notice.value = "已切换到$name"
                            lineProbes.value = portal.lineSnapshot()
                            return
                        }
                    }
                    is PortalResult.NetworkError -> {
                        notice.value = "已切换到${name}，网络异常请稍后重试"
                        return
                    }
                    is PortalResult.Denied -> {
                        if (silentRelogin() is LoginOutcome.Success) {
                            markVerified()
                            refreshAll()
                            notice.value = "已切换到$name"
                            lineProbes.value = portal.lineSnapshot()
                            return
                        }
                    }
                }
            }
            notice.value = "已切换到${name}，请重新登录后再同步账号"
            fallbackToLocal("切换线路后会话失效，已切换到本地模式")
        } catch (error: Exception) {
            // 网络 IO 边界：切线失败不崩，保留提示与当前登录态
            WizardLogger.w("Repository", "切换线路异常", error)
            notice.value = "已切换到${name}，网络异常请稍后重试"
        } finally {
            busy.value = false
        }
    }

    private suspend fun fetchDashboard(): PortalResult<String> =
        when (val first = portal.dashboardHtml()) {
            is PortalResult.Ok -> first
            is PortalResult.NetworkError -> first
            is PortalResult.Denied -> when (val re = silentRelogin()) {
                LoginOutcome.Success ->
                    when (val retry = portal.dashboardHtml()) {
                        is PortalResult.Ok -> retry
                        is PortalResult.NetworkError -> retry
                        is PortalResult.Denied -> retry
                    }
                LoginOutcome.NetworkError -> PortalResult.NetworkError("网络异常")
                is LoginOutcome.Failure -> first
            }
        }

    private fun report(message: String) {
        lastError.value = message
        Diagnostics.note("portal", message)
    }

    private companion object {
        /** 快照可信期：这段时间内冷启动不阻塞在站点校验上 */
        const val CACHE_TRUST_MILLIS = 12 * 60 * 60 * 1000L
        const val KEY_USER_CACHE = "account_user"
        const val KEY_VERIFIED = "verified_at"
        const val KEY_GUEST = "guest_mode"
        const val PLAN_REFRESH_MILLIS = 30_000L
    }
}
