package com.wizard.wmb.ui.overlay

import androidx.lifecycle.Lifecycle

/**
 * 悬浮窗 Service 自建生命周期宿主的最小操作抽象：
 * 用真实 [androidx.lifecycle.LifecycleOwner]/[androidx.savedstate.SavedStateRegistryOwner] 实现，
 * 单测用伪实现校验调用顺序与前置状态约束。
 */
internal interface OverlayLifecycleTarget {
    val lifecycleState: Lifecycle.State
    fun attachSavedStateRegistry()
    fun restoreSavedStateRegistry()
    fun moveLifecycleTo(state: Lifecycle.State)
}

/**
 * ComposeView 在 Service 中需要 ViewTreeLifecycleOwner 与 SavedStateRegistryOwner，调用顺序有硬约束：
 * 1. SavedStateRegistryController.performAttach() 只能在 owner 处于 INITIALIZED 时调用；
 * 2. performRestore() 只能在 owner 状态低于 STARTED（CREATED）时调用，否则抛 IllegalStateException；
 * 3. 之后才能推进到 RESUMED；
 * 4. DESTROYED 不能从 INITIALIZED 直接跳转（LifecycleRegistry 会抛异常）。
 */
internal object OverlayLifecycleSequencer {
    fun create(target: OverlayLifecycleTarget) {
        target.attachSavedStateRegistry()
        target.moveLifecycleTo(Lifecycle.State.CREATED)
        target.restoreSavedStateRegistry()
        target.moveLifecycleTo(Lifecycle.State.RESUMED)
    }

    fun destroy(target: OverlayLifecycleTarget) {
        val state = target.lifecycleState
        if (state != Lifecycle.State.INITIALIZED && state != Lifecycle.State.DESTROYED) {
            target.moveLifecycleTo(Lifecycle.State.DESTROYED)
        }
    }
}
