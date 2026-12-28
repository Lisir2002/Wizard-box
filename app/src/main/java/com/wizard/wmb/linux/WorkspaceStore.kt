package com.wizard.wmb.linux

import android.content.Context
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.log.WizardLogger
import java.io.File

/**
 * 新框架唯一的工作区目录管理。
 *
 * 物理存储位于应用私有目录 `files/linux/workspace-root`，其中 `workspace/` 是默认工作区，
 * `workspaces/<id>/` 是其余项目。proot 极速引擎把对应目录 bind 到 Linux 的 `/root`，
 * QEMU 虚拟机通过 9p 导出整个 `workspace-root` 并把 `workspace/` 挂到 `/root`，
 * 因此两个引擎默认看到完全相同的项目文件，不需要公共存储权限。
 */
class WorkspaceStore(baseFilesDir: File) {

    constructor(context: Context) : this(context.applicationContext.filesDir)

    private val baseFilesDir: File = baseFilesDir

    val rootDir: File = File(baseFilesDir, "linux/workspace-root")
    val defaultDir: File = File(rootDir, "workspace")
    val workspacesDir: File = File(rootDir, "workspaces")
    private val tmpRoot: File = File(baseFilesDir, "linux/tmp")

    fun safeWorkspaceId(id: String): String = safeId(id)

    fun workspaceDir(workspaceId: String): File =
        if (workspaceId.ifBlank { WorkspaceDefaults.DEFAULT_ID } == WorkspaceDefaults.DEFAULT_ID) defaultDir
        else File(workspacesDir, safeWorkspaceId(workspaceId))

    fun tmpDir(workspaceId: String): File = File(tmpRoot, safeWorkspaceId(workspaceId))

    fun prepare(workspaceId: String = WorkspaceDefaults.DEFAULT_ID): Boolean = runCatching {
        baseFilesDir.setExecutable(true, false)
        rootDir.mkdirs()
        workspacesDir.mkdirs()
        tmpRoot.mkdirs()
        listOf(rootDir, workspacesDir, tmpRoot).forEach {
            it.setReadable(true, false)
            it.setExecutable(true, false)
        }
        val dir = workspaceDir(workspaceId)
        dir.mkdirs()
        WorkspaceRuntimeDirs.migrate(dir)
        dir.setReadable(true, false)
        dir.setWritable(true, false)
        dir.setExecutable(true, false)
        val tmp = tmpDir(workspaceId).apply { mkdirs() }
        tmp.setReadable(true, false)
        tmp.setWritable(true, false)
        tmp.setExecutable(true, false)
        true
    }.getOrElse {
        WizardLogger.e("WorkspaceStore", "统一工作区目录准备失败", it)
        false
    }

    fun deleteWorkspace(workspaceId: String) {
        val safe = safeWorkspaceId(workspaceId)
        runCatching {
            workspaceDir(workspaceId).deleteRecursively()
            tmpDir(workspaceId).deleteRecursively()
            if (workspaceId != WorkspaceDefaults.DEFAULT_ID) {
                File(workspacesDir, safe).deleteRecursively()
            }
        }
    }

    fun prepareAll() {
        prepare(WorkspaceDefaults.DEFAULT_ID)
        rootDir.mkdirs()
        workspacesDir.mkdirs()
    }

    companion object {
        fun safeId(id: String): String =
            id.trim().takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
                ?: id.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64).ifEmpty { "workspace" }
    }
}
