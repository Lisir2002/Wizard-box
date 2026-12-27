package com.wizard.wmb.ui.vm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ChatOpIdentityTest {

    @Test
    fun 不同外层调用的内部操作ID不会重名() {
        assertNotEquals(innerOpId("call-a", 1), innerOpId("call-b", 1))
        assertNotEquals(innerOpId("call-a", 1), innerOpId("call-b", 2))
        assertEquals("call-a-inner-1", innerOpId("call-a", 1))
    }

    @Test
    fun 搜索与网页工具在界面记录中保留完整证据清单() {
        assertEquals(16_000, innerOpOutputLimit("web_search", false))
        assertEquals(16_000, innerOpOutputLimit("todo", false))
        assertEquals(16_000, innerOpOutputLimit("web_fetch", false))
        assertEquals(400, innerOpOutputLimit("read_file", false))
        assertEquals(2_000, innerOpOutputLimit("web_search", true))
    }
}