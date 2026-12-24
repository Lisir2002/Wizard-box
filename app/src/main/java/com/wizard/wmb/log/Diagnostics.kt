package com.wizard.wmb.log

import android.content.Context

/**
 * 旧诊断入口：保留调用点不变，实际转发到全局日志门面。
 */
object Diagnostics {

    fun init(context: Context) {
        WizardLogger.init(context)
    }

    fun note(tag: String, message: String) {
        WizardLogger.w(tag, message)
    }

    fun lines(): List<String> = WizardLogger.snapshot().map { it.line() }
}
