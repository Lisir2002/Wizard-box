package com.wizard.wmb.linux.adb

import android.graphics.Color
import android.graphics.Typeface
import android.inputmethodservice.InputMethodService
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 内置自动化输入法：只在用户授权“可操作屏幕”期间被临时切换为默认输入法，
 * 用来向目标输入框提交 Unicode 文本、清空输入框和执行编辑器动作（搜索/发送/完成等）。
 *
 * 它不主动弹出键盘视图（[onEvaluateInputViewShown] 返回 false），避免输入时软键盘顶起页面改变截图与坐标。
 * 输入通过 [WizardImeBridge] 下发的随机 token 校验，会话结束、断开连接、关闭开关或进程重启后立即失效。
 */
class WizardInputMethodService : InputMethodService() {

    override fun onCreate() {
        super.onCreate()
        WizardImeBridge.attach(this)
    }

    override fun onDestroy() {
        WizardImeBridge.markEditorConnected(false)
        WizardImeBridge.detach(this)
        super.onDestroy()
    }

    override fun onEvaluateInputViewShown(): Boolean = false

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // 记录系统已分发的输入连接：切换输入法后需要等待这一状态就绪再提交文本
        WizardImeBridge.markEditorConnected(currentInputConnection != null)
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        WizardImeBridge.markEditorConnected(currentInputConnection != null)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        WizardImeBridge.markEditorConnected(false)
    }

    override fun onCreateInputView(): View {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.rgb(242, 242, 247))
        }
        root.addView(TextView(this).apply {
            text = "Wizard 自动化输入"
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.rgb(28, 28, 30))
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "当前对话临时接管文字输入，结束后自动恢复原输入法"
            textSize = 11f
            setTextColor(Color.rgb(99, 99, 102))
            gravity = Gravity.CENTER
        })
        return root
    }

    /**
     * 在当前焦点输入框上执行一次输入。返回 (是否成功, 失败原因)。
     * 必须在主线程调用（广播接收器默认在主线程）。
     */
    fun commitInput(text: String?, clear: Boolean, editorAction: Int?): Pair<Boolean, String> {
        val ic = currentInputConnection
        if (ic == null) {
            WizardImeBridge.markEditorConnected(false)
            return false to "当前没有可输入的焦点，请先点击输入框"
        }
        WizardImeBridge.markEditorConnected(true)
        if (text.isNullOrEmpty() && !clear && editorAction == null) {
            return false to "没有要执行的输入内容"
        }
        var ok = true
        ic.beginBatchEdit()
        try {
            if (clear) {
                val before = ic.getTextBeforeCursor(5000, 0)?.length ?: 0
                val after = ic.getTextAfterCursor(5000, 0)?.length ?: 0
                if (before > 0 || after > 0) {
                    ok = ic.deleteSurroundingText(before, after)
                }
            }
            if (!text.isNullOrEmpty()) {
                ok = ic.commitText(text, 1) && ok
            }
            if (editorAction != null && editorAction in 0..20) {
                // 优先触发输入框自身声明的编辑器动作（如发送/搜索），没有声明时再使用调用方指定的动作
                val fieldAction = currentInputEditorInfo?.imeOptions
                    ?.and(EditorInfo.IME_MASK_ACTION)
                    ?.takeIf { it in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS }
                val effective = fieldAction ?: editorAction
                if (!ic.performEditorAction(effective)) {
                    // 少数输入框不接受编辑器动作，回退为回车键
                    ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER))
                    ic.sendKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER))
                }
            }
        } catch (t: Throwable) {
            return false to "输入失败：${t.message ?: t.javaClass.simpleName}"
        } finally {
            runCatching { ic.endBatchEdit() }
        }
        return if (ok) true to "ok" else false to "目标输入框拒绝了本次输入"
    }

    /** 仅用于提示当前服务已绑定（调试/状态展示）。 */
    fun hasConnectedEditor(): Boolean = currentInputConnection != null

}