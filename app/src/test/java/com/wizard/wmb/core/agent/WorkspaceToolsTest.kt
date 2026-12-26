package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceToolsTest {

    @Test
    fun 提问工具校验问题数量与选项规则() {
        val valid = JSONArray()
            .put(
                JSONObject().put("question", "选择哪种实现？")
                    .put("options", JSONArray()
                        .put(JSONObject().put("label", "方案 A").put("description", "改动小"))
                        .put(JSONObject().put("label", "方案 B").put("description", "更通用"))),
            )
            .put(JSONObject().put("question", "还需要哪些平台？").put("multiSelect", true)
                .put("options", JSONArray()
                    .put(JSONObject().put("label", "Android"))
                    .put(JSONObject().put("label", "iOS"))))
        val (parsed, error) = AskUser.parseQuestions(valid)
        assertNull(error)
        assertEquals(2, parsed!!.size)
        assertEquals("问题 1", parsed[0].header)
        assertEquals(2, parsed[0].options.size)
        assertFalse(parsed[0].multiSelect)
        assertTrue(parsed[1].multiSelect)

        val freeText = JSONArray().put(JSONObject().put("question", "项目名叫什么？"))
        assertEquals(1, AskUser.parseQuestions(freeText).first!!.size)

        assertNotNull(AskUser.parseQuestions(null).second)
        assertNotNull(AskUser.parseQuestions(JSONArray()).second)
        val tooManyQuestions = JSONArray()
        repeat(5) { tooManyQuestions.put(JSONObject().put("question", "Q$it")) }
        assertNotNull(AskUser.parseQuestions(tooManyQuestions).second)

        val oneOption = JSONArray().put(
            JSONObject().put("question", "只有一个选项？")
                .put("options", JSONArray().put(JSONObject().put("label", "唯一"))),
        )
        assertNotNull(AskUser.parseQuestions(oneOption).second)

        val duplicateLabel = JSONArray().put(
            JSONObject().put("question", "重复标签？")
                .put("options", JSONArray()
                    .put(JSONObject().put("label", "A"))
                    .put(JSONObject().put("label", "a"))),
        )
        assertNotNull(AskUser.parseQuestions(duplicateLabel).second)

        val emptyText = JSONArray().put(JSONObject().put("question", "  "))
        assertNotNull(AskUser.parseQuestions(emptyText).second)
    }

    @Test
    fun 提问结果按问题顺序整理并保留未回答提示() {
        val questions = listOf(
            AskQuestion("选哪个方案？", "方案", listOf(AskOption("A"), AskOption("B"))),
            AskQuestion("叫什么名字？", "名称"),
        )
        val text = AskUser.formatAnswers(questions, mapOf(0 to "B", 1 to "  小助手  "))
        assertTrue(text.contains("1. 选哪个方案？\n   回答：B"))
        assertTrue(text.contains("2. 叫什么名字？\n   回答：小助手"))

        val missing = AskUser.formatAnswers(questions, emptyMap())
        assertTrue(missing.contains("回答：（未回答）"))
    }
}
