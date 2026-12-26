package com.wizard.wmb.linux

import android.content.res.AssetManager
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * 容器侧原生工具（wmb-tool + tool.json 工具包）的通用投放。
 *
 * 工具本体始终是容器文件系统里的普通文件包；Kotlin 只负责把随包的
 * `wmb-tool` 脚本和预置工具包复制到 rootfs，不认识任何具体工具的逻辑。
 * 预置工具只在首次投放时复制并用 `.preload.tsv` 记录内容哈希，
 * 用于识别「App 预置且未被用户改动」的受信任工具。
 */
internal object ToolProvisioning {

    const val TOOL_ASSET = "tools/wmb-tool"
    const val TOOL_TARGET = "usr/local/bin/wmb-tool"
    const val PRELOAD_ASSET_DIR = "tools/preload"
    const val GLOBAL_TOOLS_DIR = "var/lib/wizard/tools"
    const val SEEDED_MARKER = "var/lib/wizard/tools/.seeded"
    const val TRUST_MARKER = "var/lib/wizard/tools/.preload.tsv"

    /** 每次启动都刷新容器里的 wmb-tool，避免 rootfs 升级后旧脚本残留 */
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
     * 首次把 App 自带的预置工具投放到全局工具目录。
     *
     * `.seeded` 记录已经投放过的工具名，因此用户删除或修改预置工具后，
     * 下次启动不会复活或覆盖；后续新增的预置工具仍可继续投放。
     * 只有本次由 App 复制的工具才写入 `.preload.tsv` 的受信任哈希；
     * 用户已有的同名工具保持原样且不视为受信任。
     */
    fun seedPreloaded(assets: AssetManager, rootfsDir: File): Int = runCatching {
        if (!rootfsDir.isDirectory) return 0
        val names = assets.list(PRELOAD_ASSET_DIR)
            ?.filter { it.isNotBlank() && it != "." && it != ".." }
            ?.sorted()
            .orEmpty()
        seedTools(rootfsDir, names) { name, target ->
            copyAssetTree(assets, "$PRELOAD_ASSET_DIR/$name", target)
        }
    }.getOrDefault(0)

    /** 与 [seedPreloaded] 等价的本机目录版本，供单元测试与离线诊断使用 */
    internal fun seedPreloadedFromDirectory(preloadRoot: File, rootfsDir: File): Int = runCatching {
        if (!preloadRoot.isDirectory || !rootfsDir.isDirectory) return 0
        val names = preloadRoot.listFiles()
            ?.filter { it.isDirectory && File(it, "tool.json").isFile }
            ?.map { it.name }
            ?.sorted()
            .orEmpty()
        seedTools(rootfsDir, names) { name, target ->
            File(preloadRoot, name).copyRecursively(target, overwrite = false)
        }
    }.getOrDefault(0)

    /**
     * 判断某个生效的全局工具是否仍是 App 预置、未被改动的版本。
     *
     * 只信任：作用域为 global、位于全局工具目录、`.preload.tsv` 有该名字的播种哈希，
     * 且当前目录内容哈希与播种时一致。工作区覆盖、用户新装或任何文件改动都会失配。
     */
    internal fun isTrustedPreload(rootfsDir: File, name: String, containerPath: String): Boolean = runCatching {
        if (!rootfsDir.isDirectory) return false
        val expected = readTrustHashes(rootfsDir)[name] ?: return false
        val expectedContainerPath = "/" + GLOBAL_TOOLS_DIR + "/" + name
        val normalizedPath = containerPath.trim().trimEnd('/')
        if (normalizedPath != expectedContainerPath) return false
        val toolsRoot = File(rootfsDir, GLOBAL_TOOLS_DIR).canonicalFile
        val toolDir = File(toolsRoot, name).canonicalFile
        if (toolDir.parentFile != toolsRoot || !toolDir.isDirectory) return false
        if (File(toolDir, "tool.json").let { Files.isSymbolicLink(it.toPath()) || !it.isFile }) return false
        packageHash(toolDir) == expected
    }.getOrDefault(false)

    /** 预置工具目录的内容哈希：按相对路径排序，逐文件写入「路径 + NUL + 内容 + NUL」做 SHA-256 */
    internal fun packageHash(toolDir: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val root = toolDir.toPath()
        val files = toolDir.walkTopDown()
            .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
            .map { it.toPath().toAbsolutePath().normalize() to it }
            .map { (path, file) -> root.relativize(path).toString().replace(File.separatorChar, '/') to file }
            .sortedBy { it.first }
            .toList()
        for ((relative, file) in files) {
            digest.update(relative.toByteArray(Charsets.UTF_8))
            digest.update(0)
            digest.update(file.readBytes())
            digest.update(0)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun seedTools(
        rootfsDir: File,
        names: List<String>,
        copy: (String, File) -> Boolean,
    ): Int {
        if (names.isEmpty()) return 0
        val toolsRoot = File(rootfsDir, GLOBAL_TOOLS_DIR)
        toolsRoot.mkdirs()
        val marker = File(rootfsDir, SEEDED_MARKER)
        val seeded = marker.takeIf { it.isFile }
            ?.readLines()
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.toMutableSet()
            ?: mutableSetOf()
        val trust = readTrustHashes(rootfsDir).toMutableMap()
        var copied = 0
        for (name in names) {
            if (name in seeded) continue
            val target = File(toolsRoot, name)
            if (target.exists()) {
                seeded.add(name)
                continue
            }
            val temp = File(toolsRoot, ".${name}.seed")
            runCatching { if (temp.exists()) temp.deleteRecursively() }
            val ok = runCatching {
                if (!copy(name, temp)) return@runCatching false
                if (!File(temp, "tool.json").isFile) return@runCatching false
                temp.renameTo(target)
            }.getOrDefault(false)
            if (ok) {
                seeded.add(name)
                trust[name] = packageHash(target)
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
            val trustText = trust.toSortedMap()
                .entries
                .joinToString("\n") { (key, value) -> "$key\t$value" }
                .let { if (it.isEmpty()) "" else it + "\n" }
            val trustMarker = File(rootfsDir, TRUST_MARKER)
            val trustTmp = File(trustMarker.parentFile, "${trustMarker.name}.tmp")
            trustTmp.writeText(trustText)
            if (!trustTmp.renameTo(trustMarker)) {
                trustMarker.writeText(trustText)
                trustTmp.delete()
            }
        }
        return copied
    }

    private fun readTrustHashes(rootfsDir: File): Map<String, String> {
        val file = File(rootfsDir, TRUST_MARKER)
        if (!file.isFile) return emptyMap()
        return file.readLines().mapNotNull { line ->
            val parts = line.trim().split('\t')
            if (parts.size == 2 && parts[0].isNotBlank() && parts[1].isNotBlank()) parts[0] to parts[1] else null
        }.toMap()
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