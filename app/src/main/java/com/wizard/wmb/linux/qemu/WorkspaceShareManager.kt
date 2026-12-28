package com.wizard.wmb.linux.qemu

import android.content.Context
import android.os.Environment
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed interface ShareAccess {
    data object Available : ShareAccess
    data class PermissionRequired(val reason: String) : ShareAccess
    data class Unavailable(val reason: String) : ShareAccess
}

interface WorkspaceShareManager {
    fun sharedRoot(): File
    fun defaultWorkspaceDir(): File
    fun workspaceDir(mode: WorkspaceShareMode, workspaceId: String, engine: RuntimeEngine? = null): File
    fun engineShareRoot(mode: WorkspaceShareMode, engine: RuntimeEngine): File
    suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess
    suspend fun prepare(mode: WorkspaceShareMode): Result<Unit>
    fun guestCwd(engine: RuntimeEngine, workspaceId: String): String
}

/**
 * 宿主工作区统一入口。
 *
 * SHARED：两个引擎共用公共 Documents/WizardMagicBox，需要显式公共目录权限；
 * LOCAL：QEMU 使用 files/linux-vm/workspaces/qemu 私有根，proot 沿用原 env 工作区，不依赖公共目录。
 */
class AndroidWorkspaceShareManager(
    private val context: Context,
    private val prootWorkspaceProvider: (String) -> File,
) : WorkspaceShareManager {

    private val qemuLocalBase = File(context.filesDir, "linux-vm/workspaces/qemu")

    override fun sharedRoot(): File = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
        VmPathConstants.SHARED_DOCUMENTS_DIR,
    )

    override fun defaultWorkspaceDir(): File = File(sharedRoot(), "workspace")

    override fun workspaceDir(
        mode: WorkspaceShareMode,
        workspaceId: String,
        engine: RuntimeEngine?,
    ): File {
        val safe = safeWorkspaceId(workspaceId)
        if (mode == WorkspaceShareMode.SHARED) {
            return if (safe == "default") File(sharedRoot(), "workspace")
            else File(File(sharedRoot(), "workspaces"), safe)
        }
        if (engine == RuntimeEngine.PROOT_RS) return prootWorkspaceProvider(safe)
        return if (safe == "default") File(qemuLocalBase, "workspace")
        else File(File(qemuLocalBase, "workspaces"), safe)
    }

    override fun engineShareRoot(mode: WorkspaceShareMode, engine: RuntimeEngine): File {
        if (engine == RuntimeEngine.PROOT_RS) return prootWorkspaceProvider("default")
        return if (mode == WorkspaceShareMode.SHARED) sharedRoot() else qemuLocalBase
    }

    override suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess = withContext(Dispatchers.IO) {
        when (mode) {
            WorkspaceShareMode.LOCAL -> ShareAccess.Available
            WorkspaceShareMode.SHARED -> {
                val root = sharedRoot()
                if (!root.isDirectory) {
                    val canCreate = runCatching { root.mkdirs() }.getOrDefault(false)
                    if (!canCreate) {
                        return@withContext ShareAccess.PermissionRequired(
                            "共享工作区需要 Documents/WizardMagicBox 目录访问权限，请先授予公共目录权限或切换为本地工作区",
                        )
                    }
                }
                if (root.canRead() && root.canWrite()) ShareAccess.Available
                else ShareAccess.PermissionRequired("Documents/WizardMagicBox 不可读写，请检查存储权限")
            }
        }
    }

    override suspend fun prepare(mode: WorkspaceShareMode): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            if (mode == WorkspaceShareMode.SHARED) {
                when (val access = checkAccess(mode)) {
                    ShareAccess.Available -> Unit
                    is ShareAccess.PermissionRequired -> throw IllegalStateException(access.reason)
                    is ShareAccess.Unavailable -> throw IllegalStateException(access.reason)
                }
            }
            val root = if (mode == WorkspaceShareMode.SHARED) sharedRoot() else qemuLocalBase
            File(root, "workspace").mkdirs()
            File(root, "workspaces").mkdirs()
            listOf(File(root, "workspace"), File(root, "workspaces")).forEach {
                it.setReadable(true, false)
                it.setWritable(true, false)
                it.setExecutable(true, false)
            }
            Unit
        }
    }

    override fun guestCwd(engine: RuntimeEngine, workspaceId: String): String {
        if (engine == RuntimeEngine.PROOT_RS) return "/root"
        val safe = safeWorkspaceId(workspaceId)
        return if (safe == "default") "/root" else "/mnt/host/workspaces/$safe"
    }

    fun workspaceGuestPath(mode: WorkspaceShareMode, workspaceId: String): String {
        val safe = safeWorkspaceId(workspaceId)
        return if (safe == "default") "/mnt/host/workspace" else "/mnt/host/workspaces/$safe"
    }

    companion object {
        fun safeWorkspaceId(id: String): String =
            id.trim().takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,64}")) }
                ?: id.trim().filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64).ifEmpty { "default" }
    }
}