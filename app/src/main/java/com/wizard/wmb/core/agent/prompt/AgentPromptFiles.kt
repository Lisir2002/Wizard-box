package com.wizard.wmb.core.agent.prompt

import com.wizard.wmb.core.agent.TodoList
import java.io.File

/**
 * 从容器工作目录读取提示词需要的文件。
 *
 * 工作区规则与任务清单直接读绑定到容器 /root 的工作目录文件，避免每次发消息都启动 proot 进程；
 * 路径限制在工作目录内，读取量有上限，文件不存在或损坏时返回空串静默跳过。
 */
object AgentPromptFiles {

    const val RULES_RELATIVE = ".wizard/AGENTS.md"
    const val TODO_RELATIVE = ".wizard/todo.json"
    const val LEGACY_RULES_RELATIVE = ".riolu/AGENTS.md"
    const val LEGACY_TODO_RELATIVE = ".riolu/todo.json"
    private const val RULES_MAX_BYTES = 12_000
    private const val TODO_MAX_BYTES = 64_000
    private const val RULES_MAX_CHARS = 3000

    fun readWorkspaceRules(workDir: File): String {
        val file = existingFile(workDir, RULES_RELATIVE, LEGACY_RULES_RELATIVE) ?: return ""
        return readTextLimited(file, RULES_MAX_BYTES).trim().take(RULES_MAX_CHARS)
    }

    fun readTodoSummary(workDir: File): String {
        val file = existingFile(workDir, TODO_RELATIVE, LEGACY_TODO_RELATIVE) ?: return ""
        val raw = readTextLimited(file, TODO_MAX_BYTES)
        if (raw.isBlank()) return ""
        val (state, _) = TodoList.decode(raw)
        val items = state?.items.orEmpty()
        if (items.isEmpty()) return ""
        return TodoList.render(items, state?.explanation.orEmpty())
    }

    private fun existingFile(root: File, vararg relatives: String): File? =
        relatives.asSequence()
            .mapNotNull { safeChild(root, it) }
            .firstOrNull { it.isFile }

    private fun safeChild(root: File, relative: String): File? {
        return runCatching {
            val rootPath = root.canonicalFile.path
            val child = File(root, relative).canonicalFile
            val childPath = child.path
            if (childPath == rootPath || childPath.startsWith(rootPath + File.separator)) child else null
        }.getOrNull()
    }

    internal fun readTextLimited(file: File, maxBytes: Int): String {
        return runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(maxBytes)
                var total = 0
                while (total < maxBytes) {
                    val read = input.read(buffer, total, maxBytes - total)
                    if (read < 0) break
                    total += read
                }
                String(buffer, 0, total, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }
}
