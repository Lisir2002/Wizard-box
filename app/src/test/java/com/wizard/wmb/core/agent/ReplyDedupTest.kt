package com.wizard.wmb.core.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyDedupTest {
    @Test
    fun 正式回复与中间回复大段相同视为重复() {
        val mid = "PHP 博客已部署完成，手机访问地址：http://127.0.0.1:41149，虚拟机内服务端口为 80，页面与数据库均已验证正常。"
        val final = "PHP 博客已部署完成，手机访问地址：http://127.0.0.1:41149，虚拟机内服务端口为 80，页面与数据库均已验证正常。"
        assertTrue(ReplyDedup.isDuplicateIntermediate(mid, final))
        assertTrue(ReplyDedup.isDuplicateIntermediate(mid, mid + "\n\n如需修改页面内容可以继续告诉我。"))
    }

    @Test
    fun 简短进度或不同内容不误判为重复() {
        assertFalse(ReplyDedup.isDuplicateIntermediate("正在启动 MariaDB……", "服务已启动完成，手机访问地址：http://127.0.0.1:41149。"))
        assertFalse(ReplyDedup.isDuplicateIntermediate(
            "先说一个与最终结论完全无关的细节说明，用来测试较长文本不会因长度被误判成重复内容。",
            "最终结论完全不同：端口 80 已映射到 http://127.0.0.1:41149，数据库和页面都正常。",
        ))
    }
}
