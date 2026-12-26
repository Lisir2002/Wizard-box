package com.wizard.wmb.core.agent

import com.wizard.wmb.TestToolFixtures
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * 记忆子系统迁移到容器工具包后，宿主侧保留的纯函数与动态目录能力回归：
 * 类型/作用域纯函数、固定表结构查询、schema 报告解析，以及动态工具检索与签名。
 */
class MemoryToolValidationTest {

    private fun fakeHost(): ToolHost = Proxy.newProxyInstance(
        ToolHost::class.java.classLoader,
        arrayOf(ToolHost::class.java),
    ) { proxy, method, _ ->
        when (method.name) {
            "toString" -> "FakeHost"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> false
            else -> ToolOutcome("ok")
        }
    } as ToolHost

    private fun registry(host: ToolHost = fakeHost()) = CodeModeRegistry(
        AgentTools.registry(host),
        dynamicLoader = { TestToolFixtures.dynamicToolSet() },
    ).also { runBlocking { it.refresh() } }

    @Test
    fun 类型与作用域合法值集合可被纯函数判定() {
        assertFalse(MemoryRanking.isAllowedKind("not_a_kind"))
        assertTrue(MemoryRanking.isAllowedKind(""))
        assertTrue(MemoryRanking.isAllowedKind("偏好"))
        assertTrue(MemoryRanking.isAllowedKind("conclusion"))
        assertNull(MemoryScope.parseOrNull("outerspace"))
        assertEquals(MemoryScope.WORKSPACE, MemoryScope.parseOrNull("workspace"))
        assertEquals(MemoryScope.CONVERSATION, MemoryScope.parseOrNull("对话"))
    }

    @Test
    fun 表结构查询只覆盖固定记忆表且不接收外部语句() {
        val columns = MemorySql.schemaColumns()
        assertTrue(columns.contains("wizard_memories"))
        assertTrue(columns.contains("wizard_memory_promotions"))
        assertTrue(columns.contains("information_schema.columns"))
        val indexes = MemorySql.schemaIndexes()
        assertTrue(indexes.contains("pg_indexes"))
        val extensions = MemorySql.schemaExtensions()
        assertTrue(extensions.contains("pg_extension"))
        val vectors = MemorySql.schemaVectorColumns()
        assertTrue(vectors.contains("pg_attribute"))
    }

    @Test
    fun 表结构报告解析字段索引扩展与向量维度() {
        val columns = listOf(
            MemorySchemaReport.parseColumn("wizard_memories\tembedding\tARRAY\tNO\t\tvector")!!,
            MemorySchemaReport.parseColumn("wizard_memories\tcontent\ttext\tNO\t\ttext")!!,
            MemorySchemaReport.parseColumn("wizard_memory_promotions\tstatus\ttext\tNO\t'pending'::text\ttext")!!,
        )
        val indexes = listOf(
            MemorySchemaReport.parseIndex("wizard_memories\twizard_memories_kind_idx\tCREATE INDEX ON wizard_memories(kind)")!!,
        )
        val extensions = listOf(MemorySchemaReport.parseExtension("vector\t0.8.7")!!)
        val vectors = listOf(MemorySchemaReport.parseVector("wizard_memories\tembedding\t256")!!)

        assertNull(MemorySchemaReport.vectorDimension(-1))
        assertEquals(256, MemorySchemaReport.vectorDimension(256))
        val report = MemorySchemaReport.format(columns, indexes, extensions, vectors)
        assertTrue(report.contains("embedding"))
        assertTrue(report.contains("维度 256"))
        assertTrue(report.contains("wizard_memories_kind_idx"))
        assertTrue(report.contains("vector 版本 0.8.7"))
        assertTrue(report.contains("非空"))

        val empty = MemorySchemaReport.format(emptyList(), emptyList(), emptyList(), emptyList())
        assertTrue(empty.contains("未读取到列定义"))
    }

    @Test
    fun 中文无空格关键词能召回表结构与记忆状态工具() {
        val tools = registry()

        val schemaHits = tools.search("向量表结构")
        assertTrue(schemaHits.any { it.meta.name == "memory_schema" })

        val statusHits = tools.search("数据库连接状态", limit = 20)
        assertTrue(statusHits.any { it.meta.name == "memory_search" })
        assertTrue(statusHits.any { it.meta.name == "workspace_status" })

        val schemaRanked = tools.search("表结构字段索引", limit = 20)
        assertEquals("memory_schema", schemaRanked.first().meta.name)
    }

    @Test
    fun 动态preload包提供记忆工具元信息签名与只读标记() {
        val tools = registry()
        val schema = tools.tool("memory_schema")!!
        assertFalse(schema.needsApproval)
        assertNull(schema.approvalCheck)
        assertFalse(CodeModePolicy.isStateChange("memory_schema"))
        val meta = tools.meta("memory_schema")!!
        assertTrue(meta.readOnly)
        assertTrue(meta.keywords.any { it == "表结构" || it == "schema" })

        val searchSignature = CodeModeTools.parameterSignature(tools.tool("memory_search")!!)
        assertTrue(searchSignature.any { it.startsWith("action*: string") && it.contains("enum=") })
        val saveSignature = CodeModeTools.parameterSignature(tools.tool("memory_save")!!)
        assertTrue(saveSignature.any { it.startsWith("content*: string") })
        val reviewSignature = CodeModeTools.parameterSignature(tools.tool("memory_review")!!)
        assertTrue(reviewSignature.any { it.startsWith("action*: string") && it.contains("enum=") })

        val visible = CodeModeTools.registry(tools)
        val searchTool = visible.first { it.spec.name == CodeModeTools.SEARCH }
        val outcome = runBlocking { searchTool.run(JSONObject().put("query", "读文件")) }
        assertFalse(outcome.isError)
        assertTrue(outcome.output.contains("参数："))
        assertFalse(outcome.output.contains("\"parameters\""))
    }
}
