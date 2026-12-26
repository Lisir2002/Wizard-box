package com.wizard.wmb.hostbridge

import com.wizard.wmb.core.agent.ToolOutcome
import com.wizard.wmb.core.agent.multimodal.EncodedMedia
import com.wizard.wmb.core.agent.multimodal.MediaKind
import com.wizard.wmb.core.agent.multimodal.MediaMapping
import com.wizard.wmb.core.agent.multimodal.MediaTier
import com.wizard.wmb.core.agent.multimodal.PixelRect
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** 宿主桥 v1 常量：协议版本、运行文件位置与安全上限。 */
internal const val HOST_BRIDGE_PROTOCOL_VERSION = 1
internal const val HOST_BRIDGE_RUNTIME_RELATIVE_PATH = "var/lib/wizard/run/host-bridge.json"
internal const val HOST_BRIDGE_RUNTIME_SCHEMA = 1
internal const val HOST_BRIDGE_TRANSPORT_TCP = "tcp"
internal const val HOST_BRIDGE_LOOPBACK_HOST = "127.0.0.1"
internal const val HOST_BRIDGE_MAX_LINE_BYTES = 1_048_576
internal const val HOST_BRIDGE_DEFAULT_READ_TIMEOUT_MS = 5_000L
internal const val HOST_BRIDGE_DEFAULT_METHOD_TIMEOUT_MS = 5_000L
internal const val HOST_BRIDGE_DEFAULT_MAX_CONCURRENCY = 8

/** 传输层绑定结果：TCP 回环当前使用 host=127.0.0.1 + 系统分配端口；未来可扩展 Unix socket/WSS。 */
internal data class HostBridgeEndpoint(
    val transport: String,
    val host: String,
    val port: Int,
)

/** 一次启动的完整绑定信息（endpoint + 本进程随机 token），用于写 runtime 文件与校验请求。 */
internal data class HostBridgeBinding(
    val endpoint: HostBridgeEndpoint,
    val token: String,
) {
    fun runtimeJson(): String = JSONObject()
        .put("schema", HOST_BRIDGE_RUNTIME_SCHEMA)
        .put("transport", endpoint.transport)
        .put("host", endpoint.host)
        .put("port", endpoint.port)
        .put("token", token)
        .toString()
}

/** 请求认证并解析参数后传给具体方法的上下文。 */
internal data class HostBridgeRequestContext(
    val workspaceId: String,
    val taskId: String,
    val method: String,
)

/**
 * 可挂载到宿主桥的业务方法：allowedParams 声明除 workspace_id/task_id 外允许的额外参数；
 * validate 可选，返回非空字符串表示参数校验失败（由协议层统一转 invalid_params）。
 */
internal class HostBridgeMethodSpec(
    val allowedParams: Set<String> = emptySet(),
    val validate: ((JSONObject) -> String?)? = null,
    val handler: suspend (params: JSONObject, context: HostBridgeRequestContext) -> ToolOutcome,
)

/** transport 抽象：每次连接由协议层读取多行请求并逐行响应。 */
internal interface HostBridgeConnection {
    /** 读取一行 UTF-8 文本；EOF 返回 null；超过 maxBytes 或读超时抛专用异常。 */
    suspend fun readLine(maxBytes: Int, timeoutMs: Long): String?
    suspend fun writeLine(line: String)
    fun close()
}

/** 可替换的宿主桥传输层（当前实现：127.0.0.1 随机端口 TCP）。 */
internal interface HostBridgeTransport {
    val name: String
    suspend fun start(onConnection: suspend (HostBridgeConnection) -> Unit): HostBridgeEndpoint
    fun close()
}

internal class HostBridgeLineTooLargeException : Exception()
internal class HostBridgeReadTimeoutException : Exception()
internal class HostBridgeStartException(message: String) : Exception(message)

/** 生成每进程独立的高熵 token（32 字节随机数的 URL-safe Base64，无填充）。 */
internal fun generateHostBridgeToken(): String {
    val bytes = ByteArray(32)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

/** 常量时间比较 token，避免逐字符比较泄露前缀信息。 */
internal fun constantTimeTokenEquals(expected: String, actual: String): Boolean {
    if (expected.isEmpty()) return false
    return MessageDigest.isEqual(
        expected.toByteArray(Charsets.UTF_8),
        actual.toByteArray(Charsets.UTF_8),
    )
}

internal object HostBridgeRuntimeFile {
    private const val DIR_PERMISSIONS = "rwx------"
    private const val FILE_PERMISSIONS = "rw-------"

    /** 原子写入 runtime 文件：目录 0700、文件 0600；覆盖旧绑定，避免读到半截 JSON。 */
    fun write(file: File, binding: HostBridgeBinding) {
        val target = file.absoluteFile
        val dir = target.parentFile ?: throw IOException("宿主桥运行时文件缺少父目录")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建宿主桥运行目录")
        if (!dir.isDirectory) throw IOException("宿主桥运行路径不是目录")
        applyOwnerOnly(dir, DIR_PERMISSIONS)

        val temp = File(dir, ".host-bridge-${System.nanoTime()}.tmp")
        try {
            val tempPath = temp.toPath()
            try {
                Files.createFile(
                    tempPath,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FILE_PERMISSIONS)),
                )
            } catch (_: Exception) {
                if (!temp.createNewFile()) throw IOException("无法创建宿主桥运行时临时文件")
                applyOwnerOnly(temp, FILE_PERMISSIONS)
            }
            Files.newOutputStream(
                tempPath,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING,
            ).use { out ->
                out.write((binding.runtimeJson() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            }
            applyOwnerOnly(temp, FILE_PERMISSIONS)
            try {
                Files.move(
                    tempPath,
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Exception) {
                Files.move(tempPath, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            applyOwnerOnly(target, FILE_PERMISSIONS)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** 仅删除仍属于本次 token 的 runtime 文件，避免旧实例关闭时误删新绑定。 */
    fun deleteIfOwned(file: File, token: String) {
        if (!file.isFile || token.isEmpty()) return
        val owned = runCatching {
            JSONObject(file.readText(Charsets.UTF_8)).optString("token") == token
        }.getOrDefault(false)
        if (owned) file.delete()
    }

    private fun applyOwnerOnly(file: File, permissions: String) {
        try {
            Files.setPosixFilePermissions(file.toPath(), PosixFilePermissions.fromString(permissions))
        } catch (_: Exception) {
            val executable = permissions.startsWith("rwx")
            file.setReadable(false, false)
            file.setWritable(false, false)
            file.setExecutable(false, false)
            file.setReadable(true, true)
            file.setWritable(true, true)
            if (executable) file.setExecutable(true, true)
        }
    }
}

/** EncodedMedia 与宿主桥 JSON 的统一编解码（响应 media 数组与输出信封共用格式）。 */
internal object HostBridgeMediaCodec {
    fun encode(media: List<EncodedMedia>): JSONArray = JSONArray().apply { media.forEach { put(encodeOne(it)) } }

    fun encodeOne(media: EncodedMedia): JSONObject = JSONObject()
        .put("id", media.id)
        .put("originalName", media.originalName)
        .put("mimeType", media.mimeType)
        .put("base64", media.base64)
        .put("kind", media.kind.name)
        .put("width", media.width)
        .put("height", media.height)
        .put("tier", media.tier.name)
        .put(
            "mapping",
            media.mapping?.let { mapping ->
                JSONObject()
                    .put("sourceWidth", mapping.sourceWidth)
                    .put("sourceHeight", mapping.sourceHeight)
                    .put("sourceX", mapping.sourceX)
                    .put("sourceY", mapping.sourceY)
                    .put("sourceRegionWidth", mapping.sourceRegionWidth)
                    .put("sourceRegionHeight", mapping.sourceRegionHeight)
                    .put("scale", mapping.scale.toDouble())
                    .put("partial", mapping.partial)
            } ?: JSONObject.NULL,
        )
        .put("sourceAttachmentId", media.sourceAttachmentId)
        .put("sliceIndex", media.sliceIndex)
        .put("totalBlocks", media.totalBlocks)
        .put("planTag", media.planTag)
        .put("frameIndex", media.frameIndex)
        .put("totalFrames", media.totalFrames)
        .put("videoTimestampMs", media.videoTimestampMs)

    /** 严格解码 media 数组；任一字段类型错误、枚举非法或 base64 损坏均抛 IllegalArgumentException（失败关闭）。 */
    fun decodeArray(array: JSONArray): List<EncodedMedia> {
        val result = ArrayList<EncodedMedia>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.opt(i) as? JSONObject ?: throw IllegalArgumentException("media[$i] 必须是对象")
            result += decodeOne(obj, i)
        }
        return result
    }

    private fun decodeOne(obj: JSONObject, index: Int): EncodedMedia {
        fun str(key: String, allowEmpty: Boolean = false): String {
            val value = obj.opt(key) as? String ?: throw IllegalArgumentException("media[$index].$key 必须是字符串")
            if (!allowEmpty && value.isEmpty()) throw IllegalArgumentException("media[$index].$key 不能为空")
            return value
        }
        fun int(key: String): Int {
            val value = obj.opt(key)
            if (value !is Number || value is Boolean) throw IllegalArgumentException("media[$index].$key 必须是整数")
            val long = value.toLong()
            if (long < Int.MIN_VALUE || long > Int.MAX_VALUE) throw IllegalArgumentException("media[$index].$key 超出范围")
            return long.toInt()
        }
        fun long(key: String): Long {
            val value = obj.opt(key)
            if (value !is Number || value is Boolean) throw IllegalArgumentException("media[$index].$key 必须是整数")
            return value.toLong()
        }
        val base64 = str("base64", allowEmpty = true)
        try {
            Base64.getDecoder().decode(base64)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("media[$index].base64 不是合法 Base64")
        }
        val kind = try {
            MediaKind.valueOf(str("kind"))
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("media[$index].kind 不受支持")
        }
        val tier = try {
            MediaTier.valueOf(str("tier"))
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("media[$index].tier 不受支持")
        }
        val rawMapping = obj.opt("mapping")
        val mapping = when (rawMapping) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                fun mInt(key: String): Int {
                    val value = rawMapping.opt(key)
                    if (value !is Number || value is Boolean) throw IllegalArgumentException("media[$index].mapping.$key 必须是整数")
                    return value.toInt()
                }
                val scaleRaw = rawMapping.opt("scale")
                if (scaleRaw !is Number || scaleRaw is Boolean) throw IllegalArgumentException("media[$index].mapping.scale 必须是数字")
                val partialRaw = rawMapping.opt("partial")
                if (partialRaw !is Boolean) throw IllegalArgumentException("media[$index].mapping.partial 必须是布尔值")
                MediaMapping(
                    sourceWidth = mInt("sourceWidth"),
                    sourceHeight = mInt("sourceHeight"),
                    sourceX = mInt("sourceX"),
                    sourceY = mInt("sourceY"),
                    sourceRegionWidth = mInt("sourceRegionWidth"),
                    sourceRegionHeight = mInt("sourceRegionHeight"),
                    scale = scaleRaw.toFloat(),
                    partial = partialRaw,
                )
            }
            else -> throw IllegalArgumentException("media[$index].mapping 必须是对象或 null")
        }
        return EncodedMedia(
            id = str("id"),
            originalName = str("originalName"),
            mimeType = str("mimeType"),
            base64 = base64,
            kind = kind,
            width = int("width"),
            height = int("height"),
            tier = tier,
            mapping = mapping,
            sourceAttachmentId = str("sourceAttachmentId", allowEmpty = true),
            sliceIndex = int("sliceIndex"),
            totalBlocks = int("totalBlocks"),
            planTag = str("planTag", allowEmpty = true),
            frameIndex = int("frameIndex"),
            totalFrames = int("totalFrames"),
            videoTimestampMs = long("videoTimestampMs"),
        )
    }
}

/** 请求额外参数的严格校验与默认值解析；各方法规则与 Kotlin 原 AgentTool 参数定义保持一致。 */
internal object HostBridgeParams {
    private val methodsWithId = setOf("attachment.inspect", "attachment.extract", "attachment.read", "attachment.import", "image.slice", "video.frames")

    fun validate(method: String, params: JSONObject): String? {
        if (method in methodsWithId) {
            requireNonEmptyString(params, "id")?.let { return it }
        }
        return when (method) {
            "attachment.list", "attachment.inspect", "attachment.extract" -> null
            "attachment.read" -> validateOptionalInts(params, listOf("start_line", "end_line"))
            "attachment.import" -> optionalString(params, "target")
            "document.extract" -> validateDocumentExtract(params)
            "image.slice" -> validateImageSlice(params)
            "video.frames" -> validateInts(params, listOf("interval_seconds", "start_seconds", "end_seconds", "cursor", "limit"))
            "job.run" -> validateJob(params)
            else -> null
        }
    }

    private fun validateDocumentExtract(params: JSONObject): String? {
        val path = params.opt("path")
        val id = params.opt("id")
        if (path != null && path !is String) return "参数 path 必须是字符串"
        if (id != null && id !is String) return "参数 id 必须是字符串"
        val pathText = (path as? String).orEmpty().trim()
        val idText = (id as? String).orEmpty().trim()
        if (pathText.isEmpty() && idText.isEmpty()) return "需要提供 path 或 id（二选一）"
        if (pathText.isNotEmpty() && idText.isNotEmpty()) return "path 与 id 只能二选一"
        optionalString(params, "file")?.let { return it }
        optionalString(params, "format")?.let { return it }
        return validateOptionalInts(params, listOf("offset", "limit"))
    }

    private fun validateImageSlice(params: JSONObject): String? {
        val region = params.opt("region")
        if (region != null && region != JSONObject.NULL) {
            val obj = region as? JSONObject ?: return "参数 region 必须是对象"
            for (key in listOf("x", "y", "w", "h")) {
                if (!isIntegral(obj.opt(key))) return "参数 region.$key 必须是整数"
            }
        }
        return validateOptionalInts(params, listOf("block_height", "overlap", "cursor", "limit"))
    }

    private fun validateJob(params: JSONObject): String? {
        val action = params.opt("action")
        if (action !is String || action.trim().isEmpty()) return "参数 action 必须是非空字符串"
        optionalString(params, "command")?.let { return it }
        optionalString(params, "id")?.let { return it }
        val offset = params.opt("offset")
        if (offset != null && offset != JSONObject.NULL && !isIntegral(offset)) return "参数 offset 必须是整数"
        return validateOptionalInts(params, listOf("lines"))
    }

    private fun validateInts(params: JSONObject, keys: List<String>): String? = validateOptionalInts(params, keys)

    private fun validateOptionalInts(params: JSONObject, keys: List<String>): String? {
        for (key in keys) {
            intError(params, key, key)?.let { return it }
        }
        return null
    }

    private fun intError(obj: JSONObject, key: String, label: String): String? {
        val value = obj.opt(key)
        if (value == null || value == JSONObject.NULL) return null
        if (!isIntegral(value)) return "参数 $label 必须是整数"
        return null
    }

    private fun isIntegral(value: Any?): Boolean = when (value) {
        is Int, is Long, is Short, is Byte -> true
        is Double -> value.isFinite() && value == Math.floor(value)
        is Float -> value.isFinite() && value == Math.floor(value.toDouble()).toFloat()
        else -> false
    }

    private fun optionalString(params: JSONObject, key: String): String? {
        val value = params.opt(key)
        if (value == null || value == JSONObject.NULL) return null
        if (value !is String) return "参数 $key 必须是字符串"
        return null
    }

    private fun requireNonEmptyString(params: JSONObject, key: String): String? {
        val value = params.opt(key)
        if (value !is String || value.trim().isEmpty()) return "参数 $key 必须是非空字符串"
        return null
    }

    fun string(params: JSONObject, key: String): String = (params.opt(key) as? String).orEmpty()

    fun stringOr(params: JSONObject, key: String, default: String): String {
        val value = params.opt(key)
        return if (value is String) value else default
    }

    fun intOr(params: JSONObject, key: String, default: Int): Int {
        val value = params.opt(key)
        return if (value is Number && value !is Boolean) value.toInt() else default
    }

    fun longOr(params: JSONObject, key: String, default: Long): Long {
        val value = params.opt(key)
        return if (value is Number && value !is Boolean) value.toLong() else default
    }

    fun regionOrNull(params: JSONObject): PixelRect? {
        val region = params.opt("region")
        if (region !is JSONObject) return null
        return PixelRect(
            x = region.optInt("x", 0),
            y = region.optInt("y", 0),
            width = region.optInt("w", 0),
            height = region.optInt("h", 0),
        )
    }
}

/** 把 ToolOutcome 编码为宿主桥成功 result 对象：统一包含 output/isError/artifact/media/visionRefused。 */
internal fun ToolOutcome.toBridgeResultJson(): JSONObject = JSONObject()
    .put("output", output)
    .put("isError", isError)
    .put("artifact", artifact)
    .put("media", HostBridgeMediaCodec.encode(media))
    .put("visionRefused", visionRefused)
