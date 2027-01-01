package com.wizard.wmb.apple

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Test

/** 验证外观偏好同步：同长度/同 mtime 原子替换、优先级、自动模式与缺失文件。 */
class GuestAppearanceSyncTest {

    private val darkGlobal = "YnBsaXN0MDDSAQIDBF8QE0FwcGxlSW50ZXJmYWNlU3R5bGVbQXBwbGVMb2NhbGVURGFya1Vlbl9VUwgNIy80AAAAAAAAAQEAAAAAAAAABQAAAAAAAAAAAAAAAAAAADo="
    private val lightGlobal = "YnBsaXN0MDDRAQJbQXBwbGVMb2NhbGVVemhfQ04ICxcAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAHQ=="
    private val styleDark = "YnBsaXN0MDDRAQJfEBZVc2VySW50ZXJmYWNlU3R5bGVNb2RlEAIICyQAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAJg=="
    private val styleLight = "YnBsaXN0MDDRAQJfEBZVc2VySW50ZXJmYWNlU3R5bGVNb2RlEAEICyQAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAJg=="
    private val styleAutoDark = "YnBsaXN0MDDSAQIDBF8QF01vc3RSZWNlbnRBdXRvbWF0aWNNb2RlXxAWVXNlckludGVyZmFjZVN0eWxlTW9kZRACEAAIDSdAQgAAAAAAAAEBAAAAAAAAAAUAAAAAAAAAAAAAAAAAAABE"
    private val styleAutoLight = "YnBsaXN0MDDSAQIDBF8QF01vc3RSZWNlbnRBdXRvbWF0aWNNb2RlXxAWVXNlckludGVyZmFjZVN0eWxlTW9kZRABEAAIDSdAQgAAAAAAAAEBAAAAAAAAAAUAAAAAAAAAAAAAAAAAAABE"
    private val lightExplicit = "YnBsaXN0MDDRAQJfEBNBcHBsZUludGVyZmFjZVN0eWxlVUxpZ2h0CAshAAAAAAAAAQEAAAAAAAAAAwAAAAAAAAAAAAAAAAAAACc="
    private val managedDark = "YnBsaXN0MDDRAQJfEBNBcHBsZUludGVyZmFjZVN0eWxlVERhcmsICyEAAAAAAAABAQAAAAAAAAADAAAAAAAAAAAAAAAAAAAAJg=="
    private val xmlDark = "PD94bWwgdmVyc2lvbj0iMS4wIiBlbmNvZGluZz0iVVRGLTgiPz4KPHBsaXN0IHZlcnNpb249IjEuMCI+PGRpY3Q+PGtleT5BcHBsZUludGVyZmFjZVN0eWxlPC9rZXk+PHN0cmluZz5EYXJrPC9zdHJpbmc+PC9kaWN0PjwvcGxpc3Q+"

    private fun bytes(s: String) = Base64.getDecoder().decode(s)

    private fun readDirectory(home: File): Boolean? {
        val type = Class.forName("com.wizard.wmb.idroid.GuestAppearance")
        val method = type.getDeclaredMethod("readDirectory", File::class.java)
        method.isAccessible = true
        return method.invoke(null, home) as Boolean?
    }

    private fun prefs(home: File) = File(home, "root/private/var/mobile/Library/Preferences").apply { mkdirs() }
    private fun globalFile(home: File) = File(prefs(home), ".GlobalPreferences.plist")
    private fun styleFile(home: File) = File(prefs(home), "com.apple.uikitservices.userInterfaceStyleMode.plist")
    private fun managedFile(home: File) =
        File(home, "root/private/var/Managed Preferences/mobile/.GlobalPreferences.plist")

    /** 模拟 iOS 常见的原子替换，并可强制保持同样的 mtime（秒级时间戳或保留时间戳）。 */
    private fun atomicWrite(target: File, data: ByteArray, stamp: Long? = null) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(data)
        Files.move(tmp.toPath(), target.toPath(),
            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        if (stamp != null) target.setLastModified(stamp)
    }

    @Test
    fun 同长度同mtime的连续深浅切换每次都能读到() {
        val home = Files.createTempDirectory("appearance-sync").toFile()
        val stamp = 1_700_000_000_000L
        atomicWrite(globalFile(home), bytes(lightGlobal), stamp)
        atomicWrite(styleFile(home), bytes(styleLight), stamp)
        assertEquals("初始浅色", false, readDirectory(home))

        // style 的 1↔2 字节长度同为 73；故意保持同一个 mtime，旧的长度+mtime 缓存会永远停在浅色。
        atomicWrite(styleFile(home), bytes(styleDark), stamp)
        assertEquals("同长度同 mtime 切换到深色", true, readDirectory(home))
        atomicWrite(styleFile(home), bytes(styleLight), stamp)
        assertEquals("再切回浅色", false, readDirectory(home))
        atomicWrite(styleFile(home), bytes(styleDark), stamp)
        assertEquals("连续切换后仍是深色", true, readDirectory(home))
        atomicWrite(styleFile(home), bytes(styleLight), stamp)
        assertEquals("连续切换后仍是浅色", false, readDirectory(home))
    }

    @Test
    fun 全局偏好滞后或被原子替换时以模式文件为准() {
        val home = Files.createTempDirectory("appearance-sync").toFile()
        // 全局偏好还是浅色（无键），模式文件已是深色：必须立即深色。
        atomicWrite(globalFile(home), bytes(lightGlobal), 2000L)
        atomicWrite(styleFile(home), bytes(styleDark), 1000L)
        assertEquals(true, readDirectory(home))

        // 全局偏好残留旧的 Dark，但模式文件更新为浅色：按用户当前选择浅色。
        atomicWrite(globalFile(home), bytes(darkGlobal), 1000L)
        atomicWrite(styleFile(home), bytes(styleLight), 2000L)
        assertEquals(false, readDirectory(home))

        // 控制中心等更新的显式 AppleInterfaceStyle 写入可以覆盖较旧的模式文件。
        atomicWrite(globalFile(home), bytes(darkGlobal), 3000L)
        atomicWrite(styleFile(home), bytes(styleLight), 2000L)
        assertEquals(true, readDirectory(home))

        // 显式 Light 字符串同样生效。
        atomicWrite(globalFile(home), bytes(lightExplicit), 4000L)
        atomicWrite(styleFile(home), bytes(styleDark), 3000L)
        assertEquals(false, readDirectory(home))
    }

    @Test
    fun 自动模式根据当前生效外观与最近自动模式判断() {
        val home = Files.createTempDirectory("appearance-sync").toFile()
        atomicWrite(globalFile(home), bytes(lightGlobal), 1000L)
        atomicWrite(styleFile(home), bytes(styleAutoDark), 2000L)
        assertEquals("自动模式夜间深色", true, readDirectory(home))

        atomicWrite(styleFile(home), bytes(styleAutoLight), 3000L)
        assertEquals("自动模式白天浅色", false, readDirectory(home))

        atomicWrite(globalFile(home), bytes(darkGlobal), 4000L)
        atomicWrite(styleFile(home), bytes(styleAutoLight), 3000L)
        assertEquals("全局显式深色更新", true, readDirectory(home))
    }

    @Test
    fun 文件缺失损坏与管理偏好不会给出错误外观() {
        val home = Files.createTempDirectory("appearance-sync").toFile()
        assertEquals("没有任何偏好的启动初期不猜测主题", null, readDirectory(home))

        // 只有模式文件。
        atomicWrite(styleFile(home), bytes(styleDark), 1000L)
        assertEquals(true, readDirectory(home))
        styleFile(home).delete()
        assertEquals(null, readDirectory(home))

        // 半截二进制（正好是访问中部/替换期间）视为无效，不能误判为浅色或深色。
        atomicWrite(styleFile(home), bytes(styleDark).copyOf(20), 1000L)
        assertEquals(null, readDirectory(home))
        atomicWrite(styleFile(home), bytes(styleDark).copyOf(50), 1000L)
        assertEquals(null, readDirectory(home))
        styleFile(home).delete()

        // 只有全局偏好：无键浅色，XML Dark 也识别。
        atomicWrite(globalFile(home), bytes(lightGlobal), 1000L)
        assertEquals(false, readDirectory(home))
        atomicWrite(globalFile(home), bytes(xmlDark), 1000L)
        assertEquals(true, readDirectory(home))
        globalFile(home).delete()

        // 托管偏好只在用户偏好与模式文件都没有时兜底。
        atomicWrite(managedFile(home), bytes(managedDark), 1000L)
        assertEquals(true, readDirectory(home))
        atomicWrite(globalFile(home), bytes(lightGlobal), 2000L)
        assertEquals(false, readDirectory(home))
    }
}
