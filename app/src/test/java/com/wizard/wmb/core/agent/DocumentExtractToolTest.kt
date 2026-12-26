package com.wizard.wmb.core.agent

import com.wizard.wmb.TestToolFixtures
import com.wizard.wmb.data.HostBridgeHostOps
import com.wizard.wmb.data.buildHostBridgeMethods
import com.wizard.wmb.hostbridge.HostBridgeParams
import com.wizard.wmb.hostbridge.HostBridgeRequestContext
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 第十五阶段：document_extract 迁到容器预置包；这里保留 schema、host 参数解析与双选校验的宿主断言，
 * 容器内 main.py 的文案与桥调用由 Python 自测覆盖。
 */
class DocumentExtractToolTest {

    private fun documentMethod(record: MutableList<String>) = buildHostBridgeMethods(
        HostBridgeHostOps(
            attachmentList = { ToolOutcome("") },
            attachmentInspect = { ToolOutcome("") },
            attachmentExtract = { ToolOutcome("") },
            attachmentRead = { _, _, _ -> ToolOutcome("") },
            attachmentImport = { _, _ -> ToolOutcome("") },
            documentExtract = { path, id, file, format, offset, limit ->
                record += "$path|$id|$file|$format|$offset|$limit"
                ToolOutcome("ok")
            },
            imageSlice = { _, _, _, _, _, _ -> ToolOutcome("") },
            videoFrames = { _, _, _, _, _, _ -> ToolOutcome("") },
            jobRun = { _, _, _, _, _ -> ToolOutcome("") },
        ),
    )["document.extract"]!!

    @Test
    fun descriptorContainsDocumentExtractWithExpectedParameters() {
        val descriptor = TestToolFixtures.descriptor("document_extract")
        assertEquals("附件与文件", descriptor.group)
        assertEquals("json", descriptor.output)
        val schema = descriptor.parameters.toString()
        listOf("path", "id", "file", "format", "offset", "limit").forEach { assertTrue(schema.contains(it)) }
        assertTrue(AgentTools.registry(object : ToolHost {}).isEmpty())
    }

    @Test
    fun missingBothPathAndIdIsRejected() {
        val message = HostBridgeParams.validate("document.extract", JSONObject())
        assertTrue(message != null && message.contains("path 或 id"))
    }

    @Test
    fun pathAndIdTogetherAreRejected() {
        val args = JSONObject().put("path", "/root/a.docx").put("id", "abc")
        val message = HostBridgeParams.validate("document.extract", args)
        assertTrue(message != null && message.contains("只能二选一"))
    }

    @Test
    fun validCallForwardsDefaultsAndArguments() = runBlocking {
        val calls = mutableListOf<String>()
        val method = documentMethod(calls)
        val ctx = HostBridgeRequestContext("w", "t", "document.extract")
        val base = { JSONObject().put("workspace_id", "w").put("task_id", "t") }

        method.handler(base().put("path", "/root/a.docx").put("offset", 3).put("limit", 50), ctx)
        assertEquals("/root/a.docx|||auto|3|50", calls.last())

        method.handler(base().put("id", "abc").put("format", "pptx"), ctx)
        assertEquals("|abc||pptx|1|200", calls.last())

        method.handler(base().put("id", "arc").put("file", "src/main.py").put("offset", 5), ctx)
        assertEquals("|arc|src/main.py|auto|5|200", calls.last())

        val invalid = HostBridgeParams.validate(
            "document.extract",
            JSONObject().put("path", "a").put("id", "b"),
        )
        assertFalse(invalid == null)
    }
}