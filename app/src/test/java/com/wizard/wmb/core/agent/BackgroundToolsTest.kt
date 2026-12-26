package com.wizard.wmb.core.agent

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundToolsTest {

    @Test
    fun 后台输出缓冲支持增量偏移与淘汰提示() {
        val buffer = JobLogBuffer(maxChars = 5)
        buffer.append("1234")
        buffer.append("5678")
        assertEquals(8L, buffer.total)
        assertEquals(3L, buffer.bufferedFrom)

        val old = buffer.readSince(0, 10)
        assertTrue(old.truncated)
        assertEquals("45678", old.text)
        assertEquals(8L, old.nextOffset)
        assertEquals(0L, old.remainingChars)

        val middle = buffer.readSince(4, 2)
        assertFalse(middle.truncated)
        assertEquals("56", middle.text)
        assertEquals(6L, middle.nextOffset)
        assertEquals(2L, middle.remainingChars)

        val tail = buffer.tail(lines = 1, limit = 3)
        assertEquals("678", tail)
    }

    @Test
    fun 任务清单校验状态与进行中数量() {
        val raw = JSONArray()
            .put(JSONObject().put("content", "调研方案").put("status", "completed"))
            .put(JSONObject().put("content", "实现工具").put("status", "in_progress"))
            .put(JSONObject().put("content", "补测试").put("status", "pending"))
        val (items, error) = TodoList.parseItems(raw)
        assertNull(error)
        assertEquals(3, items!!.size)
        assertEquals("in_progress", items[1].status)

        val multiple = JSONArray()
            .put(JSONObject().put("content", "A").put("status", "in_progress"))
            .put(JSONObject().put("content", "B").put("status", "in_progress"))
        assertNotNull(TodoList.parseItems(multiple).second)

        val badStatus = JSONArray().put(JSONObject().put("content", "A").put("status", "doing"))
        assertNotNull(TodoList.parseItems(badStatus).second)

        val empty = JSONArray().put(JSONObject().put("content", "  ").put("status", "pending"))
        assertNotNull(TodoList.parseItems(empty).second)

        val tooMany = JSONArray()
        repeat(TodoList.MAX_ITEMS + 1) { index ->
            tooMany.put(JSONObject().put("content", "任务 $index").put("status", "pending"))
        }
        assertNotNull(TodoList.parseItems(tooMany).second)
    }

    @Test
    fun 任务清单序列化后可还原并展示进度() {
        val items = listOf(
            TodoItem("调研", "completed"),
            TodoItem("实现", "in_progress"),
            TodoItem("验证", "pending"),
        )
        val json = TodoList.encode(items, "按顺序推进", 1234L)
        val (state, error) = TodoList.decode(json)
        assertNull(error)
        assertEquals(items, state!!.items)
        assertEquals("按顺序推进", state.explanation)
        assertEquals(1234L, state.updatedAt)

        val rendered = TodoList.render(state.items, state.explanation)
        assertTrue(rendered.contains("1/3 已完成"))
        assertTrue(rendered.contains("[in_progress] 实现"))
        assertTrue(rendered.contains("说明：按顺序推进"))

        assertNotNull(TodoList.decode("{broken").second)
        assertEquals("当前任务清单为空。", TodoList.render(emptyList()))
    }

    @Test
    fun 任务清单进度排除已取消项并支持文本还原() {
        val items = listOf(
            TodoItem("调研", "completed"),
            TodoItem("实现", "in_progress"),
            TodoItem("验证", "pending"),
            TodoItem("可选清理", "cancelled"),
        )
        val progress = TodoList.progress(items)
        assertEquals(1, progress.completed)
        assertEquals(3, progress.total)
        assertEquals(1, progress.cancelled)
        assertEquals(1, progress.active)
        assertFalse(progress.allDone)

        val rendered = "任务清单已更新。\n" + TodoList.render(items, "按顺序推进")
        assertTrue(rendered.contains("1/3 已完成"))
        val parsed = TodoList.parseRendered(rendered)
        assertNotNull(parsed)
        assertEquals(items, parsed!!.items)
        assertEquals("按顺序推进", parsed.explanation)
        assertTrue(TodoList.parseRendered("任务清单已清空。")!!.items.isEmpty())
        assertTrue(TodoList.parseRendered("当前没有任务清单。可以用 action=write 写入清单。")!!.items.isEmpty())
        assertNull(TodoList.parseRendered("无法识别的文本"))

        val args = JSONObject()
            .put("action", "write")
            .put("explanation", "即时预览")
            .put(
                "items",
                JSONArray()
                    .put(JSONObject().put("content", "步骤一").put("status", "completed"))
                    .put(JSONObject().put("content", "步骤二").put("status", "in_progress")),
            )
            .toString()
        val preview = TodoList.parseWriteArgs(args)
        assertNotNull(preview)
        assertEquals(2, preview!!.items.size)
        assertEquals("即时预览", preview.explanation)
        assertNull(TodoList.parseWriteArgs("{\"action\":\"read\"}"))
        assertNull(TodoList.parseWriteArgs("{\"action\":\"write\",\"items\":"))
    }
}
