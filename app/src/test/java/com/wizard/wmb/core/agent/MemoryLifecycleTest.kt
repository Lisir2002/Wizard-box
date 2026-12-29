package com.wizard.wmb.core.agent

import com.wizard.wmb.linux.MemoryDbProvision
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MemoryLifecycleTest {

    private fun registry(host: ToolHost) = CodeModeRegistry(AgentTools.registry(host))

    private fun manageHost(calls: MutableList<String>): ToolHost = Proxy.newProxyInstance(
        ToolHost::class.java.classLoader,
        arrayOf(ToolHost::class.java),
    ) { _, method, args ->
        when (method.name) {
            "toString" -> "ManageHost"
            "hashCode" -> 0
            "equals" -> false
            "memoryManage" -> {
                val action = args?.getOrNull(0)?.toString() ?: ""
                val id = args?.getOrNull(1)?.toString() ?: ""
                val ids = args?.getOrNull(2)?.toString() ?: ""
                calls += "manage:$action:id=$id:ids=$ids"
                ToolOutcome("managed:$action")
            }
            "memoryTool" -> {
                calls += "tool:" + (args?.getOrNull(0) ?: "")
                ToolOutcome("tool-ok")
            }
            else -> ToolOutcome("ok")
        }
    } as ToolHost

    private fun runTool(host: ToolHost, name: String, args: JSONObject) = runBlocking {
        registry(host).tool(name)!!.run(args)
    }

    @Test
    fun 近似重复判定与同作用域合并计划() {
        val a = "虚拟机内 TCP 端口由应用自动映射到手机 127.0.0.1，无需手动配置 hostfwd。"
        val b = "虚拟机内 TCP 端口由应用自动映射到手机 127.0.0.1，无需用户手动配置 QEMU 或 hostfwd。"
        assertTrue(MemoryRanking.isNearDuplicate(a, b))
        assertFalse(MemoryRanking.isNearDuplicate(a, "用户喜欢回答保持简洁。"))

        val records = listOf(
            MemoryRecord(id = 1, content = a, vectorScore = 0.9, importance = 0.8, scopeKey = "w1"),
            MemoryRecord(id = 2, content = b, vectorScore = 0.9, importance = 0.7, scopeKey = "w1"),
            MemoryRecord(id = 3, content = "用户喜欢回答保持简洁。", vectorScore = 0.5, importance = 0.9, scopeKey = "w1"),
            MemoryRecord(id = 4, content = b, vectorScore = 0.9, importance = 0.7, scope = "conversation", scopeKey = "c1"),
        )
        val plans = MemoryOrganizer.plan(records)
        assertEquals(1, plans.size)
        assertEquals(2L, plans[0].canonicalId) // 更长者保留为主记忆
        assertEquals(listOf(1L), plans[0].mergedIds)
        assertTrue(plans[0].content.contains("QEMU"))
    }

    @Test
    fun 审计操作解析覆盖更新合并取代归档与非法过滤() {
        val raw = """
            ```json
            {"operations":[
              {"action":"update","ids":[15],"content":"hostfwd 由应用自动映射，无需手动配置","kind":"conclusion","importance":0.95,"reason":"旧结论过期"},
              {"action":"merge","ids":"3,12,5","content":"记忆库支持自动合并重复项","kind":"fact"},
              {"action":"supersede","ids":[15,16],"content":"宿主机无需配置 hostfwd","scope":"workspace"},
              {"action":"archive","ids":[17],"reason":"过时"},
              {"action":"restore","id":18},
              {"action":"update","ids":[1,2],"content":"多编号 update 应被丢弃"},
              {"action":"merge","ids":[1],"content":"单编号 merge 应被丢弃"},
              {"action":"add","content":"密码是 abcdef123456","scope":"global"},
              {"action":"delete","ids":[9]}
            ]}
            ```
        """.trimIndent()
        val ops = MemoryAudit.parseOperations(raw)
        assertEquals(6, ops.size)
        assertEquals("update", ops[0].action)
        assertEquals(listOf(15L), ops[0].ids)
        assertEquals("merge", ops[1].action)
        assertEquals(listOf(3L, 12L, 5L), ops[1].ids)
        assertEquals("supersede", ops[2].action)
        assertEquals("archive", ops[3].action)
        assertEquals("restore", ops[4].action)
        assertEquals("archive", ops[5].action) // delete 也按软归档处理，不物理删除
        assertEquals(listOf(9L), ops[5].ids)
    }

    @Test
    fun 审计提示词注入已有记忆并兼容旧格式() {
        val prompt = MemoryAudit.buildPrompt(
            recentContext = "上下文",
            userText = "现在端口由应用自动映射",
            assistantText = "已确认无需手配 hostfwd",
            existingMemories = listOf(
                MemoryRecord(id = 15, content = "需宿主机配置 hostfwd", vectorScore = 0.8, kind = "fact", importance = 0.7),
            ),
        )
        assertTrue(prompt.contains("<existing_memories>"))
        assertTrue(prompt.contains("#15"))
        assertTrue(prompt.contains("需宿主机配置 hostfwd"))
        assertTrue(prompt.contains("\"operations\""))
        val legacy = MemoryAudit.parseOperations("""
            {"memories":[{"content":"用户希望以后回答简洁，不要使用表情","kind":"preference"}]}
        """.trimIndent())
        assertEquals(1, legacy.size)
        assertEquals("add", legacy[0].action)
    }

    @Test
    fun 记忆整理工具将生命周期动作转发到宿主管理接口() {
        val calls = mutableListOf<String>()
        val host = manageHost(calls)

        val update = runTool(host, "memory_review", JSONObject().put("action", "update").put("id", 15).put("content", "新结论内容"))
        assertFalse(update.isError)
        assertTrue(calls.last().startsWith("manage:update:id=15"))

        val merge = runTool(host, "memory_review", JSONObject().put("action", "merge").put("ids", "3,12,5").put("content", "合并后的精简内容"))
        assertFalse(merge.isError)
        assertTrue(calls.last().startsWith("manage:merge:id=-1:ids=3,12,5"))

        val supersede = runTool(host, "memory_review", JSONObject().put("action", "supersede").put("ids", "15,16").put("content", "新结论取代旧结论"))
        assertFalse(supersede.isError)
        assertTrue(calls.last().contains("ids=15,16"))

        val related = runTool(host, "memory_review", JSONObject().put("action", "related").put("id", 79))
        assertFalse(related.isError)
        assertTrue(calls.last().startsWith("manage:related:id=79"))

        val organize = runTool(host, "memory_review", JSONObject().put("action", "organize"))
        assertFalse(organize.isError)
        assertTrue(calls.last().startsWith("manage:organize"))

        val badMerge = runTool(host, "memory_review", JSONObject().put("action", "merge").put("ids", "3").put("content", "内容"))
        assertTrue(badMerge.isError)
        val badUpdate = runTool(host, "memory_review", JSONObject().put("action", "update").put("id", 15))
        assertTrue(badUpdate.isError)

        val oldDelete = runTool(host, "memory_review", JSONObject().put("action", "delete").put("id", 5))
        assertFalse(oldDelete.isError)
        assertTrue(calls.last() == "tool:delete")
    }

    @Test
    fun 生命周期SQL保留状态与来源并可追溯() {
        val merge = MemorySql.merge(
            canonicalId = 3,
            ids = listOf(3, 12, 5),
            text = "合并精简后的内容",
            kind = "fact",
            importance = 0.8,
            reason = "合并重复",
            workspaceId = "w1",
            conversationId = "",
        )
        assertTrue(merge.contains("status = 'merged'"))
        assertTrue(merge.contains("superseded_by = 3"))
        assertTrue(merge.contains("merged_from"))
        assertTrue(merge.contains("WHERE EXISTS (SELECT 1 FROM updated)"))
        val supersede = MemorySql.supersede(
            canonicalId = 79,
            oldIds = listOf(15, 16, 79),
            text = "新结论",
            kind = "conclusion",
            importance = 0.9,
            reason = "取代旧结论",
            workspaceId = "w1",
            conversationId = "",
        )
        assertTrue(supersede.contains("status = 'superseded'"))
        assertTrue(supersede.contains("superseded_by = 79"))
        val archive = MemorySql.archive(15, "过时", "w1", "")
        assertTrue(archive.contains("status = 'archived'"))
        val restore = MemorySql.restore(15, "恢复", "w1", "")
        assertTrue(restore.contains("superseded_by = 0"))
        val init = MemoryDbProvision.databaseInitScript("1.0.0")
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS superseded_by"))
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS merged_from"))
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS version"))
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS operation"))
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS target_memory_id"))
        assertTrue(init.contains("ADD COLUMN IF NOT EXISTS merged_ids"))
        val pending = MemorySql.pendingPromotions(5)
        assertTrue(pending.contains("operation"))
        assertTrue(pending.contains("target_memory_id"))
        val queue = MemorySql.queuePromotion(
            "全局结论", "fact", 0.8, "c1", "auto_audit",
            operation = "supersede", targetMemoryId = 79, mergedIds = "15,16", reason = "旧结论过期",
        )
        assertTrue(queue.contains("'supersede'"))
        assertTrue(queue.contains("79"))
        assertTrue(queue.contains("'15,16'"))
    }
}
