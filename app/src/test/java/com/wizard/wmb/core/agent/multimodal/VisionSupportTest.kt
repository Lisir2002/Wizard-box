package com.wizard.wmb.core.agent.multimodal

import com.wizard.wmb.core.model.AiProtocol
import com.wizard.wmb.core.model.AiProvider
import com.wizard.wmb.core.model.ChatAttachment
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatRole
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class VisionSupportTest {

    private val provider = AiProvider(
        id = "p1",
        name = "测试供应商",
        protocol = AiProtocol.OpenAi,
        baseUrl = "https://example.com",
        apiKey = "",
    )

    @Before
    fun setUp() = VisionSupport.reset()

    @After
    fun tearDown() = VisionSupport.reset()

    @Test
    fun `未登记时工具不拒绝`() {
        VisionSupport.setCurrent(provider, "text-only")
        assertNull(VisionSupport.currentToolRefusal())
        assertFalse(VisionSupport.isCurrentUnsupported())
    }

    @Test
    fun `上游拒绝图片后登记为不支持并生成用户提示`() {
        VisionSupport.setCurrent(provider, "text-only")
        VisionSupport.markUnsupported(provider.id, "text-only")
        assertTrue(VisionSupport.isCurrentUnsupported())
        val message = VisionSupport.userMessage(provider.name, "text-only", "model does not support image input")
        assertTrue(message.startsWith(VisionSupport.REFUSAL_PREFIX))
        assertTrue(message.contains("测试供应商 / text-only"))
        assertTrue(message.contains("不会改用 OCR"))
        val refusal = VisionSupport.currentToolRefusal()
        assertNotNull(refusal)
        assertTrue(refusal!!.contains("请把这条原因直接告诉用户"))
        assertTrue(VisionSupport.isRefusal(refusal))
    }

    @Test
    fun `不同模型互不影响且成功请求可解除标记`() {
        VisionSupport.markUnsupported(provider.id, "text-only")
        assertTrue(VisionSupport.isUnsupported(provider.id, "text-only"))
        assertFalse(VisionSupport.isUnsupported(provider.id, "vision-model"))
        VisionSupport.setCurrent(provider, "vision-model")
        assertFalse(VisionSupport.isCurrentUnsupported())
        VisionSupport.markSupported(provider.id, "text-only")
        assertFalse(VisionSupport.isUnsupported(provider.id, "text-only"))
    }

    @Test
    fun `能力拒绝文本归类为不支持多模态`() {
        val plain = MediaErrorClassifier.classify(400, "This model does not support image input", null)
        assertEquals(MediaErrorKind.UnsupportedMedia, plain.kind)
        val chinese = MediaErrorClassifier.classify(400, "该模型不支持图片输入", null)
        assertEquals(MediaErrorKind.UnsupportedMedia, chinese.kind)
        // 合规性拒绝仍优先，不误判为能力缺失
        val tooLarge = MediaErrorClassifier.classify(400, "image exceeds maximum size limit", null)
        assertEquals(MediaErrorKind.InvalidRequest, tooLarge.kind)
    }

    @Test
    fun `模型不支持看图时图片预算只保留占位说明不编码`() {
        val message = ChatMessage(
            id = "m1",
            role = ChatRole.User,
            text = "帮我看看这张图",
            attachments = listOf(
                ChatAttachment(id = "a1", originalName = "shot.png", mainType = "image", mime = "image/png", size = 10L, status = "understandable"),
            ),
        )
        var encoded = 0
        val note = VisionSupport.userMessage(provider.name, "text-only")
        val plan = ImageBudget.plan(listOf(message), visionBlockedNote = note) { encoded += 1; null }
        assertEquals(0, encoded)
        assertTrue(plan.keptByMessage.isEmpty())
        assertEquals(note, plan.degradedNotes["m1"])
    }
}