package com.wizard.wmb.linux.qemu

import com.wizard.wmb.linux.runtime.RuntimeLogEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class VmDiagnostics(private val paths: VmPaths) {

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

    suspend fun exportDiagnostics(): Result<File> = withContext(Dispatchers.IO) {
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

                addText(
                    "summary.json",
                    org.json.JSONObject()
                        .put("exportedAtMs", System.currentTimeMillis())
                        .put("rootDir", paths.rootDir.absolutePath)
                        .put("dataDiskBytes", if (paths.dataDisk.isFile) paths.dataDisk.length() else 0)
                        .put("systemDiskBytes", if (paths.systemDisk.isFile) paths.systemDisk.length() else 0)
                        .toString(2),
                )
                addTail("manifest.json", paths.manifestFile)
                addTail("port-rules.json", paths.portRulesFile)
                addTail("logs/qemu.log", paths.qemuLog)
                addTail("logs/serial.log", paths.serialLog)
                addTail("logs/agent.log", paths.agentLog)
                addTail("logs/launch.txt", File(paths.logsDir, "launch.txt"))
            }
            out
        }
    }
}