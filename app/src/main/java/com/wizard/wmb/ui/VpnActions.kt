package com.wizard.wmb.ui

import com.wizard.wmb.core.model.AuthState
import com.wizard.wmb.core.model.formatBytes
import com.wizard.wmb.data.Repository
import com.wizard.wmb.log.WizardLogger
import com.wizard.wmb.net.diagnosticSummary

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.wizard.wmb.core.model.VpnStatus
import com.wizard.wmb.core.tunnel.TunnelStateHolder
import com.wizard.wmb.vpn.AppRoutingMode
import com.wizard.wmb.vpn.CoreManager
import com.wizard.wmb.vpn.KernelManager
import com.wizard.wmb.vpn.KernelStatus
import com.wizard.wmb.vpn.WizardVpnService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** 以前台服务方式拉起隧道服务，服务进来第一件事就是挂常驻通知 */
private fun Context.startVpnService(intent: Intent) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
    else startService(intent)
}

/** 启动隧道。node 为空时沿用内核当前选中的节点 */
fun Context.startVpn(node: String?) {
    val intent = Intent(this, WizardVpnService::class.java)
        .setAction(WizardVpnService.ACTION_CONNECT)
        .putExtra(WizardVpnService.EXTRA_NODE, node)
    startVpnService(intent)
}

/**
 * 已连接时切换节点：只让内核改代理组的选中项，隧道不重建，
 * 用户当前的下载、网页不会被断开。
 */
fun Context.switchVpnNode(node: String) {
    val intent = Intent(this, WizardVpnService::class.java)
        .setAction(WizardVpnService.ACTION_SWITCH)
        .putExtra(WizardVpnService.EXTRA_NODE, node)
    startVpnService(intent)
}

/** 名单变更后重建隧道：断开再用同一节点接上 */
fun Context.reconnectVpn(node: String?) {
    val intent = Intent(this, WizardVpnService::class.java)
        .setAction(WizardVpnService.ACTION_RECONNECT)
        .putExtra(WizardVpnService.EXTRA_NODE, node)
    startVpnService(intent)
}

fun Context.stopVpn() {
    val intent = Intent(this, WizardVpnService::class.java)
        .setAction(WizardVpnService.ACTION_DISCONNECT)
    startVpnService(intent)
}

/**
 * 返回一个发起连接的函数：首次连接需要系统授权，授权通过后自动接上。
 */
@Composable
fun rememberVpnConnector(repo: Repository): (String?) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pendingNode = remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            context.startVpn(pendingNode.value)
        } else if (TunnelStateHolder.status.value is VpnStatus.Connecting) {
            // 用户取消系统 VPN 授权：把点击时预置的「正在连接」如实回退
            TunnelStateHolder.setStatus(VpnStatus.Disconnected)
        }
    }
    return connector@{ node: String? ->
        if (repo.auth.value is AuthState.Guest) {
            repo.postNotice("请先登录账号后再连接")
            return@connector
        }
        if (repo.routingMode.value == AppRoutingMode.Allow && repo.routingAllowed.value.isEmpty()) {
            repo.postNotice("「仅选定」模式还没有选择应用，请先选择应用")
            return@connector
        }
        val current = TunnelStateHolder.status.value
        if (current is VpnStatus.Connected || current is VpnStatus.Connecting) return@connector
        if (KernelManager.quickStatus(context) != KernelStatus.Ready) {
            repo.postNotice("内核组件未安装或已损坏，请先在「设置 → 组件管理 → 内核组件」下载")
            return@connector
        }
        // 点击瞬间先让界面进入「正在连接」，后续订阅检查/拉起服务不再让按钮看起来没反应
        TunnelStateHolder.setStatus(VpnStatus.Connecting)
        WizardLogger.i("VpnActions", "准备发起连接：${node ?: "自动选择"}")
        scope.launch {
            // 本地已有配置就直接拉起服务，不再阻塞等待订阅刷新（耗时可达数秒）；
            // 只有首次使用、本地没有配置时才需要先拉订阅
            val hasLocal = withContext(Dispatchers.IO) { CoreManager.ensureConfig(context) }
            if (!hasLocal) {
                val subscription = withContext(Dispatchers.IO) { repo.ensureSubscriptionConfig() }
                if (subscription is com.wizard.wmb.net.SubscriptionOutcome.Failed) {
                    WizardLogger.w("VpnActions", "连接前订阅配置不可用：${subscription.failure.diagnosticSummary()}")
                    if (TunnelStateHolder.status.value is VpnStatus.Connecting) {
                        TunnelStateHolder.setStatus(VpnStatus.Disconnected)
                    }
                    repo.postNotice(subscription.failure.message)
                    return@launch
                }
            }
            pendingNode.value = node
            val authorization = VpnService.prepare(context)
            if (authorization == null) {
                context.startVpn(node)
            } else {
                launcher.launch(authorization)
            }
        }
    }
}

/** 订阅地址只显示首尾，中间脱敏 */
fun maskSubscriptionUrl(url: String): String {
    val tokenIndex = url.indexOf("token=")
    if (tokenIndex < 0) return url
    val head = url.substring(0, tokenIndex + "token=".length)
    val token = url.substring(tokenIndex + "token=".length)
    if (token.length <= 8) return head + "••••"
    return head + token.take(4) + "••••••••" + token.takeLast(4)
}
