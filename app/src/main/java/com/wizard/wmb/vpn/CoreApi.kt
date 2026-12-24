package com.wizard.wmb.vpn

import com.wizard.wmb.log.WizardLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 内核的控制接口。内核启动后在本机回环地址提供 RESTful 与 WebSocket 接口，
 * 节点选择、延迟测试和实时速率都从这里取。
 */
/** 内核实际生效的隧道配置 */
data class TunState(
    val enable: Boolean,
    val stack: String,
    val device: String,
    val fileDescriptor: Int?,
)

class CoreApi(private val secret: String) {

    private val client: OkHttpClient = OkHttpClient.Builder()
        // 节点探测会并发请求同一控制接口地址，放宽每主机并发上限
        .dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 32
        })
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        // 只允许 https 内部跳转，禁止被重定向降级到明文
        .followSslRedirects(false)
        .build()

    /** 单次节点延迟探测结果：成功带毫秒数，失败带内核给出的原因 */
    data class DelayResult(val delayMs: Int?, val error: String?) {
        val ok: Boolean get() = delayMs != null
    }

    /**
     * 通过内核真实代理一次节点（目标 204），返回延迟或失败原因。
     * 节点域名解析失败、握手超时都会如实反映在结果里。
     */
    suspend fun delayDetail(name: String, timeoutMillis: Int = 2500): DelayResult =
        withContext(Dispatchers.IO) {
            val url = BASE.toHttpUrl().newBuilder()
                .addPathSegment("proxies")
                .addPathSegment(name)
                .addPathSegment("delay")
                .addQueryParameter("url", DELAY_TEST_URL)
                .addQueryParameter("timeout", timeoutMillis.toString())
                .build()
            val request = Request.Builder().url(url).get().build()
            call(request) { response ->
                val body = response.body?.string().orEmpty()
                val json = runCatching { JSONObject(body) }.getOrNull()
                if (response.isSuccessful) {
                    val delay = json?.optInt("delay", -1) ?: -1
                    if (delay > 0) DelayResult(delay, null)
                    else DelayResult(null, json?.optString("message")?.takeIf { it.isNotBlank() } ?: "节点无响应")
                } else {
                    val message = json?.optString("message")?.takeIf { it.isNotBlank() }
                        ?: "HTTP ${response.code}"
                    DelayResult(null, message)
                }
            } ?: DelayResult(null, "控制接口无响应")
        }

    /** 读取单个节点的延迟，单位毫秒；失败返回 null */
    suspend fun delay(name: String, timeoutMillis: Int = 3000): Int? =
        delayDetail(name, timeoutMillis).delayMs

    /** 读取分组当前选中的名称；非分组或失败返回 null */
    suspend fun groupNow(group: String): String? = withContext(Dispatchers.IO) {
        val url = BASE.toHttpUrl().newBuilder()
            .addPathSegment("proxies")
            .addPathSegment(group)
            .build()
        val request = Request.Builder().url(url).get().build()
        call(request) { response ->
            if (!response.isSuccessful) return@call null
            JSONObject(response.body?.string().orEmpty())
                .optString("now")
                .takeIf { it.isNotBlank() }
        }
    }

    /** 在指定分组里选中节点 */
    suspend fun select(group: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val url = BASE.toHttpUrl().newBuilder()
            .addPathSegment("proxies")
            .addPathSegment(group)
            .build()
        val body = """{"name":${JSONObject.quote(name)}}""".toRequestBody(JSON_MEDIA)
        val request = Request.Builder().url(url).put(body).build()
        call(request) { response -> response.isSuccessful } ?: false
    }

    /** 读取内核的全部分组与节点结构；控制接口不可用时返回 null */
    internal suspend fun proxies(): Map<String, NodeGroupPlanner.ProxyInfo>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("proxies").build())
            .get()
            .build()
        call(request) { response ->
            if (!response.isSuccessful) return@call null
            NodeGroupPlanner.parseProxies(response.body?.string().orEmpty())
        }
    }

    /**
     * 选中节点：按控制接口里的实际分组结构找到承载该节点的选择分组并切换。
     * 分组可能嵌套（主分组 -> 子分组 -> 节点），由内向外依次写入；
     * 切换后关闭已有连接，避免长连接继续走旧节点。
     */
    suspend fun selectNode(mainGroup: String?, name: String): Boolean = withContext(Dispatchers.IO) {
        val map = proxies()
        if (map == null) {
            // 拿不到分组结构时退回默认分组名
            return@withContext select(DEFAULT_GROUP, name)
        }
        val path = NodeGroupPlanner.plan(map, mainGroup, name) ?: return@withContext false
        selectPath(path, name)
    }

    /** 只在指定分组内切换节点，用于修复某个规则分组当前指向的死节点 */
    suspend fun selectFrom(root: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val map = proxies() ?: return@withContext false
        val path = NodeGroupPlanner.planFrom(map, root, name) ?: return@withContext false
        selectPath(path, name)
    }

    private suspend fun selectPath(path: List<String>, name: String): Boolean {
        for (index in path.indices.reversed()) {
            val group = path[index]
            val target = if (index == path.lastIndex) name else path[index + 1]
            if (!select(group, target)) return false
        }
        // 写入返回成功不等于真的生效：回读分组 now 字段确认链路每一层都切到了目标
        val expected = if (path.size == 1) name else path[1]
        if (groupNow(path.first()) != expected) {
            WizardLogger.w("CoreApi", "节点选择未生效：${path.first()} 当前不是 $expected")
            return false
        }
        closeConnections()
        return true
    }

    /** 关闭内核当前已有的连接，让新的选节点/规则立即生效 */
    suspend fun closeConnections(): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("connections").build())
            .delete()
            .build()
        call(request) { response -> response.isSuccessful } ?: false
    }

    /** 订阅实时速率，回调参数为每秒上下行字节数 */
    fun traffic(onSpeed: (up: Long, down: Long) -> Unit): WebSocket {
        val request = Request.Builder()
            .url("ws://$CONTROLLER/traffic")
            .header("Authorization", "Bearer $secret")
            .build()
        return client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching {
                        val json = JSONObject(text)
                        onSpeed(json.optLong("up"), json.optLong("down"))
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // 鉴权失败（401/403）保持凭据直接结束，不做无鉴权重连，避免降级裸奔
                    if (response?.code == 401 || response?.code == 403) {
                        return
                    }
                }
            },
        )
    }

    /**
     * 内核当前生效的隧道配置。
     * enable 表示内核有没有开隧道监听，fileDescriptor 是它实际持有的描述符，
     * 这两项决定了系统建的虚拟网卡到底有没有人在读。
     */
    suspend fun tunState(): TunState? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("configs").build())
            .get()
            .build()
        call(request) { response ->
            if (!response.isSuccessful) return@call null
            val root = JSONObject(response.body?.string().orEmpty())
            val tun = root.optJSONObject("tun") ?: return@call null
            TunState(
                enable = tun.optBoolean("enable"),
                stack = tun.optString("stack"),
                device = tun.optString("device"),
                fileDescriptor = if (tun.has("file-descriptor")) tun.optInt("file-descriptor") else null,
            )
        }
    }

    /** 隧道是否有流量经过：返回当前连接数 */
    suspend fun connectionCount(): Int? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("connections").build())
            .get()
            .build()
        call(request) { response ->
            if (!response.isSuccessful) return@call null
            JSONObject(response.body?.string().orEmpty())
                .optJSONArray("connections")?.length() ?: 0
        }
    }

    /** 读取内核当前的日志级别 */
    suspend fun logLevel(): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("configs").build())
            .get()
            .build()
        call(request) { response ->
            if (!response.isSuccessful) return@call null
            JSONObject(response.body?.string().orEmpty())
                .optString("log-level")
                .takeIf { it.isNotEmpty() }
        }
    }

    /** 调整运行期的日志级别，不改写配置文件，重启内核后恢复订阅里的设置 */
    suspend fun setLogLevel(level: String): Boolean = withContext(Dispatchers.IO) {
        val body = """{"log-level":${JSONObject.quote(level)}}""".toRequestBody(JSON_MEDIA)
        val request = Request.Builder()
            .url(BASE.toHttpUrl().newBuilder().addPathSegment("configs").build())
            .patch(body)
            .build()
        call(request) { response -> response.isSuccessful } ?: false
    }

    /**
     * 订阅内核运行日志，回调参数为一行日志。
     * 内核的日志不经过应用自己的日志系统，只能从控制接口实时取，
     * 订阅之后产生的日志才会推送过来。
     */
    fun logs(level: String = "info", onLine: (String) -> Unit): WebSocket {
        val request = Request.Builder()
            .url("ws://$CONTROLLER/logs?level=$level")
            .header("Authorization", "Bearer $secret")
            .build()
        return client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching {
                        val json = JSONObject(text)
                        val payload = json.optString("payload")
                        if (payload.isNotEmpty()) {
                            onLine("[${json.optString("type")}] $payload")
                        }
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    // 鉴权失败（401/403）保持凭据直接结束，不做无鉴权重连，避免降级裸奔
                    if (response?.code == 401 || response?.code == 403) {
                        return
                    }
                }
            },
        )
    }

    /**
     * 发起带凭据的请求。
     * 鉴权失败（401/403）按失败返回，不降级为无凭据请求，控制接口不裸奔。
     */
    private fun <T> call(request: Request, parse: (Response) -> T?): T? {
        val response = runCatching { client.newCall(sign(request)).execute() }.getOrNull() ?: return null
        return runCatching { response.use(parse) }.getOrNull()
    }

    private fun sign(request: Request): Request =
        request.newBuilder().header("Authorization", "Bearer $secret").build()

    private companion object {
        const val CONTROLLER = "127.0.0.1:9099"
        const val BASE = "http://$CONTROLLER"
        const val DELAY_TEST_URL = "http://www.gstatic.com/generate_204"
        const val DEFAULT_GROUP = "Proxies"
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
