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
 * 双引擎统一工作区访问层。
 *
 * 无论历史配置里写 SHARED 还是 LOCAL，新框架都统一使用应用私有目录
 * `files/linux/workspace-root`，两个引擎挂载同一份目录，不再有第二套工作区。
 */
interface WorkspaceShareManager {
    fun sharedRoot(): File
    fun defaultWorkspaceDir(): File
    fun workspaceDir(mode: WorkspaceShareMode, workspaceId: String, engine: RuntimeEngine? = null): File
    fun engineShareRoot(mode: WorkspaceShareMode, engine: RuntimeEngine): File
    suspend fun checkAccess(mode: WorkspaceShareMode): ShareAccess
    suspend fun prepare(mode: WorkspaceShareMode): Result<Unit>
    fun guestCwd(mode: WorkspaceShareMode, engine: RuntimeEngine, workspaceId: String): String
    fun workspaceGuestPath(mode: WorkspaceShareMode, workspaceId: String): String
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

    override fun guestCwd(mode: WorkspaceShareMode, engine: RuntimeEngine, workspaceId: String): String =
        if (engine == RuntimeEngine.PROOT_RS) "/root"
        else if (workspaceId.ifBlank { WorkspaceDefaults.DEFAULT_ID } == WorkspaceDefaults.DEFAULT_ID) "/root"
        else "/mnt/host/workspaces/" + store.safeWorkspaceId(workspaceId)

    override fun workspaceGuestPath(mode: WorkspaceShareMode, workspaceId: String): String =
        if (workspaceId.ifBlank { WorkspaceDefaults.DEFAULT_ID } == WorkspaceDefaults.DEFAULT_ID) "/root"
        else "/mnt/host/workspaces/" + store.safeWorkspaceId(workspaceId)

    override fun describe(mode: WorkspaceShareMode): String = "应用私有统一工作区（两引擎共用）"
}
