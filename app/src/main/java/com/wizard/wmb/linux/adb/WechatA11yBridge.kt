package com.wizard.wmb.linux.adb

import android.graphics.Rect
import android.os.Bundle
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

/** 无障碍 ACTION_PASTE 执行结果：只含结果与原因码，不含界面正文。 */
data class AccessibilityPasteOutcome(
    val ok: Boolean,
    val reason: String = "",
    val detail: String = "",
)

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

    /**
     * 尝试对当前窗口的可编辑节点执行 Accessibility ACTION_PASTE（微信复用同一内置无障碍服务）。
     * replace=true 时先对节点执行 ACTION_SET_SELECTION 全选，再粘贴覆盖；只返回结果与原因码，不返回界面正文。
     */
    fun pasteFocusedEditable(replace: Boolean): AccessibilityPasteOutcome {
        val service = serviceRef?.get()
            ?: return AccessibilityPasteOutcome(false, "accessibility_not_connected", "无障碍服务尚未连接")
        if (Looper.myLooper() == Looper.getMainLooper()) return pasteFocusedOnMain(service, replace)
        val latch = CountDownLatch(1)
        var result = AccessibilityPasteOutcome(false, "accessibility_timeout", "等待无障碍主线程超时")
        val posted = mainHandler.post {
            try {
                result = pasteFocusedOnMain(service, replace)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return AccessibilityPasteOutcome(false, "accessibility_post_failed", "无法调度无障碍操作")
        return if (latch.await(3, TimeUnit.SECONDS)) result
        else AccessibilityPasteOutcome(false, "accessibility_timeout", "等待无障碍操作超时")
    }

    private fun pasteFocusedOnMain(service: SelectToSpeakService, replace: Boolean): AccessibilityPasteOutcome {
        val root = runCatching { service.captureRootForBridge() }.getOrNull()
            ?: return AccessibilityPasteOutcome(false, "accessibility_no_root", "当前窗口根节点为空")
        val target = findEditableTargetForPaste(root)
            ?: return AccessibilityPasteOutcome(false, "accessibility_no_editable", "当前窗口没有可编辑输入框")
        if (replace) {
            val currentLen = runCatching { target.text?.length ?: 0 }.getOrDefault(0)
            if (currentLen > 0) {
                val args = Bundle()
                args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, currentLen)
                val selected = runCatching {
                    target.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, args)
                }.getOrDefault(false)
                if (!selected) {
                    return AccessibilityPasteOutcome(false, "accessibility_select_all_failed", "输入框不支持无障碍全选")
                }
            }
        }
        val focused = runCatching { target.isFocused }.getOrDefault(false)
        if (!focused) {
            val focusedOk = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }.getOrDefault(false)
            if (!focusedOk) {
                return AccessibilityPasteOutcome(false, "accessibility_focus_failed", "无法聚焦输入框")
            }
        }
        val pasted = runCatching { target.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
        return if (pasted) AccessibilityPasteOutcome(true, "ok", "ACTION_PASTE 已执行")
        else AccessibilityPasteOutcome(false, "accessibility_paste_false", "节点未接受 ACTION_PASTE")
    }

    private fun findEditableTargetForPaste(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var fallback: AccessibilityNodeInfo? = null
        var visited = 0
        fun visit(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
            if (depth > 60 || visited >= 2500) return null
            visited++
            val className = runCatching { node.className?.toString().orEmpty() }.getOrDefault("")
            val editable = runCatching { node.isEditable }.getOrDefault(false) ||
                className.contains("EditText", ignoreCase = true) ||
                className.contains("TextInput", ignoreCase = true)
            if (editable && runCatching { node.isEnabled }.getOrDefault(true)) {
                if (runCatching { node.isFocused }.getOrDefault(false)) return node
                if (fallback == null) fallback = node
            }
            val count = runCatching { node.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
                val found = visit(child, depth + 1)
                if (found != null) return found
            }
            return null
        }
        return visit(root, 0) ?: fallback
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