package com.wizard.wmb.apple

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 解析 iOS `.GlobalPreferences.plist` / 外观模式 plist 的二进制与 XML 样本。 */
class GuestAppearanceParseTest {

    private fun lookup(base64: String, key: String): Any? {
        val type = Class.forName("com.wizard.wmb.idroid.GuestAppearance")
        val method = type.getDeclaredMethod("lookup", ByteArray::class.java, String::class.java)
        method.isAccessible = true
        return method.invoke(null, Base64.getDecoder().decode(base64), key)
    }

    @Test
    fun 二进制全局偏好能读出深色外观() {
        val dark = "YnBsaXN0MDDSAQIDBF8QE0FwcGxlSW50ZXJmYWNlU3R5bGVbQXBwbGVMb2NhbGVURGFya1Vlbl9VUwgNIy80AAAAAAAAAQEAAAAAAAAABQAAAAAAAAAAAAAAAAAAADo="
        assertEquals("Dark", lookup(dark, "AppleInterfaceStyle"))
        val light = "YnBsaXN0MDDRAQJbQXBwbGVMb2NhbGVVemhfQ04ICxcAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAHQ=="
        assertNull("浅色偏好不含 AppleInterfaceStyle", lookup(light, "AppleInterfaceStyle"))
    }

    @Test
    fun UI风格模式plist的整数取值可读() {
        val dark = "YnBsaXN0MDDRAQJfEBZVc2VySW50ZXJmYWNlU3R5bGVNb2RlEAIICyQAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAJg=="
        assertEquals(2L, lookup(dark, "UserInterfaceStyleMode"))
        val light = "YnBsaXN0MDDRAQJfEBZVc2VySW50ZXJmYWNlU3R5bGVNb2RlEAEICyQAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAJg=="
        assertEquals(1L, lookup(light, "UserInterfaceStyleMode"))
        val autoDark = "YnBsaXN0MDDSAQIDBF8QF01vc3RSZWNlbnRBdXRvbWF0aWNNb2RlXxAWVXNlckludGVyZmFjZVN0eWxlTW9kZRACEAAIDSdAQgAAAAAAAAEBAAAAAAAAAAUAAAAAAAAAAAAAAAAAAABE"
        assertEquals(0L, lookup(autoDark, "UserInterfaceStyleMode"))
        assertEquals(2L, lookup(autoDark, "MostRecentAutomaticMode"))
    }

    @Test
    fun XML偏好也能读出字符串值() {
        val xml = "PD94bWwgdmVyc2lvbj0iMS4wIiBlbmNvZGluZz0iVVRGLTgiPz4KPHBsaXN0IHZlcnNpb249IjEuMCI+PGRpY3Q+PGtleT5BcHBsZUludGVyZmFjZVN0eWxlPC9rZXk+PHN0cmluZz5EYXJrPC9zdHJpbmc+PC9kaWN0PjwvcGxpc3Q+"
        assertEquals("Dark", lookup(xml, "AppleInterfaceStyle"))
        assertNull(lookup(xml, "AppleLocale"))
    }
}
