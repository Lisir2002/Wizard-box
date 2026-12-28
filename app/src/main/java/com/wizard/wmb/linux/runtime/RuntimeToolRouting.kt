package com.wizard.wmb.linux.runtime

/** apk_tool 的路由决策：所有动作都在唯一 QEMU 虚拟机内执行。 */
sealed interface ApkRouteDecision {
    data class Vm(val reason: String) : ApkRouteDecision
    data class Rejected(val message: String) : ApkRouteDecision
}

/**
 * 工具层引擎参数解析。
 *
 * 应用已移除 proot-rs 极速模式，engine 参数只为兼容旧调用保留：
 * auto / qemu-vm / vm 都落到 QEMU 虚拟机，历史 proot 参数被忽略并同样使用虚拟机。
 */
object RuntimeToolRouting {
    fun parseEngine(raw: String): EnginePreference = when (raw.trim().lowercase()) {
        "qemu", "qemu-vm", "vm", "虚拟机", "虚拟机模式" -> EnginePreference.QEMU_VM
        else -> EnginePreference.AUTO
    }

    fun apkRoute(verb: String, preference: EnginePreference, qemuReady: Boolean): ApkRouteDecision {
        val clean = verb.trim().lowercase()
        return when (clean) {
            "install", "update", "repair", "service", "search", "info", "list", "check" ->
                ApkRouteDecision.Vm("唯一引擎 qemu-vm 执行 $clean")
            else -> ApkRouteDecision.Rejected("action 只能是 search、install、list、info、check、service、repair、update。")
        }
    }
}

/** 工具结果末尾的统一引擎标识，模型与用户都能据此确认命令实际落在虚拟机内。 */
fun RuntimeEngine.engineFooter(): String = "\n[执行引擎：$id（$label）]" 
