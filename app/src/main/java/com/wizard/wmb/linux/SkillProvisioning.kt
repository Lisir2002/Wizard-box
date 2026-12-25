package com.wizard.wmb.linux

import android.content.res.AssetManager
import java.io.File

/**
 * 容器侧技能工具与预装技能的通用投放。
 *
 * 技能本体始终是容器文件系统里的普通文件包；Kotlin 只负责把随包的
 * `wmb-skill` 脚本和预置技能复制到 rootfs，不认识任何具体技能的逻辑。
 */
internal object SkillProvisioning {

    const val TOOL_ASSET = "skills/wmb-skill"
    const val TOOL_TARGET = "usr/local/bin/wmb-skill"
    const val PRELOAD_ASSET_DIR = "skills/preload"
    const val GLOBAL_SKILLS_DIR = "var/lib/wizard/skills"
    const val SEEDED_MARKER = "var/lib/wizard/skills/.seeded"

    /** 每次启动都刷新容器里的 wmb-skill，避免 rootfs 升级后旧脚本残留 */
    fun installTool(assets: AssetManager, rootfsDir: File): Boolean = runCatching {
        if (!rootfsDir.isDirectory) return false
        val target = File(rootfsDir, TOOL_TARGET)
        target.parentFile?.mkdirs()
        assets.open(TOOL_ASSET).use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        target.setReadable(true, false)
        target.setExecutable(true, false)
        true
    }.getOrDefault(false)

    /**
     * 首次把 App 自带技能投放到全局技能目录。
     *
     * `.seeded` 记录已经投放过的技能名，因此用户删除或修改预装技能后，
     * 下次启动不会复活或覆盖；后续新增的预置技能仍可继续投放。
     */
    fun seedPreloaded(assets: AssetManager, rootfsDir: File): Int = runCatching {
        if (!rootfsDir.isDirectory) return 0
        val names = assets.list(PRELOAD_ASSET_DIR)
            ?.filter { it.isNotBlank() && it != "." && it != ".." }
            ?.sorted()
            .orEmpty()
        seedSkills(rootfsDir, names) { name, target ->
            copyAssetTree(assets, "$PRELOAD_ASSET_DIR/$name", target)
        }
    }.getOrDefault(0)

    /** 与 [seedPreloaded] 等价的本机目录版本，供单元测试与离线诊断使用 */
    internal fun seedPreloadedFromDirectory(preloadRoot: File, rootfsDir: File): Int = runCatching {
        if (!preloadRoot.isDirectory || !rootfsDir.isDirectory) return 0
        val names = preloadRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "SKILL.md").isFile }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        seedSkills(rootfsDir, names) { name, target ->
            File(preloadRoot, name).copyRecursively(target, overwrite = false)
        }
    }.getOrDefault(0)

    private fun seedSkills(
        rootfsDir: File,
        names: List<String>,
        copy: (String, File) -> Boolean,
    ): Int {
        if (names.isEmpty()) return 0
        val skillsRoot = File(rootfsDir, GLOBAL_SKILLS_DIR)
        skillsRoot.mkdirs()
        val marker = File(rootfsDir, SEEDED_MARKER)
        val seeded = marker.takeIf { it.isFile }
            ?.readLines()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toMutableSet()
            ?: mutableSetOf()
        var copied = 0
        for (name in names) {
            if (name in seeded) continue
            val target = File(skillsRoot, name)
            if (target.exists()) {
                seeded.add(name)
                continue
            }
            val temp = File(skillsRoot, ".${name}.seed")
            runCatching { if (temp.exists()) temp.deleteRecursively() }
            val ok = runCatching {
                if (!copy(name, temp)) return@runCatching false
                if (!File(temp, "SKILL.md").isFile) return@runCatching false
                temp.renameTo(target)
            }.getOrDefault(false)
            if (ok) {
                seeded.add(name)
                copied += 1
            } else {
                runCatching { temp.deleteRecursively() }
            }
        }
        runCatching {
            val text = seeded.sorted().joinToString("\n", postfix = "\n")
            val tmp = File(marker.parentFile, "${marker.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(marker)) {
                marker.writeText(text)
                tmp.delete()
            }
        }
        return copied
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, targetDir: File): Boolean {
        val children = assets.list(assetPath) ?: return false
        if (!targetDir.isDirectory && !targetDir.mkdirs()) return false
        for (child in children) {
            if (child == "." || child == ".." || child.contains('/') || child.contains('\\')) continue
            val childAsset = "$assetPath/$child"
            val grandChildren = assets.list(childAsset).orEmpty()
            if (grandChildren.isEmpty()) {
                File(targetDir, child).outputStream().use { output ->
                    assets.open(childAsset).use { input -> input.copyTo(output) }
                }
            } else if (!copyAssetTree(assets, childAsset, File(targetDir, child))) {
                return false
            }
        }
        return true
    }
}