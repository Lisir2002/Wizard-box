package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** QEMU 单引擎路由：所有自动路由都落到唯一注册的 qemu-vm。 */
interface RuntimeRouter {
    suspend fun resolve(request: RouteRequest): Result<RouteDecision>
    suspend fun <T> run(request: RouteRequest, block: suspend (LinuxRuntime) -> T): Result<RoutedResult<T>>
}

class DefaultRuntimeRouter(
    private val runtimes: Map<RuntimeEngine, LinuxRuntime>,
) : RuntimeRouter {

    override suspend fun resolve(request: RouteRequest): Result<RouteDecision> {
        val engine = RuntimeEngine.QEMU_VM
        val runtime = runtimes[engine]
            ?: return Result.failure(IllegalStateException("运行时 ${engine.id} 未注册"))
        val current = runtime.state.value
        if (current is RuntimeState.NotInstalled) {
            return Result.failure(IllegalStateException("${engine.label}尚未安装或镜像缺失"))
        }
        val needsStart = current !is RuntimeState.Ready &&
            current !is RuntimeState.Booting &&
            current !is RuntimeState.Preparing
        if (needsStart && !request.allowAutoStart && current !is RuntimeState.Stopping) {
            return Result.failure(IllegalStateException("${engine.label}未就绪，当前调用不允许自动启动"))
        }
        val reason = if (request.engine == EnginePreference.QEMU_VM) {
            "调用方显式指定 ${engine.id}"
        } else {
            "按任务类别 ${request.taskClass.id} 路由到唯一引擎 ${engine.id}"
        }
        return Result.success(RouteDecision(engine = engine, reason = reason, autoStart = needsStart))
    }

    override suspend fun <T> run(
        request: RouteRequest,
        block: suspend (LinuxRuntime) -> T,
    ): Result<RoutedResult<T>> {
        val decision = resolve(request).getOrElse { return Result.failure(it) }
        val runtime = runtimes[decision.engine]
            ?: return Result.failure(IllegalStateException("运行时 ${decision.engine.id} 未注册"))
        if (decision.autoStart) {
            runtime.start().getOrElse { return Result.failure(it) }
        }
        val value = runCatching { block(runtime) }.getOrElse { return Result.failure(it) }
        return Result.success(RoutedResult(decision.engine, decision.reason, value))
    }

    companion object {
        /** 当前只有 QEMU 一种引擎，任何任务类别都返回 qemu-vm。 */
        fun defaultEngineFor(taskClass: TaskClass): RuntimeEngine = RuntimeEngine.QEMU_VM
    }
}

/**
 * 单引擎状态机管理器。QEMU 虚拟机随应用启动自启动；所有命令、服务、
 * 后台任务与记忆库都通过同一个 Guest Agent 进入虚拟机执行。
 */
class RuntimeManager(
    private val runtimes: Map<RuntimeEngine, LinuxRuntime>,
    private val router: RuntimeRouter,
    initialStates: Map<RuntimeEngine, RuntimeState> = runtimes.mapValues { it.value.state.value },
) {
    private val _engineStates = MutableStateFlow(initialStates)
    val engineStates: StateFlow<Map<RuntimeEngine, RuntimeState>> = _engineStates.asStateFlow()

    fun runtime(engine: RuntimeEngine = RuntimeEngine.QEMU_VM): LinuxRuntime =
        runtimes[engine] ?: throw IllegalArgumentException("运行时未注册：${engine.id}")

    /** 测试与宿主层可主动同步状态快照。 */
    fun publishState(engine: RuntimeEngine, state: RuntimeState) {
        _engineStates.value = _engineStates.value + (engine to state)
    }

    suspend fun start(engine: RuntimeEngine = RuntimeEngine.QEMU_VM): Result<Unit> = runtime(engine).start()

    suspend fun stop(engine: RuntimeEngine = RuntimeEngine.QEMU_VM, graceful: Boolean = true): Result<Unit> =
        runtime(engine).stop(graceful)

    suspend fun ensureReady(engine: RuntimeEngine = RuntimeEngine.QEMU_VM): Result<LinuxRuntime> {
        val runtime = runtime(engine)
        if (runtime.state.value is RuntimeState.Ready) return Result.success(runtime)
        runtime.start().getOrElse { return Result.failure(it) }
        return if (runtime.state.value is RuntimeState.Ready) {
            Result.success(runtime)
        } else {
            Result.failure(IllegalStateException("${engine.label}启动后未就绪：${runtime.state.value}"))
        }
    }

    suspend fun exec(request: ExecRequest): Result<ExecSession> {
        val preference = request.engine
        val decision = router.resolve(
            RouteRequest(
                taskClass = TaskClass.FAST_COMMAND,
                workspaceId = request.workspaceId,
                engine = preference,
                allowAutoStart = true,
            ),
        ).getOrElse { return Result.failure(it) }
        val runtime = runtime(decision.engine)
        if (decision.autoStart) {
            runtime.start().getOrElse { return Result.failure(it) }
        }
        return runtime.exec(request.copy(engine = EnginePreference.QEMU_VM))
    }

    suspend fun openPty(request: PtyRequest): Result<PtySession> = runtime(request.engine).openPty(request)

    suspend fun route(
        taskClass: TaskClass,
        workspaceId: String = "default",
        engine: EnginePreference = EnginePreference.AUTO,
    ): Result<RouteDecision> = router.resolve(RouteRequest(taskClass, workspaceId, engine))
}
