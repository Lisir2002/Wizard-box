package com.wizard.wmb.vpn

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** 内核压缩包解压与逐文件校验；只接受清单里声明过的单层文件名 */
object KernelArchive {

    fun extractVerified(archive: File, destDir: File, expected: List<KernelFile>) {
        if (!destDir.exists() && !destDir.mkdirs()) throw IOException("无法创建内核临时目录")
        val byName = expected.associateBy { it.name }
        val seen = mutableSetOf<String>()
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name
                if (name.contains('/') || name.contains('\\') || name == "." || name == "..") {
                    throw IOException("内核压缩包包含非法路径：$name")
                }
                val spec = byName[name] ?: throw IOException("内核压缩包包含未知文件：$name")
                if (!seen.add(name)) throw IOException("内核压缩包包含重复文件：$name")
                val target = File(destDir, name)
                val digest = MessageDigest.getInstance("SHA-256")
                var written = 0L
                val buffer = ByteArray(64 * 1024)
                FileOutputStream(target).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        written += read
                    }
                }
                val sha = digest.digest().joinToString("") { "%02x".format(it) }
                if (written != spec.size || !sha.equals(spec.sha256, ignoreCase = true)) {
                    throw IOException("内核文件校验未通过：$name")
                }
            }
        }
        val missing = expected.map { it.name }.filterNot { it in seen }
        if (missing.isNotEmpty()) throw IOException("内核压缩包缺少文件：${missing.joinToString()}")
    }
}
