package com.wizard.wmb.ui.screens.profile

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 关于页内容与边界单测：
 * 1) 只保留品牌/构建/致谢/合规/开源链接，不回到运行态或账号信息；
 * 2) 不依赖 ProfileViewModel，也不使用 3D/2D 墨墨萌宠；
 * 3) 长按复制的版本信息字段完整，链接全部 https。
 */
class AboutContentTest {

    private fun source(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.first { it.exists() }.readText()
    }

    @Test
    fun 关于页源码不包含运行态账号线路与内核状态() {
        val src = source("src/main/java/com/wizard/wmb/ui/screens/profile/AboutScreen.kt")
        val banned = listOf(
            "ProfileViewModel",
            "kernelStatus",
            "kernelStatusText",
            "lineName",
            "节点数量",
            "门户线路",
            "内核组件",
            "套餐",
            "用户",
            "state.nodes",
            "momo_3d",
            "Momo",
            "墨墨",
        )
        for (word in banned) {
            assertFalse("关于页不应再出现：$word", src.contains(word))
        }
        assertTrue("关于页应使用应用图标作为主视觉", src.contains("R.drawable.ic_momo_avatar"))
        assertTrue("关于页应保留检查更新入口", src.contains("检查更新"))
        assertTrue("关于页应保留长按复制", src.contains("combinedClickable"))
        assertTrue("关于页应保留品牌故事折叠", src.contains("ExpandableCard"))
        assertTrue("关于页应保留组件致谢折叠", src.contains("组件致谢"))
    }

    @Test
    fun 关于页文案覆盖品牌构建致谢合规与开源() {
        assertTrue(AboutContent.storyParagraphs.isNotEmpty())
        assertTrue(AboutContent.principles.isNotEmpty())
        assertTrue(AboutContent.credits.any { it.title.contains("mihomo") })
        assertTrue(AboutContent.credits.any { it.title.contains("开源字体") })
        assertTrue(AboutContent.privacyPoints.isNotEmpty())
        assertTrue(AboutContent.LEGAL_NOTE.isNotBlank())
        assertTrue(AboutContent.links.isNotEmpty())
        assertTrue(AboutContent.links.all { it.url.startsWith("https://") })
        assertTrue(AboutContent.links.any { it.url.endsWith("/Wizard-box") })
        assertTrue(AboutContent.links.any { it.url.endsWith("/issues") })
        assertTrue(AboutContent.links.any { it.url.endsWith("THIRD_PARTY_NOTICES.md") })
    }

    @Test
    fun 长按复制包含版本号构建号构建时间且无运行态信息() {
        val text = AboutContent.copyText("1.2.3", 42, "2026-12-29 01:00")
        assertTrue(text.contains("1.2.3"))
        assertTrue(text.contains("42"))
        assertTrue(text.contains("2026-12-29 01:00"))
        assertFalse(text.contains("节点"))
        assertFalse(text.contains("线路"))
    }
}
