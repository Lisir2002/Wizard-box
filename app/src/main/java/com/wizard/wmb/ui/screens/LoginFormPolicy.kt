package com.wizard.wmb.ui.screens

/** 登录表单字段：用于把校验错误定位到具体输入框 */
internal enum class LoginField { Email, Password }

/** 一条表单校验结果：错误文案 + 需要标红的字段 */
internal data class LoginValidation(val field: LoginField, val message: String)

/** 软键盘动作：邮箱下一步、密码完成 */
internal enum class LoginImeAction { Next, Done }

/**
 * 登录页纯表单规则：与 AuthViewModel / Compose 解耦，可在 JVM 单测直接覆盖。
 * 只负责输入校验、按钮可用性与 IME 动作序列；真正的登录请求仍走 AuthViewModel。
 */
internal object LoginFormPolicy {

    fun validate(email: String, password: String): LoginValidation? {
        val mail = email.trim()
        if (mail.isEmpty()) return LoginValidation(LoginField.Email, "请输入邮箱")
        val at = mail.indexOf('@')
        val domain = if (at > 0) mail.substring(at + 1) else ""
        if (at <= 0 || at == mail.lastIndex || domain.isBlank() || domain.contains(' ') || mail.contains(' ')) {
            return LoginValidation(LoginField.Email, "邮箱格式不正确，请检查后重试")
        }
        if (password.isEmpty()) return LoginValidation(LoginField.Password, "请输入密码")
        return null
    }

    /** 两个输入框都有内容（格式错误留给提交或 IME 完成时提示，避免边输边红） */
    fun inputsPresent(email: String, password: String): Boolean = email.isNotBlank() && password.isNotEmpty()

    /** 登录按钮是否可点：非进行中且输入完整 */
    fun canSubmit(email: String, password: String, busy: Boolean): Boolean =
        !busy && inputsPresent(email, password)

    /** 密码框回车/完成是否可直接发起登录（进行中不重复提交） */
    fun canSubmitByIme(email: String, password: String, busy: Boolean): Boolean =
        canSubmit(email, password, busy) && validate(email, password) == null

    fun imeAction(field: LoginField): LoginImeAction =
        if (field == LoginField.Email) LoginImeAction.Next else LoginImeAction.Done

    /** 校验失败后焦点该回到哪：优先出错字段 */
    fun focusTarget(validation: LoginValidation): LoginField = validation.field
}
