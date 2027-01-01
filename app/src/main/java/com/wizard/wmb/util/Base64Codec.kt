package com.wizard.wmb.util

import java.io.ByteArrayOutputStream

/**
 * 纯 Kotlin 的 Base64 编解码，替代 Android 8.0 才提供的 java.util.Base64。
 * 覆盖标准、URL-safe 与宽松 MIME（忽略空白和其他非字母字符）三种解码方式。
 */
internal object Base64Codec {
    private const val STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encodeToString(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder(((bytes.size + 2) / 3) * 4)
        var index = 0
        while (index < bytes.size) {
            val b0 = bytes[index].toInt() and 0xFF
            val b1 = if (index + 1 < bytes.size) bytes[index + 1].toInt() and 0xFF else 0
            val b2 = if (index + 2 < bytes.size) bytes[index + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(STANDARD[(triple ushr 18) and 0x3F])
            out.append(STANDARD[(triple ushr 12) and 0x3F])
            if (index + 1 < bytes.size) out.append(STANDARD[(triple ushr 6) and 0x3F]) else out.append('=')
            if (index + 2 < bytes.size) out.append(STANDARD[triple and 0x3F]) else out.append('=')
            index += 3
        }
        return out.toString()
    }

    fun decode(input: String): ByteArray = decodeInternal(input, STANDARD, ignoreOther = false)

    fun decodeUrl(input: String): ByteArray = decodeInternal(input, URL_SAFE, ignoreOther = false)

    fun decodeMime(input: String): ByteArray = decodeInternal(input, STANDARD, ignoreOther = true)

    private fun decodeInternal(input: String, alphabet: String, ignoreOther: Boolean): ByteArray {
        val out = ByteArrayOutputStream(input.length * 3 / 4)
        var buffer = 0
        var bits = 0
        for (ch in input) {
            if (ch == '=') break
            val value = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a' + 26
                in '0'..'9' -> ch - '0' + 52
                '+' -> if (alphabet === STANDARD) 62 else -1
                '/' -> if (alphabet === STANDARD) 63 else -1
                '-' -> if (alphabet === URL_SAFE) 62 else -1
                '_' -> if (alphabet === URL_SAFE) 63 else -1
                else -> -1
            }
            if (value < 0) {
                if (ignoreOther) continue
                throw IllegalArgumentException("非法 Base64 字符")
            }
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer ushr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
