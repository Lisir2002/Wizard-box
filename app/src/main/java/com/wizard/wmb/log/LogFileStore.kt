package com.wizard.wmb.log

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream

/**
 * 日志落盘：单线程异步追加，按大小与天数滚动归档。
 *
 * 目录固定写应用内部目录 filesDir/logs（无需任何存储权限），
 * 不落外部存储，避免被其它应用读取。
 */
class LogFileStore(private val context: Context, private val processPrefix: String = "app") {

    private val queue = LinkedBlockingQueue<LogRecord>(2000)
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var root: File? = null

    init {
        executor.submit {
            while (!Thread.currentThread().isInterrupted) {
                val record = queue.take()
                runCatching { append(record) }
            }
        }
    }

    fun enqueue(record: LogRecord) {
        queue.offer(record)
    }

    /**
     * 崩溃快照：独立文件，带机型与系统信息头。
     * 同步写盘——崩溃后进程可能立刻被杀，不能排进日志队列（那条线程正被消费循环占着），
     * 也不能再丢给别的异步线程赌调度时机。
     */
    fun writeCrash(record: LogRecord, deviceInfo: String, recentLines: List<String> = emptyList()) {
        val dir = ensureDir() ?: return
        val file = File(dir, "crash-$processPrefix-${CRASH_STAMP.format(Date())}.log")
        runCatching {
            FileOutputStream(file, false).bufferedWriter().use {
                it.appendLine(deviceInfo)
                it.appendLine()
                it.appendLine(record.line())
                if (recentLines.isNotEmpty()) {
                    it.appendLine()
                    it.appendLine("--- 崩溃前最近日志 ---")
                    recentLines.forEach { line -> it.appendLine(line) }
                }
            }
        }
    }

    fun currentDir(): File? = root ?: ensureDir()

    /**
     * 读取最近落盘的日志行。
     * 页面快照只存进程内的记录，重启就没了；展示与复制以文件为准才留得住历史。
     */
    fun tailLines(max: Int): List<String> {
        if (max <= 0) return emptyList()
        val dir = ensureDir() ?: return emptyList()
        // Apple 环境的 ikernel / GPU host 是原生进程，日志不会经过 WizardLogger。
        // 从 files/apple 读取尾部并给日志页预留最多三分之一行数，避免被普通日志挤掉。
        val extra = appleTailLines().let { lines ->
            val budget = (max / 3).coerceAtLeast(0)
            if (lines.size > budget) lines.takeLast(budget) else lines
        }
        val budget = (max - extra.size).coerceAtLeast(0)
        val files = dir.listFiles()
            // 主进程 app-*.log、内置 Apple 环境 apple-*.log / apple-watch-*.log，以及崩溃快照 crash-*.log
            ?.filter { it.isFile && it.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        val out = ArrayDeque<String>()
        for (file in files) {
            val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
            for (index in lines.indices.reversed()) {
                if (out.size >= budget) break
                out.addFirst(lines[index])
            }
            if (out.size >= budget) break
        }
        val merged = out.toMutableList()
        merged.addAll(extra)
        return if (merged.size > max) merged.takeLast(max) else merged
    }

    /** Apple 原生日志尾部：ikernel 输出、GPU host 输出与启动诊断快照。 */
    private fun appleTailLines(): List<String> {
        val apple = File(context.filesDir, "apple")
        if (!apple.isDirectory) return emptyList()
        val out = ArrayList<String>()
        val parts = listOf(
            "ikernel.log" to 90,
            "gpu-host.log" to 45,
            "startup-report.txt" to 90,
            "startup-trace.txt" to 60,
        )
        for ((name, limit) in parts) {
            val file = File(apple, name)
            if (!file.isFile) continue
            val lines = runCatching {
                tailText(file, 24_000).lineSequence()
                    .map { it.trimEnd() }
                    .filter { it.isNotEmpty() }
                    .toList()
                    .takeLast(limit)
            }.getOrDefault(emptyList())
            if (lines.isEmpty()) continue
            val stamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US).format(Date())
            val tag = "apple/" + name.substringBeforeLast('.')
            out.add("$stamp INFO $tag [native] --- $name ---")
            lines.forEach { out.add("$stamp INFO $tag [native] $it") }
        }
        return out
    }

    private fun tailText(file: File, maxBytes: Int): String {
        RandomAccessFile(file, "r").use { raf ->
            val length = raf.length()
            val size = minOf(length, maxBytes.toLong()).toInt()
            val bytes = ByteArray(size)
            raf.seek(length - size)
            raf.readFully(bytes)
            return String(bytes, Charsets.UTF_8)
        }
    }

    /** 日志目录里全部文件的总大小，用于日志页显示占用 */
    fun totalBytes(): Long {
        val dir = ensureDir() ?: return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** 删除全部日志文件（含归档与崩溃快照），目录保留 */
    fun clearAll() {
        val dir = ensureDir() ?: return
        dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    /** 清掉目录缓存并重新解析；目录不再依赖存储权限，保留给页面刷新用 */
    fun refreshDir(): File? {
        root = null
        return ensureDir()
    }

    private fun append(record: LogRecord) {
        val dir = ensureDir() ?: return
        val today = DAY_STAMP.format(Date())
        val file = File(dir, "$processPrefix-$today.log")
        if (file.exists() && file.length() > MAX_FILE_BYTES) {
            rotate(file, dir)
        }
        FileOutputStream(file, true).bufferedWriter().use {
            it.appendLine(record.line())
        }
        cleanup(dir)
    }

    private fun rotate(file: File, dir: File) {
        val archive = File(dir, "archive").apply { mkdirs() }
        val target = File(archive, file.name + ".gz")
        runCatching {
            FileInputStream(file).use { input ->
                GZIPOutputStream(FileOutputStream(target)).use { output ->
                    input.copyTo(output)
                }
            }
            file.delete()
        }
    }

    private fun cleanup(dir: File) {
        val now = System.currentTimeMillis()
        val files = dir.walkTopDown().filter { it.isFile }.toList()
        // 超期删除
        files.filter { now - it.lastModified() > RETAIN_MILLIS }.forEach { runCatching { it.delete() } }
        // 总量超限，从最旧开始删，删到 remaining 降回限额为止
        val total = files.filter { it.exists() }.sumOf { it.length() }
        if (total > MAX_TOTAL_BYTES) {
            var remaining = total
            files.sortedBy { it.lastModified() }.forEach {
                if (remaining <= MAX_TOTAL_BYTES) return@forEach
                val size = it.length()
                if (runCatching { it.delete() }.getOrDefault(false)) {
                    remaining -= size
                }
            }
        }
    }

    private fun ensureDir(): File? {
        root?.let { return it }
        root = appLogDir()
        return root
    }

    /** 应用专属日志目录：固定写内部 filesDir/logs，不依赖外部存储 */
    private fun appLogDir(): File? {
        // 用真实 dataDir 定位日志目录，避免实验环境自定义 Context 把日志写进模块私有目录
        val dataDir = runCatching { context.applicationInfo.dataDir }.getOrNull()
        val base = if (dataDir != null) File(dataDir, "files") else context.filesDir
        val internal = File(base, "logs")
        return internal.takeIf { it.isDirectory || it.mkdirs() }
    }

    companion object {
        private const val MAX_FILE_BYTES = 2L * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 20L * 1024 * 1024
        private val RETAIN_MILLIS = TimeUnit.DAYS.toMillis(7)
        private val DAY_STAMP = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        private val CRASH_STAMP = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    }
}
