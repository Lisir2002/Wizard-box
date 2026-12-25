package com.wizard.wmb.vpn

import org.json.JSONArray
import org.json.JSONObject

/** 内核包里的一个文件：部署后文件名、解压后大小与 SHA-256 */
data class KernelFile(
    val name: String,
    val size: Long,
    val sha256: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("size", size)
        .put("sha256", sha256)

    companion object {
        fun fromJson(json: JSONObject): KernelFile? = runCatching {
            val name = json.getString("name")
            if (name.isBlank() || name.contains('/') || name.contains('\\') || name == "..") return null
            val size = json.getLong("size")
            val sha = json.getString("sha256").lowercase()
            if (size <= 0L || sha.length != 64) return null
            KernelFile(name, size, sha)
        }.getOrNull()
    }
}

/**
 * 一份内核发布包：VPN 核心动态库与 Geo 规则数据打成一个压缩包，
 * 清单记录压缩包与包内每个文件的大小和 SHA-256。
 */
data class KernelPackage(
    val tag: String,
    val url: String,
    val bundleSize: Long,
    val bundleSha256: String,
    val files: List<KernelFile>,
) {

    /** 解压后部署占用的总大小 */
    val installSize: Long get() = files.sumOf { it.size }

    fun file(name: String): KernelFile? = files.firstOrNull { it.name == name }

    fun toJson(): String {
        val array = JSONArray()
        files.forEach { array.put(it.toJson()) }
        return JSONObject()
            .put("tag", tag)
            .put("url", url)
            .put("bundleSize", bundleSize)
            .put("bundleSha256", bundleSha256)
            .put("files", array)
            .toString()
    }

    companion object {
        /** 清单字段缺失或格式不对时返回 null，由调用方按失败处理 */
        fun fromJson(text: String): KernelPackage? = runCatching {
            val json = JSONObject(text)
            val rawFiles = json.getJSONArray("files")
            val files = (0 until rawFiles.length()).map { index ->
                val item = rawFiles.optJSONObject(index) ?: return null
                KernelFile.fromJson(item) ?: return null
            }
            if (files.isEmpty()) return null
            if (files.map { it.name }.toSet().size != files.size) return null
            val size = json.getLong("bundleSize")
            val sha = json.getString("bundleSha256").lowercase()
            if (size <= 0L || sha.length != 64) return null
            KernelPackage(
                tag = json.getString("tag"),
                url = json.getString("url"),
                bundleSize = size,
                bundleSha256 = sha,
                files = files,
            )
        }.getOrNull()
    }
}
