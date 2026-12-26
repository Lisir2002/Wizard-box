package com.wizard.wmb

import com.wizard.wmb.core.agent.AgentTool
import com.wizard.wmb.core.agent.CodeToolMeta
import com.wizard.wmb.core.agent.DynamicToolSet
import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.data.ContainerToolCatalog
import com.wizard.wmb.data.ContainerToolDescriptor
import com.wizard.wmb.data.ContainerToolExecutor
import org.json.JSONObject
import java.io.File

/**
 * 测试共用：从真实随包资产 `assets/tools/preload/<name>/tool.json` 构造容器工具目录快照，
 * 保证单测验证的 schema / 审批 / 关键词就是 App 实际投放的版本。
 */
object TestToolFixtures {

    val preloadNames: List<String> = listOf(
        "list_tools", "shell", "read_file", "write_file", "list_dir", "search_files", "delete_path",
        "extract_data", "http_request", "download_file", "web_fetch", "web_search",
        "edit_file", "apply_patch", "make_dir", "copy_path", "move_path",
        "find_files", "stat_path", "chmod_path", "diff_file",
        "todo", "scratch", "task_memory",
        "memory_search", "memory_save", "memory_review", "memory_schema",
        "checkpoint", "workspace_status",
        "math_calc", "math_verify", "unit_convert", "math_algebra", "math_solve",
        "math_calculus", "math_discrete", "math_optimize", "math_linalg", "math_stats",
        "math_plot", "data_chart", "math_geometry2d", "math_solid",
        "apk_tool",
        "attachment_list", "attachment_inspect",
        "attachment_extract", "attachment_read", "attachment_import", "document_extract",
        "image_slice", "video_frames", "job", "ask_user", "context_compress",
    )

    fun preloadDir(): File = listOf(
        File("src/main/assets/tools/preload"),
        File("app/src/main/assets/tools/preload"),
    ).first { it.isDirectory }

    fun manifest(name: String): JSONObject = JSONObject(File(preloadDir(), "$name/tool.json").readText())

    fun descriptor(name: String, scope: String = "global", manifestOverride: JSONObject? = null): ContainerToolDescriptor {
        val manifest = manifestOverride ?: manifest(name)
        val outer = JSONObject()
            .put("name", name)
            .put("version", manifest.optString("version"))
            .put("scope", scope)
            .put("path", if (scope == "global") "/var/lib/wizard/tools/$name" else "/root/.wizard/tools/$name")
            .put("hash", "test-hash-$name")
            .put("manifest", manifest)
        return ContainerToolCatalog.parseDescriptor(outer) ?: error("预置工具 $name 的 tool.json 无法解析")
    }

    /** 生成与 `wmb-tool list --json` 等价的 JSON 输出（用于目录解析与宿主集成测试） */
    fun preloadListJson(names: List<String> = preloadNames): String {
        val array = org.json.JSONArray()
        names.forEach { name ->
            val manifest = manifest(name)
            array.put(
                JSONObject()
                    .put("name", name)
                    .put("version", manifest.optString("version"))
                    .put("scope", "global")
                    .put("path", "/var/lib/wizard/tools/$name")
                    .put("hash", "test-hash-$name")
                    .put("manifest", manifest),
            )
        }
        return array.toString()
    }

    fun dynamicToolSet(
        trusted: Boolean = true,
        names: List<String> = preloadNames,
        executor: (ContainerToolDescriptor, JSONObject) -> ToolOutcome = { descriptor, _ ->
            ToolOutcome("stub:" + descriptor.name)
        },
    ): DynamicToolSet {
        val tools = mutableListOf<AgentTool>()
        val metas = mutableMapOf<String, CodeToolMeta>()
        val runner = ContainerToolExecutor { descriptor, args -> executor(descriptor, args) }
        names.forEach { name ->
            val descriptor = descriptor(name)
            tools += descriptor.toAgentTool(runner, trusted)
            metas[name] = descriptor.toMeta()
        }
        return DynamicToolSet(tools = tools, metas = metas)
    }
}