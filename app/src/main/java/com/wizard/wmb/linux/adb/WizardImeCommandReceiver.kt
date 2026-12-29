package com.wizard.wmb.linux.adb

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 接收来自本机 adb shell 的显式广播（`am broadcast -a ... -n ...`），把文本/清空/编辑器动作
 * 交给当前绑定的 [WizardInputMethodService]。广播是导出的，但必须携带 [WizardImeBridge] 在
 * 可操作会话期间下发的一次性随机 token，否则直接拒绝并把 resultCode 设为 0。
 */
class WizardImeCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AdbProtocol.ACTION_IME_INPUT) {
            setResultCode(0)
            return
        }
        if (!WizardImeBridge.authorize(intent.getStringExtra(EXTRA_TOKEN))) {
            WizardImeBridge.markResult(false, "输入会话已结束或令牌无效")
            setResultCode(0)
            return
        }
        val b64 = intent.getStringExtra(EXTRA_B64).orEmpty()
        val text = if (b64.isEmpty()) null else ScreenTextInput.decodeBase64(b64)
        if (b64.isNotEmpty() && text == null) {
            WizardImeBridge.markResult(false, "输入文本编码无效")
            setResultCode(0)
            return
        }
        val clear = intent.getBooleanExtra(EXTRA_CLEAR, false)
        val action = if (intent.hasExtra(EXTRA_ACTION)) {
            intent.getIntExtra(EXTRA_ACTION, 0).takeIf { it in 0..20 }
        } else {
            null
        }
        if (text.isNullOrEmpty() && !clear && action == null) {
            WizardImeBridge.markResult(false, "没有要执行的输入内容")
            setResultCode(0)
            return
        }
        val service = WizardImeBridge.currentService()
        if (service == null) {
            WizardImeBridge.markResult(false, "输入法服务尚未就绪，请稍后重试")
            setResultCode(0)
            return
        }
        val (ok, message) = service.commitInput(text, clear, action)
        WizardImeBridge.markResult(ok, message)
        setResultCode(if (ok) 1 else 0)
    }

    companion object {
        const val EXTRA_TOKEN = "token"
        const val EXTRA_B64 = "b64"
        const val EXTRA_CLEAR = "clear"
        const val EXTRA_ACTION = "action"
    }
}