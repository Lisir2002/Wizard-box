package com.github.kr328.clash.core.bridge

import android.content.Context
import android.net.Uri
import java.io.FileNotFoundException

/** 桥接层按类名反射打开的 content:// 配置来源，本应用只从本地文件加载，保留以满 JNI 符号解析 */
object Content {
    @JvmStatic
    fun open(url: String): Int {
        val uri = Uri.parse(url)
        if (uri.scheme != "content") throw UnsupportedOperationException("Unsupported scheme ${uri.scheme}")
        val ctx = Bridge.context ?: throw FileNotFoundException("$url not found")
        return ctx.contentResolver.openFileDescriptor(uri, "r")?.detachFd()
            ?: throw FileNotFoundException("$url not found")
    }
}
