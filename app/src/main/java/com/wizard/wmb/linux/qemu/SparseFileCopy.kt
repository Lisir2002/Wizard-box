package com.wizard.wmb.linux.qemu

import java.io.InputStream
import java.io.RandomAccessFile

/**
 * 稀疏文件复制：读取输入流时跳过全零块，用 seek 在目标文件制造空洞。
 * 用于把 APK 内置的 512MB 系统盘模板释放到 App 私有目录，实际磁盘占用仅为已写入数据块。
 */
internal object SparseFileCopy {
    private const val BUFFER_SIZE = 64 * 1024

    fun copy(input: InputStream, out: RandomAccessFile, onBytes: (Long) -> Unit = {}) {
        val buffer = ByteArray(BUFFER_SIZE)
        var position = 0L
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            if (isAllZero(buffer, read)) {
                position += read
                out.seek(position)
            } else {
                out.seek(position)
                out.write(buffer, 0, read)
                position += read
            }
            onBytes(read.toLong())
        }
        out.setLength(position)
    }

    private fun isAllZero(buffer: ByteArray, length: Int): Boolean {
        for (i in 0 until length) {
            if (buffer[i].toInt() != 0) return false
        }
        return true
    }
}