package com.wizard.wmb.linux

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.util.Log
import com.wizard.wmb.MainActivity
import com.wizard.wmb.R
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 独立进程里的 Linux 环境服务。
 *
 * 注意：这里只是 android:process=":linux" 的独立进程，与应用主进程共享同一 UID，
 * 并不是 uid 隔离沙箱，也不是安全边界。它只用于把终端/Linux 环境与主进程的崩溃和
 * 阻塞隔开；guest 内命令仍以应用身份运行，安全约束依赖 proot 路径映射与 seccomp。
 * 主进程把命令行送进来，这里负责起进程、收输出，再把输出推回去。
 *
 * 会话生命周期约定：
 * - PTY 主端描述符只归读取线程（pump）所有：关闭会话时只发信号并置关闭标记，
 *   绝不跨线程 close 另一个线程正在 poll/read 的描述符（否则读取线程会 EBADF/POLLNVAL 忙等自旋，
 *   并且描述符编号被复用时还会互相串读，表现为命令莫名超时退出码 -1）。
 * - 无论从哪条路径结束，都保证向主进程回传 EVENT_EXIT，不让主进程空等到超时。
 * - 后台常驻任务（job）的会话带 keepAlive 标志：存在这类会话时把自己提升为前台服务并持有
 *   部分唤醒锁，避免应用切到后台后 :linux 进程及其 proot 子进程（php -S、mariadbd 等）被冻结/回收。
 */
class LinuxEnvService : Service() {

    private val sessions = ConcurrentHashMap<String, Running>()

    /** 前台保活状态，全部在 keepAliveLock 内读写 */
    private val keepAliveLock = Any()
    private var foregroundActive = false
    private var notifiedCount = -1
    private var wakeLock: PowerManager.WakeLock? = null

    /** 主进程是否还绑定着本服务；主进程被系统回收时解除绑定，但不能因此杀掉 keepAlive 后台任务 */
    @Volatile
    private var bound = false

    /** 主线程 Handler：前台服务提升失败（例如后台启动受限）时定时重试 */
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val promoteRetry = Runnable { syncKeepAlive() }

    private val binder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            return try {
                when (code) {
                    LinuxEnvBinder.CODE_OPEN -> {
                        handleOpen(data)
                        true
                    }

                    LinuxEnvBinder.CODE_WRITE -> {
                        handleWrite(data)
                        true
                    }

                    LinuxEnvBinder.CODE_RESIZE -> {
                        handleResize(data)
                        true
                    }

                    LinuxEnvBinder.CODE_CLOSE -> {
                        handleClose(data)
                        true
                    }

                    LinuxEnvBinder.CODE_PROBE -> {
                        handleProbe(data, reply)
                        true
                    }

                    LinuxEnvBinder.CODE_SYNC_KEEPALIVE -> {
                        syncKeepAlive()
                        true
                    }

                    else -> super.onTransact(code, data, reply, flags)
                }
            } catch (error: Throwable) {
                // 客户端发来的数据不完整时不要把服务带崩
                true
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder {
        bound = true
        // 主进程重新绑定（例如应用回到前台）时，立即重试把仍在运行的后台任务提升为前台服务
        syncKeepAlive()
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        // 主进程可能因内存压力/厂商清理被回收而解除绑定；后台常驻任务（本地 Web 服务、数据库）
        // 不能跟着退出，继续保持前台服务与唤醒锁，直到任务自身结束或用户停止。
        bound = false
        closeTransientSessions()
        syncKeepAlive()
        return true
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉应用：普通会话结束，但带 keepAlive 的本地后台服务继续运行，
        // 让网页/接口在应用从历史任务消失后仍然可访问；没有后台任务时才收掉自己。
        closeTransientSessions()
        syncKeepAlive()
        if (activeKeepAliveCount() == 0) {
            closeAll()
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        closeAll()
        releaseForeground()
        super.onDestroy()
    }

    /** 关闭所有一次性会话，保留 keepAlive 后台任务 */
    private fun closeTransientSessions() {
        sessions.values.filter { !it.keepAlive }.forEach { closeSession(it.id) }
    }

    /** 起一个进程，把主端描述符留着读写 */
    private fun handleOpen(data: Parcel) {
        val id = data.readString().orEmpty()
        val argv = data.createStringArray()?.toList() ?: emptyList()
        val envCount = data.readInt()
        val env = mutableMapOf<String, String>()
        repeat(envCount) {
            env[data.readString().orEmpty()] = data.readString().orEmpty()
        }
        val cwd = data.readString().orEmpty()
        val cols = data.readInt()
        val rows = data.readInt()
        val callback = data.readStrongBinder() ?: return
        // 兼容旧版主进程：协议末尾的 flags 是后加的
        val flags = runCatching { data.readInt() }.getOrDefault(0)
        if (id.isEmpty() || argv.isEmpty()) return
        val envp = env.entries.map { (key, value) -> key + "=" + value }.toTypedArray()
        val started = try {
            NativeExec.spawn(argv.toTypedArray(), envp, cwd, cols, rows)
        } catch (error: Throwable) {
            Log.w("LinuxEnvService", "启动会话异常", error)
            send(callback, id, LinuxEnvBinder.EVENT_FAILURE, "启动失败：" + (error.message ?: "未知原因"))
            return
        }
        if (started == null || started.size < 2) {
            Log.w("LinuxEnvService", "启动失败：无法创建本地进程，nativeLoaded=" + NativeExec.loaded)
            send(callback, id, LinuxEnvBinder.EVENT_FAILURE, "启动失败：无法创建本地进程")
            return
        }
        val running = Running(
            id = id,
            pid = started[0],
            fd = started[1],
            callback = callback,
            keepAlive = (flags and LinuxEnvBinder.FLAG_KEEP_ALIVE) != 0,
        )
        sessions[id] = running
        Log.i("LinuxEnvService", "会话已启动 pid=" + running.pid + " argv=" + argv.firstOrNull())
        Thread({ pump(running) }, "linux-env-reader").start()
        syncKeepAlive()
    }

    /** 往会话的标准输入写数据 */
    private fun handleWrite(data: Parcel) {
        val id = data.readString().orEmpty()
        val bytes = data.createByteArray() ?: return
        val running = sessions[id] ?: return
        synchronized(running) {
            if (running.fdClosed) return
            var offset = 0
            while (offset < bytes.size) {
                val written = NativeExec.write(running.fd, bytes, offset, bytes.size - offset)
                if (written <= 0) break
                offset += written
            }
        }
    }

    /** 检查指定路径在当前进程身份下能不能读写 */
    private fun handleProbe(data: Parcel, reply: Parcel?) {
        val readPaths = data.createStringArray() ?: emptyArray()
        val writePaths = data.createStringArray() ?: emptyArray()
        val readable = readPaths.all { File(it).canRead() }
        val writable = writePaths.all { File(it).canWrite() }
        reply?.writeInt(if (readable && writable) 1 else 0)
    }

    /** 改终端尺寸 */
    private fun handleResize(data: Parcel) {
        val id = data.readString().orEmpty()
        val cols = data.readInt()
        val rows = data.readInt()
        val running = sessions[id] ?: return
        synchronized(running) {
            if (running.fdClosed) return
            NativeExec.resize(running.fd, cols, rows)
        }
    }

    /** 关掉会话 */
    private fun handleClose(data: Parcel) {
        val id = data.readString().orEmpty()
        closeSession(id)
    }

    /**
     * 读主端并把输出推回主进程。
     *
     * 退出检测有三条兜底，任何一条成立都会向主进程上报退出码：
     * 1. 读到 EOF（-2）：等主进程退出；
     * 2. 一直无新输出（-1/-3）：每 200ms 主动 waitpid(WNOHANG) 探活，
     *    主进程已退但后台子孙进程仍占着 PTY 从端时也不会干等到超时；
     * 3. 描述符失效（-4）或异常：取已有退出码，取不到按 -1 上报。
     */
    private fun pump(running: Running) {
        val buffer = ByteArray(8 * 1024)
        var exitCode: Int? = null
        try {
            loop@ while (true) {
                if (running.closing) {
                    exitCode = -1
                    break@loop
                }
                val read = NativeExec.read(running.fd, buffer, 0, buffer.size, 200)
                when {
                    read > 0 -> {
                        if (!running.closing) {
                            send(running.callback, running.id, LinuxEnvBinder.EVENT_OUTPUT, buffer.copyOf(read))
                        }
                    }

                    read == -2 -> {
                        exitCode = awaitExit(running)
                        break@loop
                    }

                    read == -1 || read == -3 -> {
                        // 超时无数据或伪终端短暂 EIO：先探活主进程是否已经退出
                        val exited = tryExit(running)
                        if (exited != null) {
                            drainOutput(running, buffer)
                            exitCode = exited
                            break@loop
                        }
                    }

                    else -> {
                        // -4 描述符已失效，或未知返回：不要再循环
                        exitCode = if (running.closing) -1 else (tryExit(running) ?: -1)
                        break@loop
                    }
                }
            }
        } catch (error: Throwable) {
            Log.w("LinuxEnvService", "读取会话输出异常 id=" + running.id, error)
            exitCode = if (running.closing) -1 else (tryExit(running) ?: -1)
        } finally {
            val code = exitCode ?: -1
            if (!running.closing) {
                Log.i("LinuxEnvService", "会话结束 id=" + running.id + " exit=" + code)
                send(running.callback, running.id, LinuxEnvBinder.EVENT_EXIT, code)
            }
            sessions.remove(running.id, running)
            closeRunningFd(running)
            syncKeepAlive()
        }
    }

    /** 主进程已退出时，把 PTY 里剩余的缓冲输出尽量读完再收尾 */
    private fun drainOutput(running: Running, buffer: ByteArray) {
        var rounds = 0
        while (rounds < 8 && !running.closing) {
            val more = NativeExec.read(running.fd, buffer, 0, buffer.size, 30)
            if (more > 0) {
                if (!running.closing) {
                    send(running.callback, running.id, LinuxEnvBinder.EVENT_OUTPUT, buffer.copyOf(more))
                }
                rounds++
            } else {
                break
            }
        }
    }

    /** 轮询等待主进程退出；期间保持对关闭标记的响应，可被 close 及时打断 */
    private fun awaitExit(running: Running): Int {
        while (true) {
            if (running.closing) return -1
            tryExit(running)?.let { return it }
            try {
                Thread.sleep(15)
            } catch (_: InterruptedException) {
                return -1
            }
        }
    }

    /** 非阻塞探活并缓存退出码，pump 与强杀定时线程共用，保证 waitpid 只成功回收一次 */
    private fun tryExit(running: Running): Int? {
        var result: Int? = null
        synchronized(running.exitLock) {
            val cached = running.exitCode
            if (cached != null) {
                result = cached
            } else {
                val code = NativeExec.pollExit(running.pid)
                if (code != NativeExec.STILL_RUNNING) {
                    running.exitCode = code
                    result = code
                }
            }
        }
        return result
    }

    /** 把事件推回主进程 */
    private fun send(callback: IBinder, id: String, kind: Int, payload: Any) {
        val parcel = Parcel.obtain()
        try {
            parcel.writeString(id)
            parcel.writeInt(kind)
            when (kind) {
                LinuxEnvBinder.EVENT_OUTPUT -> parcel.writeByteArray(payload as ByteArray)
                LinuxEnvBinder.EVENT_EXIT -> parcel.writeInt(payload as Int)
                else -> parcel.writeString(payload.toString())
            }
            callback.transact(LinuxEnvBinder.CODE_EVENT, parcel, null, 0)
        } catch (error: Throwable) {
            // 主进程已经走了，推不出去就算了
        } finally {
            parcel.recycle()
        }
    }

    /**
     * 关闭会话：只发信号并置关闭标记，描述符由 pump 线程自己收尾关闭；
     * 优雅终止宽限 1.5 秒仍未退出则升级 SIGKILL，防止忽略 TERM 的进程长期占着 PTY。
     */
    private fun closeSession(id: String) {
        val running = sessions.remove(id) ?: return
        running.closing = true
        runCatching { NativeExec.signal(running.pid, 15) }
        syncKeepAlive()
        Thread({
            var waited = 0
            while (waited < GRACE_KILL_MS && tryExit(running) == null) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
                waited += 50
            }
            if (tryExit(running) == null) {
                runCatching { NativeExec.signal(running.pid, 9) }
            }
        }, "linux-env-reaper").apply { isDaemon = true }.start()
    }

    private fun closeRunningFd(running: Running) {
        synchronized(running) {
            if (!running.fdClosed) {
                running.fdClosed = true
                runCatching { NativeExec.closeFd(running.fd) }
            }
        }
    }

    private fun closeAll() {
        sessions.keys.toList().forEach { closeSession(it) }
    }

    /** 当前需要保活的后台会话数 */
    private fun activeKeepAliveCount(): Int = sessions.values.count { it.keepAlive && !it.closing }

    /**
     * 按 keepAlive 会话数量切换前台服务与唤醒锁：
     * - 有后台任务：提升为前台服务（specialUse）并持有 PARTIAL_WAKE_LOCK，切后台不被冻结；
     * - 没有后台任务：撤下前台通知并释放唤醒锁，服务作为普通绑定服务继续存活。
     */
    private fun syncKeepAlive() {
        val count = activeKeepAliveCount()
        var retryPromotion = false
        synchronized(keepAliveLock) {
            if (count > 0) {
                // 先拿唤醒锁：即使前台服务提升暂时失败，也尽量保持 CPU 运行
                acquireWakeLock()
                if (!foregroundActive) {
                    if (promoteForeground(count)) {
                        foregroundActive = true
                        notifiedCount = count
                        mainHandler.removeCallbacks(promoteRetry)
                    } else {
                        // 例如任务在应用已切后台时创建（Android 12+ 后台启动前台服务受限）：
                        // 定时重试，等应用回到前台时再提升成功，不再静默失效。
                        retryPromotion = true
                    }
                } else if (notifiedCount != count) {
                    notifiedCount = count
                    publishKeepAliveNotification(count)
                }
            } else {
                mainHandler.removeCallbacks(promoteRetry)
                if (foregroundActive) {
                    releaseForegroundLocked()
                } else {
                    releaseWakeLock()
                }
            }
        }
        if (retryPromotion) {
            mainHandler.removeCallbacks(promoteRetry)
            mainHandler.postDelayed(promoteRetry, PROMOTE_RETRY_MS)
        } else if (count == 0 && !bound) {
            stopSelf()
        }
    }

    private fun promoteForeground(count: Int): Boolean {
        val notification = buildKeepAliveNotification(count)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                startForeground(
                    KEEP_ALIVE_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            }.onFailure {
                Log.w("LinuxEnvService", "提升前台保活失败", it)
            }.recoverCatching {
                // 个别系统对 specialUse 类型校验异常时退回两参形式，至少先把前台身份拿到
                startForeground(KEEP_ALIVE_NOTIFICATION_ID, notification)
            }.onSuccess {
                return true
            }.onFailure {
                Log.w("LinuxEnvService", "两参前台保活也失败", it)
            }
            return false
        }
        return runCatching {
            startForeground(KEEP_ALIVE_NOTIFICATION_ID, notification)
            true
        }.getOrElse {
            Log.w("LinuxEnvService", "提升前台保活失败", it)
            false
        }
    }

    private fun publishKeepAliveNotification(count: Int) {
        runCatching {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(KEEP_ALIVE_NOTIFICATION_ID, buildKeepAliveNotification(count))
        }.onFailure { Log.w("LinuxEnvService", "更新保活通知失败", it) }
    }

    private fun releaseForeground() {
        synchronized(keepAliveLock) {
            if (foregroundActive || wakeLock != null) releaseForegroundLocked()
        }
    }

    private fun releaseForegroundLocked() {
        val wasActive = foregroundActive
        foregroundActive = false
        notifiedCount = -1
        if (wasActive) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        }
        releaseWakeLock()
    }

    private fun acquireWakeLock() {
        runCatching {
            val existing = wakeLock
            if (existing?.isHeld == true) return
            val manager = getSystemService(PowerManager::class.java) ?: return
            val lock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wmb:local_jobs")
            lock.setReferenceCounted(false)
            lock.acquire()
            wakeLock = lock
        }.onFailure { Log.w("LinuxEnvService", "获取唤醒锁失败", it) }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        wakeLock = null
        if (lock != null) {
            runCatching { if (lock.isHeld) lock.release() }
        }
    }

    private fun buildKeepAliveNotification(count: Int): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                KEEP_ALIVE_CHANNEL_ID,
                "本地服务运行中",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { setShowBadge(false) },
        )
        val contentIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, KEEP_ALIVE_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_tunnel)
            .setContentTitle("本地服务运行中")
            .setContentText("后台任务 " + count + " 个正在运行（本地 Web 服务、数据库等），切到后台仍可访问")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** 一个正在跑的会话 */
    private class Running(
        val id: String,
        val pid: Int,
        val fd: Int,
        val callback: IBinder,
        val keepAlive: Boolean = false,
    ) {
        /** 主进程已请求关闭，读取线程据此停止循环且不再回传退出事件 */
        @Volatile
        var closing: Boolean = false

        /** 保护退出码，保证 waitpid 只成功回收一次 */
        val exitLock = Any()

        /** 保护描述符的写入/调整尺寸与关闭，fd 归读取线程最终关闭 */
        @Volatile
        var fdClosed: Boolean = false

        var exitCode: Int? = null
    }

    private companion object {
        const val KEEP_ALIVE_CHANNEL_ID = "wmb_local_jobs"
        const val KEEP_ALIVE_NOTIFICATION_ID = 4211
        const val GRACE_KILL_MS = 1_500
        const val PROMOTE_RETRY_MS = 3_000L
    }
}