package com.github.kr328.clash.core.bridge

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CompletableDeferred
import java.io.File

/**
 * 维护中的 ClashMetaForAndroid（mihomo）内核桥接层的最小 Kotlin 声明。
 *
 * 原生库 libclash.so 由 CMFA 发布包提供，libbridge.so 通过固定的
 * com.github.kr328.clash.core.bridge.* 类名与方法签名回调 Kotlin，
 * 因此这里保留与 CMFA 一致的 JNI 约定，并用 Keep 规则禁止混淆。
 *
 * 与自研 mobilecore 的关键架构差异：
 * 1. 配置加载（nativeLoad）与 TUN 启动（nativeStartTun）彻底分离，
 *    配置加载不再同步建立 TUN 栈，不会出现 Start 卡死不返回；
 * 2. TUN 通过 startTun(fd, stack, gateway, portal, dns, callback) 接管
 *    VpnService 的 fd，并由 markSocket 回调把每个出站 socket 交回 VpnService.protect；
 * 3. 内核与 Android 生命周期解耦，节点选择、测速、流量、REST 控制接口全部沿用 mihomo 自身能力。
 */
object Bridge {
    @Volatile
    var context: Context? = null
        private set

    @Volatile
    private var initialized = false

    external fun nativeReset()
    external fun nativeSuspend(suspend: Boolean)
    external fun nativeQueryTunnelState(): String
    external fun nativeQueryTrafficNow(): Long
    external fun nativeQueryTrafficTotal(): Long
    external fun nativeNotifyDnsChanged(dnsList: String)
    external fun nativeStartTun(
        fd: Int,
        stack: String,
        gateway: String,
        portal: String,
        dns: String,
        cb: TunInterface,
    )
    external fun nativeStopTun()
    external fun nativeStartHttp(listenAt: String): String?
    external fun nativeStopHttp()
    external fun nativeLoad(completable: CompletableDeferred<Unit>, path: String)
    external fun nativePatchSelector(selector: String, name: String): Boolean
    external fun nativeHealthCheck(completable: CompletableDeferred<Unit>, name: String)
    external fun nativeHealthCheckAll()
    external fun nativeQueryGroupNames(excludeNotSelectable: Boolean): String
    external fun nativeQueryGroup(name: String, sort: String): String?
    external fun nativeReadOverride(slot: Int): String
    external fun nativeWriteOverride(slot: Int, content: String)
    external fun nativeClearOverride(slot: Int)
    external fun nativeSubscribeLogcat(callback: LogcatInterface)
    external fun nativeCoreVersion(): String

    private external fun nativeInit(home: String, versionName: String, sdkVersion: Int)

    @Synchronized
    fun init(ctx: Context) {
        if (initialized) return
        context = ctx.applicationContext
        // libclash.so / libbridge.so 由「内核组件」按需下载，加载前先确认组件完整
        com.wizard.wmb.vpn.KernelManager.ensureLoaded(ctx)
        val home = File(ctx.filesDir, "clash").apply { mkdirs() }
        val versionName = runCatching {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
        }.getOrNull() ?: "unknown"
        nativeInit(home.absolutePath, versionName, Build.VERSION.SDK_INT)
        initialized = true
    }

    fun isInitialized(): Boolean = initialized
}
