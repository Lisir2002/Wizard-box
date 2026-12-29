package com.wizard.wmb.linux.adb

import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.google.android.accessibility.selecttospeak.SelectToSpeakService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 进程内桥：连接 [SelectToSpeakService] 与 ADB / 设备工具。
 * 服务在同进程运行，桥只保存弱引用与连接状态，不缓存敏感界面内容。
 */
object WechatA11yBridge {
    private var serviceRef: WeakReference<SelectToSpeakService>? = null
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    @Volatile
    var lastWechatVersionName: String? = null
        private set

    @Volatile
    var lastWechatEventAtMs: Long = 0L
        private set

    @Volatile
    var eventInvalidationCount: Long = 0L
        private set

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun onServiceConnected(service: SelectToSpeakService) {
        serviceRef = WeakReference(service)
        lastWechatVersionName = queryWechatVersion(service)
        _connected.value = true
    }

    fun onAccessibilityEvent(packageName: String?, service: SelectToSpeakService? = null) {
        if (packageName != WechatA11ySettings.WECHAT_PACKAGE) return
        lastWechatEventAtMs = SystemClock.uptimeMillis()
        // 微信界面变化时刷新版本号/失效可选缓存；当前不跨事件缓存节点树，避免读到过期页面。
        eventInvalidationCount++
        if (service != null) {
            lastWechatVersionName = queryWechatVersion(service)
        }
    }

    fun onServiceDestroyed(service: SelectToSpeakService? = null) {
        val current = serviceRef?.get()
        if (service == null || current == null || current === service) {
            serviceRef = null
            _connected.value = false
        }
    }

    fun isConnected(): Boolean = serviceRef?.get() != null && _connected.value

    /** 关闭开关时解绑当前无障碍服务实例并清理连接状态。 */
    fun disableSelf() {
        val service = serviceRef?.get()
        serviceRef = null
        _connected.value = false
        runCatching { service?.disableSelf() }
    }

    fun captureUiTree(): WechatA11yCapture {
        val service = serviceRef?.get()
            ?: return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_NOT_CONNECTED,
                "微信兼容无障碍服务尚未连接（reason=wechat_a11y_not_connected）。请确认微信在前台，或到 设置→权限管理 关闭后重新开启。",
            )
        val root = readRootOnMain(service)
        return captureFromRoot(root)
    }

    private fun readRootOnMain(service: SelectToSpeakService): AccessibilityNodeInfo? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching { service.captureRootForBridge() }.getOrNull()
        }
        val latch = CountDownLatch(1)
        var root: AccessibilityNodeInfo? = null
        val posted = mainHandler.post {
            try {
                root = runCatching { service.captureRootForBridge() }.getOrNull()
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return null
        return if (latch.await(3, TimeUnit.SECONDS)) root else null
    }

    internal fun captureFromRoot(root: AccessibilityNodeInfo?): WechatA11yCapture {
        if (root == null) {
            return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_EMPTY,
                "微信界面根节点为空（reason=wechat_a11y_empty）：请确认微信处于前台且界面已加载完成后重试。",
            )
        }
        val rootPackage = runCatching { root.packageName?.toString().orEmpty() }.getOrDefault("")
        if (rootPackage != WechatA11ySettings.WECHAT_PACKAGE) {
            return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_NOT_WECHAT,
                "当前无障碍根节点不是微信（package=${rootPackage.ifBlank { "未知" }}），未使用微信兼容读取。",
            )
        }
        val rootRect = Rect()
        runCatching { root.getBoundsInScreen(rootRect) }
        val rootBounds = UiRect(rootRect.left, rootRect.top, rootRect.right, rootRect.bottom)
        val rootClass = runCatching { root.className?.toString().orEmpty() }.getOrDefault("")
        val rootChildren = runCatching { root.childCount }.getOrDefault(0)
        if (WechatA11yTreeBuilder.isWithheld(rootClass, rootChildren, rootBounds)) {
            return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_WITHHELD,
                "微信限制了界面节点读取（withheld：根节点无子节点、bounds 为空且 className 为空），可能命中微信版本限制（reason=wechat_a11y_withheld）。",
            )
        }

        val rawNodes = ArrayList<A11yRawNode>()
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > WechatA11yTreeBuilder.MAX_DEPTH || visited >= WechatA11yTreeBuilder.MAX_VISITED) return
            visited++
            runCatching {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val bounds = UiRect(rect.left, rect.top, rect.right, rect.bottom)
                val className = node.className?.toString().orEmpty()
                val packageName = node.packageName?.toString().orEmpty()
                if (packageName == WechatA11ySettings.WECHAT_PACKAGE && !bounds.isEmpty) {
                    rawNodes += A11yRawNode(
                        depth = depth,
                        className = className,
                        text = node.text?.toString().orEmpty(),
                        contentDesc = node.contentDescription?.toString().orEmpty(),
                        resourceId = node.viewIdResourceName?.toString().orEmpty(),
                        packageName = packageName,
                        bounds = bounds,
                        clickable = node.isClickable,
                        longClickable = node.isLongClickable,
                        scrollable = node.isScrollable,
                        editable = node.isEditable || className.contains("EditText", ignoreCase = true),
                        checkable = node.isCheckable,
                        checked = node.isChecked,
                        enabled = node.isEnabled,
                        focusable = node.isFocusable,
                        focused = node.isFocused,
                        selected = node.isSelected,
                        password = node.isPassword,
                    )
                }
                val childCount = node.childCount
                for (i in 0 until childCount) {
                    if (visited >= WechatA11yTreeBuilder.MAX_VISITED) break
                    val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                    visit(child, depth + 1)
                }
            }
        }
        runCatching { visit(root, 0) }
        if (rawNodes.isEmpty()) {
            return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_WITHHELD,
                "微信界面未返回可用节点（空树，可能命中微信版本限制；reason=wechat_a11y_withheld）。",
            )
        }
        val snapshot = WechatA11yTreeBuilder.build(rawNodes, rotation = 0, rawVisited = visited)
        if (snapshot == null || snapshot.nodes.isEmpty()) {
            return WechatA11yCapture.Failure(
                WechatA11ySettings.REASON_WITHHELD,
                "微信界面未返回可用节点（空树，可能命中微信版本限制；reason=wechat_a11y_withheld）。",
            )
        }
        return WechatA11yCapture.Success(snapshot, visited)
    }

    private fun queryWechatVersion(service: SelectToSpeakService): String? = runCatching {
        @Suppress("DEPRECATION")
        service.packageManager.getPackageInfo(WechatA11ySettings.WECHAT_PACKAGE, 0).versionName
    }.getOrNull()
}