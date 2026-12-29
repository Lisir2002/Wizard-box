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
 * 2. androidx.savedstate 1.4.0 的 performAttach() 会立即向 Lifecycle 注册 observer，owner 进入 ON_CREATE
 *    时会调用 consumeRestoredStateForKey(...)，因此必须先 performRestore(null)（此时仍为 INITIALIZED，
 *    performRestore 只要求 state < STARTED）再推进到 CREATED，否则会在 moveToState(CREATED) 抛
 *    IllegalStateException("You can 'consumeRestoredStateForKey' only after ... 'CREATED' state")；
 * 3. 恢复完成后依次推进 CREATED → RESUMED；
 * 4. DESTROYED 不能从 INITIALIZED 直接跳转（LifecycleRegistry 会抛异常）。
 */
internal object OverlayLifecycleSequencer {
    fun create(target: OverlayLifecycleTarget) {
        target.attachSavedStateRegistry()
        target.restoreSavedStateRegistry()
        target.moveLifecycleTo(Lifecycle.State.CREATED)
        target.moveLifecycleTo(Lifecycle.State.RESUMED)
    }

    fun destroy(target: OverlayLifecycleTarget) {
        val state = target.lifecycleState
        if (state != Lifecycle.State.INITIALIZED && state != Lifecycle.State.DESTROYED) {
            target.moveLifecycleTo(Lifecycle.State.DESTROYED)
        }
    }
}
