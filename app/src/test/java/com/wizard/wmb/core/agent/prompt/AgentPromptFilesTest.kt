package com.wizard.wmb.core.agent.prompt

import com.wizard.wmb.core.agent.TodoItem
import com.wizard.wmb.core.agent.TodoList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentPromptFilesTest {

    private fun tempDir(): File = Files.createTempDirectory("prompt-files").toFile()

    @Test
    fun 读取工作区规则与任务清单() {
        val root = tempDir()
        val wizard = File(root, ".wizard").apply { mkdirs() }
        File(wizard, "AGENTS.md").writeText("项目目录 /root/site，启动端口 8080。")
        val todoJson = TodoList.encode(
            listOf(TodoItem("写页面", "completed"), TodoItem("启动服务", "in_progress")),
            explanation = "正在部署",
            updatedAt = 1L,
        )
        File(wizard, "todo.json").writeText(todoJson)

        assertEquals("项目目录 /root/site，启动端口 8080。", AgentPromptFiles.readWorkspaceRules(root))
        val todo = AgentPromptFiles.readTodoSummary(root)
        assertTrue(todo.contains("1/2 已完成"))
        assertTrue(todo.contains("启动服务"))
        assertTrue(todo.contains("正在部署"))
    }

    @Test
    fun 文件缺失或损坏时返回空而不抛异常() {
        val root = tempDir()
        assertEquals("", AgentPromptFiles.readWorkspaceRules(root))
        assertEquals("", AgentPromptFiles.readTodoSummary(root))
        val wizard = File(root, ".wizard").apply { mkdirs() }
        File(wizard, "todo.json").writeText("不是 JSON")
        assertEquals("", AgentPromptFiles.readTodoSummary(root))
    }

    @Test
    fun 规则内容过长会被截断() {
        val root = tempDir()
        val wizard = File(root, ".wizard").apply { mkdirs() }
        File(wizard, "AGENTS.md").writeText("规".repeat(5000))
        val rules = AgentPromptFiles.readWorkspaceRules(root)
        assertTrue(rules.length <= 3000)
        assertFalse(rules.isEmpty())
    }

    @Test
    fun 空任务清单不注入上下文() {
        val root = tempDir()
        val wizard = File(root, ".wizard").apply { mkdirs() }
        File(wizard, "todo.json").writeText(TodoList.encode(emptyList(), "", 1L))
        assertEquals("", AgentPromptFiles.readTodoSummary(root))
    }

    @Test
    fun 旧版riolu目录在迁移前仍可读取() {
        val root = tempDir()
        val legacy = File(root, ".riolu").apply { mkdirs() }
        File(legacy, "AGENTS.md").writeText("旧工作区规则")
        File(legacy, "todo.json").writeText(
            TodoList.encode(listOf(TodoItem("旧任务", "pending")), "", 1L),
        )
        assertEquals("旧工作区规则", AgentPromptFiles.readWorkspaceRules(root))
        assertTrue(AgentPromptFiles.readTodoSummary(root).contains("旧任务"))
    }
}
