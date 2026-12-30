package com.wizard.wmb.log

import android.content.Context
import android.util.Log
import com.wizard.wmb.BuildConfig

/**
 * 全局日志门面：双写内存环形缓冲（页面快照）与滚动文件（落盘排查），
 * 同时映射到系统 logcat，开发期可直接抓现场。
 *
 * 发布构建（!BuildConfig.DEBUG）丢弃 DEBUG，但 INFO 及以上仍写内存与文件，
 * 便于用户分享日志排查问题；logcat 只保留 WARN 及以上，避免刷屏。
 */
object WizardLogger {

    private const val RING_SIZE = 500
    private val ring = ArrayDeque<LogRecord>(RING_SIZE)

    @Volatile
    private var store: LogFileStore? = null

    /**
     * 按进程初始化日志落盘；[processPrefix] 决定文件前缀，避免主进程与 :idroid / :idroid_watch
     * 并发写同一个文件：主进程 app-*、Apple 环境 apple-*、手表侧 apple-watch-*。
     */
    fun init(context: Context, processPrefix: String = "app") {
        if (store == null) {
            val app = context.applicationContext ?: context
            store = LogFileStore(app, processPrefix)
        }
    }

    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        // 发布构建丢弃 DEBUG；INFO 及以上保留到快照与文件，logcat 另按级别过滤
        if (!BuildConfig.DEBUG && level == LogLevel.DEBUG) return
        val record = LogRecord(
            timestamp = System.currentTimeMillis(),
            level = level,
            tag = tag,
            thread = Thread.currentThread().name,
            message = message,
            throwable = throwable?.stackTraceToString(),
        )
        synchronized(ring) {
            ring.addLast(record)
            while (ring.size > RING_SIZE) ring.removeFirst()
        }
        store?.enqueue(record)
        if (BuildConfig.DEBUG || level.syslog <= LogLevel.WARN.syslog) {
            when (level) {
                LogLevel.DEBUG -> Log.d(tag, message, throwable)
                LogLevel.INFO -> Log.i(tag, message, throwable)
                LogLevel.WARN -> Log.w(tag, message, throwable)
                LogLevel.ERROR -> Log.e(tag, message, throwable)
                LogLevel.FATAL -> Log.wtf(tag, message, throwable)
            }
        }
    }

    fun snapshot(): List<LogRecord> = synchronized(ring) { ring.toList() }

    /**
     * 最近日志行，以落盘文件为准，进程重启后仍能看到历史；
     * 文件还没有内容时退回进程内的环形缓冲。
     */
    fun tailLines(max: Int): List<String> {
        val lines = store?.tailLines(max).orEmpty()
        if (lines.isNotEmpty()) return lines
        return snapshot().takeLast(max).map { it.line() }
    }

    fun currentStore(): LogFileStore? = store

    fun clear() {
        synchronized(ring) { ring.clear() }
    }

    /** 清空内存快照与已落盘日志文件 */
    fun clearAll() {
        synchronized(ring) { ring.clear() }
        store?.clearAll()
    }

    fun d(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.DEBUG, tag, message, throwable)

    fun i(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.INFO, tag, message, throwable)

    fun w(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.WARN, tag, message, throwable)

    fun e(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.ERROR, tag, message, throwable)

    fun f(tag: String, message: String, throwable: Throwable? = null) =
        log(LogLevel.FATAL, tag, message, throwable)
}
