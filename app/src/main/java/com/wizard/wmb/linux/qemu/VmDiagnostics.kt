package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.RuntimeLogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VmDiagnostics(private val paths: VmPaths) {

    private val crashLogFile: File get() = File(paths.diagnosticsDir, "crashes.jsonl")

    suspend fun logs(tail: Int = 200): List<RuntimeLogEntry> = withContext(Dispatchers.IO) {
        val limit = tail.coerceIn(1, 2000)
        val result = mutableListOf<RuntimeLogEntry>()
        listOf(
            "qemu" to paths.qemuLog,
            "serial" to paths.serialLog,
            "agent" to paths.agentLog,
        ).forEach { (source, file) ->
            val text = runCatching { if (file.isFile) file.readText().takeLast(512 * 1024) else "" }.getOrDefault("")
            if (text.isBlank()) return@forEach
            val lines = text.lines().filter { it.isNotBlank() }.takeLast(limit)
            val ts = file.lastModified()
            val level = if (source == "qemu" && lines.any { it.contains("error", ignoreCase = true) }) "error" else "info"
            lines.forEach { result += RuntimeLogEntry(ts, source, level, it) }
        }
        result.takeLast(limit)
    }

    /** 追加一条异常退出记录，供崩溃恢复与诊断包导出使用。 */
    suspend fun recordCrash(info: VmCrashInfo): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            paths.diagnosticsDir.mkdirs()
            crashLogFile.appendText(info.toJson().toString() + "\n", Charsets.UTF_8)
            // 控制记录文件体积，只保留最近 50 条
            val lines = crashLogFile.readLines().filter { it.isNotBlank() }
            if (lines.size > MAX_CRASH_RECORDS) {
                crashLogFile.writeText(lines.takeLast(MAX_CRASH_RECORDS).joinToString("\n") + "\n", Charsets.UTF_8)
            }
            true
        }.getOrDefault(false)
    }

    suspend fun recentCrashes(limit: Int = 10): List<VmCrashInfo> = withContext(Dispatchers.IO) {
        runCatching {
            if (!crashLogFile.isFile) return@runCatching emptyList()
            crashLogFile.readLines()
                .filter { it.isNotBlank() }
                .takeLast(limit.coerceIn(1, MAX_CRASH_RECORDS))
                .mapNotNull { line ->
                    runCatching { VmCrashInfo.fromJson(JSONObject(line)) }.getOrNull()
                }
                .reversed()
        }.getOrDefault(emptyList())
    }

    suspend fun exportDiagnostics(
        summaryExtra: JSONObject? = null,
        extraTextFiles: Map<String, String> = emptyMap(),
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            paths.diagnosticsDir.mkdirs()
            val out = File(paths.diagnosticsDir, "wmb-vm-diagnostics-" + System.currentTimeMillis() + ".zip")
            ZipOutputStream(out.outputStream().buffered()).use { zip ->
                fun addText(name: String, text: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(text.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }

                fun addTail(name: String, file: File, maxBytes: Int = 256 * 1024) {
                    if (!file.isFile) return
                    val text = runCatching {
                        val bytes = file.readBytes()
                        val slice = if (bytes.size > maxBytes) bytes.copyOfRange(bytes.size - maxBytes, bytes.size) else bytes
                        String(slice, Charsets.UTF_8)
                    }.getOrDefault("")
                    if (text.isNotEmpty()) addText(name, text)
                }

                val summary = JSONObject()
                    .put("exportedAtMs", System.currentTimeMillis())
                    .put("rootDir", paths.rootDir.absolutePath)
                    .put("dataDiskBytes", if (paths.dataDisk.isFile) paths.dataDisk.length() else 0)
                    .put("systemDiskBytes", if (paths.systemDisk.isFile) paths.systemDisk.length() else 0)
                summaryExtra?.let { extra ->
                    val keys = extra.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        summary.put(key, extra.opt(key))
                    }
                }
                addText("summary.json", summary.toString(2))
                addTail("manifest.json", paths.manifestFile)
                addTail("port-rules.json", paths.portRulesFile)
                addTail("crashes.jsonl", crashLogFile)
                addTail("logs/qemu.log", paths.qemuLog)
                addTail("logs/serial.log", paths.serialLog)
                addTail("logs/agent.log", paths.agentLog)
                addTail("logs/launch.txt", File(paths.logsDir, "launch.txt"))
                extraTextFiles.forEach { (name, text) ->
                    if (text.isNotBlank()) addText(name, text)
                }
            }
            out
        }
    }

    companion object {
        private const val MAX_CRASH_RECORDS = 50
    }
}