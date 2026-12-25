package com.wizard.wmb.linux

import java.io.File

/** 把旧版工作区隐藏目录迁移到 wizard 命名，目标已存在时不覆盖。 */
internal object WorkspaceRuntimeDirs {

    private val legacyToCurrent = listOf(
        ".riolu" to ".wizard",
        ".riolu-checkpoints" to ".wizard-checkpoints",
    )

    fun migrate(root: File): Boolean {
        if (!root.isDirectory) return false
        var migrated = false
        for ((legacyName, currentName) in legacyToCurrent) {
            val legacy = File(root, legacyName)
            val current = File(root, currentName)
            if (!legacy.exists() || current.exists()) continue
            if (legacy.renameTo(current)) {
                migrated = true
                continue
            }
            val copied = runCatching {
                legacy.copyRecursively(current, overwrite = false)
                legacy.deleteRecursively()
                true
            }.getOrDefault(false)
            if (copied) migrated = true
        }
        return migrated
    }
}