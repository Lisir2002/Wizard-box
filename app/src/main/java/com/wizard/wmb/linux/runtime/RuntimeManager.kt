package com.wizard.wmb.linux.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface RuntimeRouter {
    suspend fun resolve(request: RouteRequest): Result<RouteDecision>
    suspend fun <T> run(request: RouteRequest, block: suspend (LinuxRuntime) -> T): Result<RoutedResult<T>>
}

class DefaultRuntimeRouter(
    private val runtimes: Map<RuntimeEngine, LinuxRuntime>,
) : RuntimeRouter {

    override suspend fun resolve(request: RouteRequest): Result<RouteDecision> {
        val engine = when (request.engine) {
            EnginePreference.AUTO -> defaultEngineFor(request.taskClass)
            EnginePreference.PROOT_RS -> RuntimeEngine.PROOT_RS
            EnginePreference.QEMU_VM -> RuntimeEngine.QEMU_VM
        }
        if (request.engine != EnginePreference.AUTO &&
            engine == RuntimeEngine.PROOT_RS &&
            (request.taskClass == TaskClass.PACKAGE_INSTALL || request.taskClass == TaskClass.SERVICE)
        ) {
            return Result.failure(
                IllegalStateException(
                    "${request.taskClass.id} 只能由虚拟机模式执行：装包会修改系统盘，用户项目服务由 QEMU VM 独占",
                ),
            )
        }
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
        val reason = if (request.engine == EnginePreference.AUTO) {
            "按任务类别 ${request.taskClass.id} 路由到 ${engine.id}"
        } else {
            "调用方显式指定 ${engine.id}"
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
        fun defaultEngineFor(taskClass: TaskClass): RuntimeEngine = when (taskClass) {
            TaskClass.FAST_COMMAND,
            TaskClass.CPU_BOUND_CLI,
            -> RuntimeEngine.PROOT_RS

            TaskClass.LONG_JOB,
            TaskClass.SERVICE,
            TaskClass.FULL_LINUX,
            TaskClass.PACKAGE_INSTALL,
            -> RuntimeEngine.QEMU_VM

            // EXPLICIT 必须由调用方给出明确引擎；误传 AUTO 时保守落到 proot 短命令。
            TaskClass.EXPLICIT -> RuntimeEngine.PROOT_RS
        }
    }
}

/**
 * 只持有两个独立状态机；任一引擎停止或崩溃不修改另一个引擎状态。
 */
class RuntimeManager(
    private val runtimes: Map<RuntimeEngine, LinuxRuntime>,
    private val router: RuntimeRouter,
    initialStates: Map<RuntimeEngine, RuntimeState> = runtimes.mapValues { it.value.state.value },
) {
    private val _engineStates = MutableStateFlow(initialStates)
    val engineStates: StateFlow<Map<RuntimeEngine, RuntimeState>> = _engineStates.asStateFlow()

    fun runtime(engine: RuntimeEngine): LinuxRuntime =
        runtimes[engine] ?: throw IllegalArgumentException("运行时未注册：${engine.id}")

    /** 测试与宿主层可主动同步某个引擎状态快照。 */
    fun publishState(engine: RuntimeEngine, state: RuntimeState) {
        _engineStates.value = _engineStates.value + (engine to state)
    }

    suspend fun start(engine: RuntimeEngine): Result<Unit> = runtime(engine).start()

    suspend fun stop(engine: RuntimeEngine, graceful: Boolean = true): Result<Unit> =
        runtime(engine).stop(graceful)

    suspend fun ensureReady(engine: RuntimeEngine): Result<LinuxRuntime> {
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
        val preference = when (request.engine) {
            EnginePreference.AUTO -> EnginePreference.AUTO
            EnginePreference.PROOT_RS -> EnginePreference.PROOT_RS
            EnginePreference.QEMU_VM -> EnginePreference.QEMU_VM
        }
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
        val resolvedPreference = when (decision.engine) {
            RuntimeEngine.PROOT_RS -> EnginePreference.PROOT_RS
            RuntimeEngine.QEMU_VM -> EnginePreference.QEMU_VM
        }
        return runtime.exec(request.copy(engine = resolvedPreference))
    }

    suspend fun openPty(request: PtyRequest): Result<PtySession> = runtime(request.engine).openPty(request)

    suspend fun route(taskClass: TaskClass, workspaceId: String = "default", engine: EnginePreference = EnginePreference.AUTO): Result<RouteDecision> =
        router.resolve(RouteRequest(taskClass, workspaceId, engine))
}