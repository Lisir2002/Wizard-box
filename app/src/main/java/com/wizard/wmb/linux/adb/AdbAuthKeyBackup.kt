package com.wizard.wmb.linux.adb

import java.io.File
import java.io.FileOutputStream

/**
 * ADB 主机私钥的应用私有备份。
 *
 * 主副本仍保存在 guest 数据盘的 /root/.adb/adbkey；该备份用于覆盖数据盘缺失、系统盘重建或
 * 刚配对后 VM 被进程重启杀掉的边界场景，确保手机已经授权的同一把主机密钥不会丢失，
 * 从而避免每次重启应用都要重新输入配对码。清除授权时会与 guest 密钥一并删除。
 */
class AdbAuthKeyBackup(private val dir: File) {
    private val keyFile = File(dir, "adbkey")

    fun read(): ByteArray? {
        return try {
            if (!keyFile.isFile) return null
            val length = keyFile.length()
            if (length < MIN_KEY_BYTES || length > MAX_KEY_BYTES) return null
            val bytes = keyFile.readBytes()
            if (!looksLikePrivateKey(bytes)) null else bytes
        } catch (_: Exception) {
            null
        }
    }

    fun save(bytes: ByteArray): Boolean {
        if (bytes.size < MIN_KEY_BYTES || bytes.size > MAX_KEY_BYTES || !looksLikePrivateKey(bytes)) return false
        return try {
            if (!dir.exists() && !dir.mkdirs()) return false
            val tmp = File(dir, "adbkey.tmp")
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            restrictPermissions(tmp)
            if (keyFile.exists() && !keyFile.delete()) return false
            if (!tmp.renameTo(keyFile)) {
                tmp.copyTo(keyFile, overwrite = true)
                tmp.delete()
            }
            restrictPermissions(keyFile)
            true
        } catch (_: Exception) {
            runCatching { File(dir, "adbkey.tmp").delete() }
            false
        }
    }

    fun clear() {
        runCatching { keyFile.delete() }
        runCatching { File(dir, "adbkey.tmp").delete() }
    }

    fun file(): File = keyFile

    private fun looksLikePrivateKey(bytes: ByteArray): Boolean {
        val text = String(bytes, Charsets.US_ASCII)
        return text.contains("-----BEGIN") && text.contains("PRIVATE KEY-----")
    }

    private fun restrictPermissions(file: File) {
        runCatching {
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
        }
    }

    companion object {
        const val MIN_KEY_BYTES = 200
        const val MAX_KEY_BYTES = 32_768
    }
}