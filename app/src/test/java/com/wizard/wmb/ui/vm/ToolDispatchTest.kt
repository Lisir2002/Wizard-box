package com.wizard.wmb.ui.vm

import com.wizard.wmb.core.model.ChatApproval
import com.wizard.wmb.core.model.ChatBlock
import com.wizard.wmb.core.model.ChatMessage
import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.model.ChatRole
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 工具审批与执行线程切换的回归用例：
 * 用户在界面上点确认后，点击回调不能因为等待方仍在主线程上而被后续工作拖慢。
 */
class ToolDispatchTest {

    @Test
    fun 工具本体切到后台线程执行且阻塞期间调用线程保持可用() {
        val mainExecutor = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "test-main") }
        val mainDispatcher = mainExecutor.asCoroutineDispatcher()
        val scope = CoroutineScope(mainDispatcher)
        try {
            val mainThread = runBlocking(mainDispatcher) { Thread.currentThread() }
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val finished = CountDownLatch(1)
            var toolThread: Thread? = null
            val job = scope.launch {
                runToolOffMain {
                    toolThread = Thread.currentThread()
                    started.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                finished.countDown()
            }
            assertTrue("工具应在后台线程启动", started.await(2, TimeUnit.SECONDS))
            assertNotSame("工具本体不应跑在调用线程上", mainThread, toolThread)

            // 工具被阻塞住时，调用线程仍能执行其他任务，说明主线程没有被占用
            val ping = CountDownLatch(1)
            scope.launch { ping.countDown() }
            assertTrue("工具执行期间调用线程应保持可用", ping.await(2, TimeUnit.SECONDS))

            release.countDown()
            assertTrue("工具最终应执行完成", finished.await(2, TimeUnit.SECONDS))
            runBlocking { job.join() }
        } finally {
            mainDispatcher.close()
            mainExecutor.shutdownNow()
        }
    }

    @Test
    fun 等待确认在后台线程恢复不拖慢确认回调() {
        val gate = CompletableDeferred<Boolean>()
        val done = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val job = scope.launch {
            val allowed = awaitApprovalOffMain(gate)
            assertTrue(allowed)
            // 模拟确认后同一上下文中紧跟的耗时准备；修复前它会直接跑在点击所在线程上
            Thread.sleep(600)
            done.countDown()
        }
        val start = System.nanoTime()
        gate.complete(true)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("点确认应立即返回，而不是等后续准备跑完（实际 ${elapsedMs}ms）", elapsedMs < 300)
        assertTrue("确认后的工作最终应完成", done.await(2, TimeUnit.SECONDS))
        runBlocking { job.join() }
    }

    @Test
    fun 审批状态原地更新后快照状态不相等并能驱动界面刷新() {
        val live = mutableListOf(
            ChatOp(
                id = "call_1",
                name = "code_execute",
                state = ChatOpState.Running,
                approval = ChatApproval.Pending,
            ),
        )
        val oldState = ChatUiState(
            messages = listOf(
                ChatMessage(
                    id = "msg_1",
                    role = ChatRole.Assistant,
                    blocks = listOf(
                        ChatBlock.Operations(id = "ops_1", items = snapshotToolOps(live)),
                    ),
                ),
            ),
            generating = true,
        )
        val snapshot = snapshotToolOps(live)
        assertNotSame("操作列表必须复制成独立快照", live, snapshot)

        // 模拟 handleInner 在审批通过后原地修改 items
        live[0] = live[0].copy(
            approval = ChatApproval.Allowed,
            progress = "已允许：shell",
        )
        assertEquals("旧状态不应被可变列表反写", ChatApproval.Pending, snapshot[0].approval)

        val newState = oldState.copy(
            messages = oldState.messages.map { message ->
                message.copy(
                    blocks = message.blocks.map { block ->
                        (block as ChatBlock.Operations).copy(items = snapshotToolOps(live))
                    },
                )
            },
        )
        assertNotEquals("审批通过后应生成不同的 UI 状态，避免 StateFlow 吞掉更新", oldState, newState)
        val flow = MutableStateFlow(oldState)
        flow.value = newState
        val op = (flow.value.messages[0].blocks[0] as ChatBlock.Operations).items[0]
        assertEquals(ChatApproval.Allowed, op.approval)
        assertEquals("已允许：shell", op.progress)
    }
}