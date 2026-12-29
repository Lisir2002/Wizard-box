package com.wizard.wmb.ui.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkingHeaderLabelTest {
    @Test
    fun 首包未到达时显示等待模型响应而不是思考过程() {
        assertEquals("等待模型响应", thinkingHeaderTitle(streaming = true, text = ""))
        assertEquals("等待模型响应", thinkingHeaderTitle(streaming = true, text = "   "))
        assertEquals("思考过程", thinkingHeaderTitle(streaming = true, text = "先查一下"))
        assertEquals("思考过程", thinkingHeaderTitle(streaming = false, text = ""))
    }
}
