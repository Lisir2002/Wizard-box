package com.google.android.accessibility.selecttospeak

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.wizard.wmb.linux.adb.WechatA11yBridge

/**
 * 微信兼容界面读取服务：
 * - 类名/包名保持系统同名的 `com.google.android.accessibility.selecttospeak.SelectToSpeakService`，
 *   仅用于让微信 8.0.52～8.0.80 将本应用识别为读屏类无障碍服务，从而允许读取窗口节点；
 * - 与 App 同进程、不声明独立 process；配置 XML 仅监听 `com.tencent.mm`；
 * - 只通过 [WechatA11yBridge] 向本应用暴露当前窗口节点快照，不自行上传或持久化任何界面内容。
 */
class SelectToSpeakService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        WechatA11yBridge.onServiceConnected(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        WechatA11yBridge.onAccessibilityEvent(event?.packageName?.toString(), this)
    }

    override fun onInterrupt() {
        // 微信兼容读取不执行朗读/手势打断，仅维护节点读取能力。
    }

    override fun onUnbind(intent: Intent?): Boolean {
        WechatA11yBridge.onServiceDestroyed(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        WechatA11yBridge.onServiceDestroyed(this)
        super.onDestroy()
    }

    /** 由进程内桥在主线程读取当前活动窗口根节点。 */
    internal fun captureRootForBridge(): AccessibilityNodeInfo? = rootInActiveWindow
}
