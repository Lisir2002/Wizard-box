package com.wizard.wmb.linux.qemu

import android.content.Context
import com.wizard.wmb.core.model.WorkspaceDefaults
import com.wizard.wmb.linux.WorkspaceStore
import com.wizard.wmb.linux.runtime.RuntimeEngine
import com.wizard.wmb.linux.runtime.WorkspaceShareMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** 工作区访问检查结果 */
sealed interface ShareAccess {
    data object Available : ShareAccess
    data class Unavailable(val reason: String, val canRetry: Boolean = false) : ShareAccess
}

/**
 * QEMU 虚拟机工作区访问层。
 *
 * 无论历史配置里写 SHARED 还是 LOCAL，都统一使用应用私有目录
 * `files/linux/workspace-root`，经 9p 挂载到 guest 的 `/mnt/host`。
 * 每条命令在独立 mount namespace 里把当前工作区 bind 到 `/root` 并隐藏 `/mnt/host`
 * （见 [WorkspaceIsolation]），所以 guest 逻辑工作目录始终是 `/root`。
 */
interface WorkspaceShareManager {
    fun sharedRoot(): File
    fun defaultWorkspaceDir(): File
    fun workspaceDir(mode: WorkspaceShareMode, workspaceId: String, engine: RuntimeEngine? = null): File
    fun engineShareRoot(mode: WorkspaceShareMode, engine: RuntimeEngine): File
    suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess
    suspend fun prepare(mode: WorkspaceShareMode): Result<Unit>
    suspend fun prepareWorkspace(workspaceId: String): Result<Unit>
    fun guestCwd(mode: WorkspaceShareMode, engine: RuntimeEngine, workspaceId: String): String
    fun workspaceGuestPath(mode: WorkspaceShareMode, workspaceId: String): String
    fun workspaceExportSource(workspaceId: String): String
    fun describe(mode: WorkspaceShareMode): String
}

class AndroidWorkspaceShareManager(
    private val store: WorkspaceStore,
) : WorkspaceShareManager {

    constructor(context: Context) : this(WorkspaceStore(context.applicationContext))

    constructor(context: Context, store: WorkspaceStore) : this(store)

    override fun sharedRoot(): File = store.rootDir

    override fun defaultWorkspaceDir(): File = store.defaultDir

    override fun workspaceDir(mode: WorkspaceShareMode, workspaceId: String, engine: RuntimeEngine?): File =
        store.workspaceDir(workspaceId)

    override fun engineShareRoot(mode: WorkspaceShareMode, engine: RuntimeEngine): File = store.rootDir

    override suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess = ShareAccess.Available

    override suspend fun prepare(mode: WorkspaceShareMode): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(store.prepare(WorkspaceDefaults.DEFAULT_ID)) { "无法创建统一工作区目录" }
            listOf("workspaces", "projects", "conversations").forEach { sub ->
                store.rootDir.resolve(sub).mkdirs()
            }
            store.rootDir.setReadable(true, false)
            store.rootDir.setExecutable(true, false)
            store.workspacesDir.setReadable(true, false)
            store.workspacesDir.setExecutable(true, false)
            store.defaultDir.setReadable(true, false)
            store.defaultDir.setWritable(true, false)
            store.defaultDir.setExecutable(true, false)
            Unit
        }
    }

    override suspend fun prepareWorkspace(workspaceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            check(store.prepare(workspaceId.ifBlank { WorkspaceDefaults.DEFAULT_ID })) { "无法创建工作区目录" }
            Unit
        }
    }

    /** 隔离后 guest 内逻辑工作目录统一为 /root（由每条命令的 mount namespace 绑定当前工作区） */
    override fun guestCwd(mode: WorkspaceShareMode, engine: RuntimeEngine, workspaceId: String): String = "/root"

    override fun workspaceGuestPath(mode: WorkspaceShareMode, workspaceId: String): String = "/root"

    /** 9p 共享根中当前工作区的物理目录，仅供隔离包装脚本在隐藏 /mnt/host 之前 bind 使用 */
    override fun workspaceExportSource(workspaceId: String): String =
        WorkspaceIsolation.exportSource(workspaceId, WorkspaceDefaults.DEFAULT_ID)

    override fun describe(mode: WorkspaceShareMode): String = "应用私有工作区（QEMU 虚拟机 9p 挂载，逐命令 mount namespace 隔离）"
}
