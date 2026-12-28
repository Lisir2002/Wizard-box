package com.wizard.wmb.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 登录表单纯规则单测（不依赖 AuthViewModel / Compose）：
 * 校验定位、按钮可用性、IME 动作链与提交门槛。
 */
class LoginFormPolicyTest {

    @Test
    fun 邮箱密码为空时分别定位到对应字段() {
        val blankEmail = LoginFormPolicy.validate("   ", "secret")
        assertNotNull(blankEmail)
        assertEquals(LoginField.Email, blankEmail!!.field)

        val blankPassword = LoginFormPolicy.validate("me@example.com", "")
        assertNotNull(blankPassword)
        assertEquals(LoginField.Password, blankPassword!!.field)
    }

    @Test
    fun 邮箱格式错误提示邮箱字段() {
        for (bad in listOf("abc", "@example.com", "me@", "me @example.com", "me@exa mple.com")) {
            val result = LoginFormPolicy.validate(bad, "secret")
            assertNotNull("应判为非法邮箱：$bad", result)
            assertEquals("非法邮箱 $bad 应定位到邮箱字段", LoginField.Email, result!!.field)
        }
        assertNull(LoginFormPolicy.validate("  me@example.com  ", "secret"))
    }

    @Test
    fun 按钮与输入完整度和进行中状态联动() {
        assertFalse(LoginFormPolicy.canSubmit("", "", busy = false))
        assertFalse(LoginFormPolicy.canSubmit("me@example.com", "", busy = false))
        assertTrue(LoginFormPolicy.canSubmit("me@example.com", "secret", busy = false))
        assertFalse(LoginFormPolicy.canSubmit("me@example.com", "secret", busy = true))
    }

    @Test
    fun ime完成仅在格式合法且非进行中时允许提交() {
        assertFalse(LoginFormPolicy.canSubmitByIme("abc", "secret", busy = false))
        assertFalse(LoginFormPolicy.canSubmitByIme("me@example.com", "secret", busy = true))
        assertTrue(LoginFormPolicy.canSubmitByIme("me@example.com", "secret", busy = false))
    }

    @Test
    fun ime动作序列为邮箱下一步密码完成() {
        assertEquals(LoginImeAction.Next, LoginFormPolicy.imeAction(LoginField.Email))
        assertEquals(LoginImeAction.Done, LoginFormPolicy.imeAction(LoginField.Password))
    }

    @Test
    fun 校验失败后焦点回到出错字段() {
        val emailError = LoginFormPolicy.validate("bad", "pw")!!
        val pwError = LoginFormPolicy.validate("me@example.com", "")!!
        assertEquals(LoginField.Email, LoginFormPolicy.focusTarget(emailError))
        assertEquals(LoginField.Password, LoginFormPolicy.focusTarget(pwError))
    }
}
