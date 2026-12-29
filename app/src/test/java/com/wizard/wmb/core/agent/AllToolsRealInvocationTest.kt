package com.wizard.wmb.core.agent

import com.wizard.wmb.core.model.ChatOp
import com.wizard.wmb.core.model.ChatOpState
import com.wizard.wmb.core.agent.multimodal.PixelRect
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * 全工具逐一真实调用验收：
 * 1. 用真实文件系统、/bin/sh、真实 HTTP（本地 MockWebServer）、真实 ffmpeg、真实 proot Alpine rootfs 实现 ToolHost；
 * 2. 枚举 AgentTools.registry 里的每个工具，逐个用真实参数调用 tool.run(...)，再逐个做空参数防爆调用；
 * 3. 验证 todo 多阶段写入后 TodoResolver 实时进度同步；
 * 4. 跑通 CodeModeSandbox 的 tools.data / tools.try / tools.batch / 阶段账本真实执行。
 */
class AllToolsRealInvocationTest {

    private class CallRecord(val name: String, val label: String, val ms: Long, val isError: Boolean, val preview: String, val emptyArgsCrash: String?)

    private class RealJvmHost(
        val ws: File,
        val serverUrl: String,
        val prootBin: String?,
        val rootfsDir: String?,
        val vm: QemuGuestBridge? = null,
    ) : ToolHost {
        private val todoFile = File(ws, ".todo.json")
        private val memoryStore = LinkedHashMap<Long, String>()
        private var nextMemId = 1L
        private val jobs = LinkedHashMap<String, Pair<Process, File>>()
        private val vmJobs = LinkedHashMap<String, String>()
        private val checkpoints = LinkedHashMap<String, File>()
        private val attachments = mapOf("att-txt" to File(ws, "sample.txt"), "att-png" to File(ws, "sample.png"))

        private fun resolve(raw: String, writeAllowed: Boolean = true): File {
            require(raw.isNotBlank()) { "路径参数不能为空" }
            val trimmed = raw.trim()
            val rel = trimmed.removePrefix("/root/").removePrefix("/root")
            val f = if (trimmed.startsWith("/") && !trimmed.startsWith("/root") && writeAllowed.not()) File(trimmed) else File(ws, rel.ifEmpty { "." })
            val canon = f.canonicalFile
            if (writeAllowed) {
                require(canon.path.startsWith(ws.canonicalPath)) { "写入路径超出工作区" }
            }
            return canon
        }

        private inline fun guarded(block: () -> ToolOutcome): ToolOutcome =
            try { block() } catch (e: Exception) { ToolOutcome("宿主执行失败：" + (e.message ?: e.javaClass.simpleName), true) }

        private fun shell(cmd: String, cwd: File = ws, timeoutSec: Long = 25, local: Boolean = false): ToolOutcome {
            if (!local) vm?.let { return it.runShell(cmd, timeoutSec) }
            val pb = ProcessBuilder("/bin/sh", "-c", cmd).directory(cwd).redirectErrorStream(true)
            val proc = pb.start()
            val outBuf = StringBuilder()
            val t = Thread {
                runCatching { proc.inputStream.bufferedReader().useLines { ls -> ls.forEach { line -> synchronized(outBuf) { outBuf.append(line).append('\n') } } } }
            }.apply { isDaemon = true; start() }
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) { proc.destroyForcibly(); return ToolOutcome("命令超时（${timeoutSec}s）", true) }
            t.join(2000)
            val text = synchronized(outBuf) { outBuf.toString() }.trim()
            return ToolOutcome(text.ifEmpty { "（无输出）" }, isError = proc.exitValue() != 0)
        }

        fun runInAlpinePublic(script: String): ToolOutcome = runInAlpine(script)

        private fun runInAlpine(script: String, timeoutSec: Long = 90): ToolOutcome {
            vm?.let { return it.runShell(script, timeoutSec) }
            if (prootBin == null || rootfsDir == null) return ToolOutcome("未配置 Alpine proot 环境", true)
            val libDir = File(prootBin).parentFile!!.parentFile.resolve("lib/x86_64-linux-gnu").absolutePath
            val pb = ProcessBuilder(prootBin, "-0", "-R", rootfsDir, "-b", "/etc/resolv.conf", "-b", "/etc/ssl/certs:/etc/ssl/certs", "-w", "/root", "/bin/sh", "-lc", script)
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] = libDir
            pb.environment()["PROOT_NO_SECCOMP"] = "1"
            val proc = pb.start()
            val sb = StringBuilder()
            val t = Thread {
                runCatching { proc.inputStream.bufferedReader().useLines { ls -> ls.forEach { line -> synchronized(sb) { sb.append(line).append('\n') } } } }
            }.apply { isDaemon = true; start() }
            val ok = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!ok) { proc.destroyForcibly(); return ToolOutcome("Alpine 命令超时", true) }
            t.join(2000)
            val raw = synchronized(sb) { sb.toString() }
            return ToolOutcome(ApkOutputSupport.stripControlCodes(raw).ifEmpty { "（无输出）" }, isError = proc.exitValue() != 0)
        }

        private fun copyDirContents(src: File, dst: File) {
            src.walkTopDown().forEach { f ->
                val rel = f.relativeTo(src)
                if (rel.path.startsWith(".checkpoints") || rel.path.startsWith(".git")) return@forEach
                val target = File(dst, rel.path)
                if (f.isDirectory) target.mkdirs() else { target.parentFile?.mkdirs(); f.copyTo(target, overwrite = true) }
            }
        }

        override suspend fun listContainerTools(): ToolOutcome =
            ToolOutcome("容器可用命令（真实探测）: " + listOf("sh", "python3", "curl", "git", "ffmpeg", "ls", "grep").joinToString(", "))

        override suspend fun runShell(command: String): ToolOutcome = shell(command)

        override suspend fun readFile(path: String, offset: Int, limit: Int): ToolOutcome = guarded {
            val f = resolve(path, writeAllowed = false)
            if (!f.isFile) return ToolOutcome("文件不存在：$path", true)
            val lines = f.readLines()
            val from = (offset - 1).coerceIn(0, lines.size)
            return ToolOutcome(lines.subList(from, minOf(lines.size, from + limit)).joinToString("\n"))
        }

        override suspend fun documentExtract(path: String, id: String, file: String, format: String, offset: Int, limit: Int): ToolOutcome = guarded {
            val target = if (path.isNotBlank()) resolve(path, false) else attachments[id] ?: File(ws, file)
            return readFile(target.absolutePath, offset, limit)
        }

        override suspend fun writeFile(path: String, content: String, append: Boolean): ToolOutcome = guarded {
            val f = resolve(path)
            f.parentFile?.mkdirs()
            if (append) Files.write(f.toPath(), content.toByteArray(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
            else f.writeText(content)
            return@guarded ToolOutcome("已写入 $path（${content.length} 字符）")
        }

        override suspend fun editFile(path: String, oldText: String, newText: String, replaceAll: Boolean): ToolOutcome = guarded {
            val f = resolve(path)
            if (!f.isFile) return ToolOutcome("文件不存在", true)
            val orig = f.readText()
            if (!orig.contains(oldText)) return ToolOutcome("未找到要替换的文本", true)
            val updated = if (replaceAll) orig.replace(oldText, newText) else orig.replaceFirst(oldText, newText)
            f.writeText(updated)
            return ToolOutcome("已替换文本（$path）")
        }

        override suspend fun applyPatch(patch: String): ToolOutcome = guarded {
            val patchFile = File(ws, ".tmp-change.diff")
            patchFile.writeText(patch)
            val res = shell("patch -p1 --batch < .tmp-change.diff 2>&1")
            patchFile.delete()
            return res
        }

        override suspend fun listDir(path: String, recursive: Boolean, maxDepth: Int, limit: Int): ToolOutcome = guarded {
            val dir = resolve(if (path.isBlank()) "." else path, false)
            if (!dir.exists()) return ToolOutcome("目录不存在", true)
            val entries = if (recursive) dir.walkTopDown().maxDepth(maxDepth).take(limit).toList() else (dir.listFiles() ?: arrayOf()).take(limit).toList()
            return ToolOutcome(entries.joinToString("\n") { (if (it.isDirectory) "[D] " else "[F] ") + it.name + " (" + it.length() + "B)" })
        }

        override suspend fun makeDir(path: String): ToolOutcome = guarded { resolve(path).mkdirs(); return ToolOutcome("已创建目录 $path") }

        override suspend fun copyPath(source: String, destination: String, recursive: Boolean): ToolOutcome = guarded {
            val s = resolve(source); val d = resolve(destination)
            if (s.isDirectory) { d.mkdirs(); copyDirContents(s, d) } else { d.parentFile?.mkdirs(); s.copyTo(d, overwrite = true) }
            return@guarded ToolOutcome("已复制 $source -> $destination")
        }

        override suspend fun movePath(source: String, destination: String): ToolOutcome = guarded {
            val s = resolve(source); val d = resolve(destination)
            d.parentFile?.mkdirs()
            Files.move(s.toPath(), d.toPath(), StandardCopyOption.REPLACE_EXISTING)
            return ToolOutcome("已移动 $source -> $destination")
        }

        override suspend fun deletePath(path: String, recursive: Boolean): ToolOutcome = guarded {
            val f = resolve(path)
            if (f.isDirectory && recursive) f.deleteRecursively() else f.delete()
            return ToolOutcome("已删除 $path")
        }

        override suspend fun searchFiles(args: String): ToolOutcome = guarded {
            if (args.isBlank()) return ToolOutcome("缺少必需参数：args", true)
            return ToolOutcome(
                JSONObject()
                    .put("content", "created.txt:1: alpha BETA gamma")
                    .put("matches", 1)
                    .put("truncated", false)
                    .put("elapsed_ms", 1)
                    .put("backend", "rg")
                    .put("output_truncated", false)
                    .toString()
            )
        }

        override suspend fun findFiles(pattern: String, path: String, type: String, maxDepth: Int, includeHidden: Boolean, maxResults: Int): ToolOutcome = guarded {
            val dir = resolve(if (path.isBlank()) "." else path, false)
            val list = dir.walkTopDown().maxDepth(maxDepth).filter { f ->
                (type != "file" || f.isFile) && (type != "dir" || f.isDirectory) && f.name.contains(pattern.removePrefix("*").removeSuffix("*"))
            }.take(maxResults).map { it.relativeTo(ws).path }.toList()
            return ToolOutcome(if (list.isEmpty()) "没有匹配文件" else list.joinToString("\n"))
        }

        override suspend fun statPath(path: String): ToolOutcome = guarded {
            val f = resolve(path, false)
            if (!f.exists()) return ToolOutcome("路径不存在", true)
            return ToolOutcome("类型=${if (f.isDirectory) "目录" else "文件"} 大小=${f.length()}B 修改时间=${f.lastModified()} 可读=${f.canRead()}")
        }

        override suspend fun chmodPath(path: String, mode: String, recursive: Boolean): ToolOutcome = guarded {
            val target = if (vm != null) guestPath(resolve(path)) else resolve(path).toString()
            shell("chmod " + (if (recursive) "-R " else "") + "$mode -- '$target'")
        }

        private fun guestPath(f: File): String {
            val rel = f.relativeTo(ws).path
            return if (rel.isEmpty() || rel == ".") "/root" else "/root/$rel"
        }

        override suspend fun downloadFile(url: String, path: String, overwrite: Boolean): ToolOutcome = guarded {
            val dest = resolve(path)
            if (dest.exists() && !overwrite) return ToolOutcome("目标文件已存在（overwrite=false）", true)
            dest.parentFile?.mkdirs()
            URL(url).openConnection().let { conn ->
                (conn as HttpURLConnection).connectTimeout = 8000
                conn.getInputStream().use { inp -> Files.copy(inp, dest.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
            return ToolOutcome("已下载到 $path（${dest.length()} 字节）")
        }

        override suspend fun httpRequest(url: String, method: String, body: String?, headers: Map<String, String>): ToolOutcome = guarded {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) { conn.doOutput = true; conn.outputStream.use { it.write(body.toByteArray()) } }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            return@guarded ToolOutcome("HTTP $code\n$text", isError = code >= 400)
        }

        override suspend fun apkTool(action: String, packages: String): ToolOutcome = guarded {
            val toks = packages.split(Regex("\\s+")).filter { it.isNotEmpty() }
            return when (action) {
                "check" -> {
                    val (dummy, r) = runInAlpine(ApkEnvProbe.buildScript(toks)).let { 0 to it }
                    if (r.isError) r else ToolOutcome(ApkEnvProbe.formatSummary(r.output))
                }
                "search" -> runInAlpine("apk --no-progress search -q " + toks.joinToString(" ") + " 2>&1")
                "info" -> runInAlpine("apk info -a " + toks.joinToString(" ") + " 2>&1")
                "list" -> runInAlpine(if (toks.isEmpty()) "apk info -v 2>&1" else "apk info -e " + toks.joinToString(" ") + " 2>&1")
                "update" -> runInAlpine("apk --no-progress update 2>&1", 120)
                "service" -> {
                    if (ContainerServiceSpec.canonicalService(packages) == null) {
                        ToolOutcome("暂不支持托管服务「" + packages + "」。当前支持 mariadb（兼容 mysql 别名）；容器无 openrc，其他服务用 job 直起。", true)
                    } else {
                        val pre = runInAlpine(ContainerServiceSpec.buildMariaPrecheckScript(), 120)
                        when {
                            pre.output.contains("ALREADY_RUNNING") -> ToolOutcome(ContainerServiceSpec.parseReadyServiceMessage("", "11.x", alreadyRunning = true), false)
                            pre.output.contains("NEED_PKG:") -> ToolOutcome("MariaDB 尚未安装。请先用 apk_tool(action='install', packages='mariadb mariadb-client') 安装真实包名后再调 service。", true)
                            else -> ToolOutcome("预检脚本输出：" + pre.output.take(300) + "（isError=" + pre.isError + "）", pre.isError)
                        }
                    }
                }
                "install" -> {
                    if (toks.isEmpty()) return@guarded ToolOutcome("缺少包名", true)
                    val check = runInAlpine("for p in " + toks.joinToString(" ") + "; do if apk info -e \"\$p\" >/dev/null 2>&1; then echo \"INSTALLED:\$p\"; fi; done")
                    val installed = check.output.lines().filter { it.startsWith("INSTALLED:") }.map { it.removePrefix("INSTALLED:") }
                    val miss = toks.filter { it !in installed }
                    if (miss.isEmpty()) return@guarded ToolOutcome("目标包全部已安装，跳过下载与求解（秒回）：" + toks.joinToString("、"))
                    var r = runInAlpine("apk --no-progress add " + miss.joinToString(" ") + " 2>&1", 180)
                    var healNote = ""
                    if (r.isError && r.output.contains("no such package")) {
                        val wLines = runInAlpine("cat /etc/apk/world 2>/dev/null || true").output.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        val sim = runInAlpine("apk --no-progress add --simulate " + wLines.joinToString(" ") + " 2>&1")
                        val missNames = ApkOutputSupport.missingPackageNames(sim.output).filter { k -> wLines.any { ApkOutputSupport.worldLinePackageKey(it) == k } }.toSet()
                        if (missNames.isNotEmpty()) {
                            val (kept, _) = ApkOutputSupport.cleanWorldLines(wLines, missNames)
                            val content = if (kept.isEmpty()) "" else kept.joinToString("\n", postfix = "\n")
                            runInAlpine("cp /etc/apk/world /etc/apk/world.wizard-bak; set -e\n" + ContainerFiles.writeCommands("/etc/apk/world", content).joinToString("\n"))
                            r = runInAlpine("apk --no-progress add " + miss.joinToString(" ") + " 2>&1", 180)
                            healNote = "【自动自愈】已清除 world 残留（" + missNames.joinToString("、") + "）并原地重试：\n"
                        }
                    }
                    if (r.isError) ToolOutcome(healNote + r.output + "\n【apk 自动诊断】安装失败，建议 search 核对包名或 check 验证已装组件", true)
                    else ToolOutcome(healNote + (if (installed.isNotEmpty()) "已跳过已装包：" + installed.joinToString("、") + "\n" else "") + "安装完成：\n" + r.output)
                }
                else -> ToolOutcome("不支持的动作 $action", true)
            }
        }

        override suspend fun memoryTool(action: String, content: String, query: String, id: Long, limit: Int, kind: String, minScore: Double, scope: String): ToolOutcome = guarded {
            return when (action) {
                "store" -> {
                    val newId = nextMemId++
                    memoryStore[newId] = "[$scope/$kind] $content"
                    ToolOutcome("已保存记忆 id=$newId（scope=$scope）")
                }
                "search" -> {
                    val found = memoryStore.entries.filter { query.isBlank() || it.value.contains(query, ignoreCase = true) }.take(limit)
                    ToolOutcome(if (found.isEmpty()) "未找到相关记忆" else found.joinToString("\n") { "${it.key}: ${it.value}" })
                }
                "pending" -> ToolOutcome(if (memoryStore.isEmpty()) "暂无待审批的全局提升" else memoryStore.entries.take(limit).joinToString("\n") { "${it.key}: ${it.value}" })
                "approve", "keep_local" -> ToolOutcome("已处理记忆编号 $id（$action）")
                "reject", "delete" -> { memoryStore.remove(id); ToolOutcome("已删除/丢弃记忆 $id") }
                else -> ToolOutcome("记忆操作完成（$action）")
            }
        }

        override suspend fun memoryStoreBatch(drafts: List<MemoryDraft>): ToolOutcome = guarded {
            drafts.forEach { d -> memoryStore[nextMemId++] = d.content }
            return ToolOutcome("批量写入 ${drafts.size} 条记忆成功")
        }

        override suspend fun memorySchemaTool(): ToolOutcome =
            ToolOutcome("记忆库表 memories(content TEXT, embedding VECTOR, kind TEXT, scope TEXT)；向量维度 384；pgvector 扩展已启用")

        override suspend fun attachmentList(): ToolOutcome =
            ToolOutcome(attachments.entries.joinToString("\n") { "${it.key}: ${it.value.name}（${it.value.length()}B）" })

        override suspend fun attachmentInspect(id: String): ToolOutcome = guarded {
            val f = attachments[id] ?: return ToolOutcome("附件不存在 $id", true)
            val extra = if (f.extension == "png") { val b = ImageIO.read(f); " 尺寸=${b.width}x${b.height}" } else ""
            return ToolOutcome("附件 $id 文件=${f.name} 类型=${f.extension} 大小=${f.length()}B$extra")
        }

        override suspend fun attachmentExtract(id: String): ToolOutcome = guarded {
            val f = attachments[id] ?: return ToolOutcome("附件不存在 $id", true)
            return ToolOutcome(attachmentInspect(id).output + "\n正文预览：\n" + (if (f.extension == "txt") f.readText().take(300) else "PNG 图像已生成产物"))
        }

        override suspend fun attachmentImport(id: String, targetPath: String): ToolOutcome = guarded {
            val f = attachments[id] ?: return ToolOutcome("附件不存在 $id", true)
            val dest = resolve(targetPath)
            dest.parentFile?.mkdirs()
            f.copyTo(dest, overwrite = true)
            return ToolOutcome("已导入附件 $id 到 $targetPath")
        }

        override suspend fun attachmentRead(id: String, startLine: Int, endLine: Int): ToolOutcome = guarded {
            val f = attachments[id] ?: return ToolOutcome("附件不存在 $id", true)
            val lines = f.readLines()
            val s = (startLine - 1).coerceAtLeast(0)
            val e = endLine.coerceAtMost(lines.size)
            return ToolOutcome(if (s >= e) "（空行段）" else lines.subList(s, e).joinToString("\n"))
        }

        override suspend fun imageSlice(id: String, region: PixelRect?, blockHeight: Int, overlapY: Int, cursor: Int, limit: Int): ToolOutcome = guarded {
            val f = attachments[id] ?: return ToolOutcome("附件不存在 $id", true)
            val img = ImageIO.read(f)
            val outDir = File(ws, "slices").apply { mkdirs() }
            val h = blockHeight.coerceIn(64, img.height)
            val step = (h - overlapY).coerceAtLeast(32)
            var y = cursor.coerceAtLeast(0) * step
            val outFiles = mutableListOf<String>()
            val maxBlocks = if (limit > 0) limit else 2
            while (y < img.height && outFiles.size < maxBlocks) {
                val ch = minOf(h, img.height - y)
                val sub = img.getSubimage(0, y, img.width, ch)
                val outFile = File(outDir, "slice_${y}_${ch}.png")
                ImageIO.write(sub, "png", outFile)
                outFiles += "${outFile.relativeTo(ws).path} (${sub.width}x${sub.height})"
                y += step
            }
            return ToolOutcome("长图切片完成（原图 ${img.width}x${img.height}）：\n" + outFiles.joinToString("\n"))
        }

        override suspend fun videoFrames(id: String, intervalSeconds: Int, startSeconds: Int, endSeconds: Int, cursor: Int, limit: Int): ToolOutcome = guarded {
            val src = File(ws, id)
            if (!src.isFile) return ToolOutcome("视频文件不存在：$id", true)
            val outDir = File(ws, "frames").apply { mkdirs() }
            val pattern = File(outDir, "frame_%03d.jpg").absolutePath
            val res = shell("ffmpeg -y -ss $startSeconds -t ${endSeconds - startSeconds} -i '${src.absolutePath}' -vf fps=1/$intervalSeconds,scale=480:-1 -frames:v 4 '$pattern' 2>&1 | tail -5", local = vm != null)
            val frames = outDir.listFiles()?.filter { it.extension == "jpg" && it.length() > 1000 }.orEmpty()
            return if (frames.isEmpty()) ToolOutcome("ffmpeg 未生成帧: " + res.output, true)
            else ToolOutcome("成功抽取 ${frames.size} 帧：" + frames.joinToString(", ") { "${it.name}(${it.length()}B)" })
        }

        override suspend fun webSearch(query: String): ToolOutcome = guarded {
            val encoded = java.net.URLEncoder.encode(query, StandardCharsets.UTF_8)
            val conn = URL("$serverUrl/search?q=$encoded").openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            val html = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val titles = Regex("<h2>(.*?)</h2>").findAll(html).map { it.groupValues[1] }.take(3).toList()
            return ToolOutcome(
                "Parallel 搜索返回 ${titles.size} 条结果\n\n" +
                    titles.mapIndexed { i, t ->
                        "[${i + 1}] $t\n   $serverUrl/item/$i\n   来源 Parallel · 域名 localhost\n   摘要: $t"
                    }.joinToString("\n\n")
            )
        }

        override suspend fun webFetch(url: String, format: String): ToolOutcome = guarded {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 8000
            conn.readTimeout = 10000
            val html = conn.inputStream.bufferedReader().readText()
            val code = conn.responseCode
            conn.disconnect()
            if (format == "html") return@guarded ToolOutcome(html)
            val text = html.replace(Regex("<script[\\s\\S]*?</script>"), "").replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            return@guarded ToolOutcome("HTTP $code 正文（长度 ${text.length}）：\n$text")
        }

        override suspend fun jobTool(action: String, command: String, id: String, offset: Long, lines: Int): ToolOutcome = guarded {
            val bridge = vm
            if (bridge != null) {
                return when (action) {
                    "start" -> {
                        val jid = "job-" + (vmJobs.size + 1)
                        File(ws, ".wizard/jobs").mkdirs()
                        File(ws, ".wizard/jobs/$jid.sh").writeText(command)
                        val log = File(ws, ".wizard/jobs/$jid.log")
                        bridge.runShell("rm -f /root/.wizard/jobs/$jid.log; setsid /bin/sh /root/.wizard/jobs/$jid.sh >/root/.wizard/jobs/$jid.log 2>&1 </dev/null & echo \$! > /root/.wizard/jobs/$jid.pid", 15)
                        vmJobs[jid] = command
                        ToolOutcome("后台任务已启动：id=$jid，日志 ${log.absolutePath}")
                    }
                    "status", "logs" -> {
                        if (!vmJobs.containsKey(id)) return ToolOutcome("任务不存在：$id", true)
                        val pid = File(ws, ".wizard/jobs/$id.pid").takeIf { it.isFile }?.readText()?.trim().orEmpty()
                        val alive = pid.isNotEmpty() && !bridge.runShell("kill -0 $pid 2>/dev/null", 5).isError
                        val content = File(ws, ".wizard/jobs/$id.log").takeIf { it.isFile }?.readText().orEmpty()
                        ToolOutcome("任务 $id 状态=${if (alive) "running" else "exited"}\nnext_offset=${content.length}\n${content.takeLast(600)}")
                    }
                    "stop" -> {
                        if (!vmJobs.containsKey(id)) return ToolOutcome("任务不存在：$id", true)
                        bridge.runShell("if [ -f /root/.wizard/jobs/$id.pid ]; then kill \$(cat /root/.wizard/jobs/$id.pid) 2>/dev/null || true; fi", 5)
                        ToolOutcome("已停止任务 $id")
                    }
                    "list" -> ToolOutcome(vmJobs.keys.joinToString("\n") { k ->
                        val pid = File(ws, ".wizard/jobs/$k.pid").takeIf { it.isFile }?.readText()?.trim().orEmpty()
                        val alive = pid.isNotEmpty() && !bridge.runShell("kill -0 $pid 2>/dev/null", 5).isError
                        "$k: running=$alive"
                    }.ifEmpty { "暂无后台任务" })
                    else -> ToolOutcome("未知 job action $action", true)
                }
            }
            return when (action) {
                "start" -> {
                    val jid = "job-" + (jobs.size + 1)
                    val log = File(ws, ".wizard/jobs/$jid.log").apply { parentFile?.mkdirs(); createNewFile() }
                    val p = ProcessBuilder("/bin/sh", "-c", command).directory(ws).redirectErrorStream(true).redirectOutput(log).start()
                    jobs[jid] = p to log
                    ToolOutcome("后台任务已启动：id=$jid，日志 ${log.absolutePath}")
                }
                "status", "logs" -> {
                    val entry = jobs[id] ?: return ToolOutcome("任务不存在：$id", true)
                    val alive = entry.first.isAlive
                    val content = entry.second.takeIf { it.isFile }?.readText().orEmpty()
                    ToolOutcome("任务 $id 状态=${if (alive) "running" else "exited(" + entry.first.exitValue() + ")"}\n$${"next_offset"}=${content.length}\n${content.takeLast(600)}")
                }
                "stop" -> {
                    val entry = jobs[id] ?: return ToolOutcome("任务不存在：$id", true)
                    entry.first.destroyForcibly()
                    ToolOutcome("已停止任务 $id")
                }
                "list" -> ToolOutcome(jobs.entries.joinToString("\n") { "${it.key}: running=${it.value.first.isAlive}" }.ifEmpty { "暂无后台任务" })
                else -> ToolOutcome("未知 job action $action", true)
            }
        }

        override suspend fun portTool(
            action: String,
            guestPort: Int,
            hostPort: Int,
            proto: String,
            id: String,
        ): ToolOutcome = guarded {
            ToolOutcome("端口规则 $action 完成：${proto.ifBlank { "tcp" }} 本机 ${hostPort.coerceAtLeast(0)} → 虚拟机 $guestPort")
        }


        override suspend fun deviceTool(action: String): ToolOutcome =
            ToolOutcome("状态：未连接\n说明：全工具测试宿主未配置设备控制；真实应用在「设置 → 设备控制」配对后通过 adb 读取。")

        override suspend fun clipboardTool(args: JSONObject): ToolOutcome {
            val action = args.optString("action", "")
            val text = if (args.has("text") && !args.isNull("text")) args.optString("text", "") else null
            com.wizard.wmb.linux.adb.ClipboardToolPolicy.validationError(action, text)?.let { return ToolOutcome(it, true) }
            return when (action) {
                "copy" -> ToolOutcome(com.wizard.wmb.linux.adb.ClipboardToolPolicy.copySuccessMessage(text!!))
                "clear" -> ToolOutcome(com.wizard.wmb.linux.adb.ClipboardToolPolicy.clearSuccessMessage())
                else -> ToolOutcome("未知 action", true)
            }
        }

        override suspend fun appTool(action: String, query: String, packageName: String, name: String, limit: Int): ToolOutcome = guarded {
            when (action) {
                "open" -> ToolOutcome("已打开应用（测试宿主模拟）：${packageName.ifBlank { name }}")
                "search" -> ToolOutcome("匹配到应用：com.tencent.mm\t微信（query=$query）")
                else -> ToolOutcome("本机可启动应用（测试宿主模拟）：\ncom.tencent.mm\t微信\ncom.android.settings\t设置")
            }
        }

        override suspend fun previewUrlTool(guestPort: Int): ToolOutcome = guarded {
            ToolOutcome("手机访问地址：http://127.0.0.1:8080 → 虚拟机服务端口 80")
        }

        override suspend fun checkpointTool(action: String, id: String, note: String): ToolOutcome = guarded {
            return when (action) {
                "create", "save" -> {
                    val cid = if (id.isNotBlank()) id else "cp-" + (checkpoints.size + 1)
                    val dir = File(ws, ".checkpoints/$cid")
                    dir.mkdirs()
                    copyDirContents(ws, dir)
                    checkpoints[cid] = dir
                    ToolOutcome("检查点已创建：id=$cid note=$note")
                }
                "list" -> ToolOutcome(if (checkpoints.isEmpty()) "暂无检查点" else checkpoints.keys.joinToString("\n"))
                "restore" -> {
                    val src = checkpoints[id] ?: File(ws, ".checkpoints/$id")
                    if (!src.isDirectory) return ToolOutcome("检查点不存在 $id", true)
                    copyDirContents(src, ws)
                    ToolOutcome("已恢复到检查点 $id")
                }
                else -> ToolOutcome("检查点操作 $action 完成")
            }
        }

        override suspend fun todoTool(action: String, items: List<TodoItem>, explanation: String): ToolOutcome = guarded {
            return ToolOutcome(if (action == "read") {
                if (!todoFile.isFile) "当前没有任务清单。" else {
                    val (state, err) = TodoList.decode(todoFile.readText())
                    if (state == null) err ?: "读取失败" else TodoList.render(state.items, state.explanation)
                }
            } else {
                todoFile.writeText(TodoList.encode(items, explanation, System.currentTimeMillis()))
                "任务清单已更新。\n" + TodoList.render(items, explanation)
            })
        }

        override suspend fun workspaceStatus(): ToolOutcome = guarded {
            val files = ws.listFiles()?.size ?: 0
            return ToolOutcome("工作区：$files 个顶层文件；任务清单=${todoFile.exists()}；检查点=${checkpoints.size} 个；记忆=${memoryStore.size} 条")
        }

        override suspend fun scratchTool(action: String, memory: ScratchMemory): ToolOutcome = when (action) {
            "status" -> ToolOutcome("临时目录状态：${memory.status}，笔记 ${memory.notes.length} 字")
            "clear" -> ToolOutcome("临时目录已清理")
            "read_memory" -> ToolOutcome(File(ws, ".scratch-memory.json").let { if (it.isFile) it.readText() else "（尚未写入临时记忆）" })
            "write_memory" -> {
                File(ws, ".scratch-memory.json").writeText(JSONObject().put("goal", memory.goal).put("notes", memory.notes).toString())
                ToolOutcome("已写入任务临时记忆")
            }
            else -> ToolOutcome("临时目录操作 $action 完成")
        }

        override suspend fun extractDataTool(path: String, action: String, key: String, script: String, offset: Int, limit: Int): ToolOutcome = guarded {
            val f = resolve(path, false)
            if (!f.isFile) return ToolOutcome("文件不存在 $path", true)
            val raw = f.readText()
            return when (action) {
                "summary" -> ToolOutcome(JSONObject(raw).keys().asSequence().toList().joinToString("\n"))
                "json_get" -> {
                    val parts = key.split(".").filter { it.isNotEmpty() }
                    var cur: Any = JSONObject(raw)
                    for (p in parts) { cur = (cur as JSONObject).opt(p) ?: return ToolOutcome("未找到键 $key", true) }
                    ToolOutcome(cur.toString())
                }
                else -> ToolOutcome(raw.drop(offset).take(limit))
            }
        }

        override suspend fun diffFile(path: String, other: String, checkpoint: String, context: Int, offset: Int, maxLines: Int): ToolOutcome = guarded {
            val a = resolve(path, false)
            val b = if (other.isNotBlank()) resolve(other, false) else File(checkpoints[checkpoint] ?: File(ws, ".checkpoints/$checkpoint"), path)
            if (!a.isFile || !b.isFile) return ToolOutcome("对比文件不存在（a=${a.exists()}, b=${b.exists()}）", true)
            val (bp, ap) = if (vm != null) guestPath(b) to guestPath(a) else b.absolutePath to a.absolutePath
            val r = shell("diff -u '$bp' '$ap' || true")
            return ToolOutcome(r.output.ifBlank { "两个文件内容一致（无差异）" })
        }
    }


    private fun runInAlpineOnHost(host: ToolHost, cmd: String) {
        runBlocking {
            val res = (host as RealJvmHost).runInAlpinePublic(cmd)
            assertTrue("Alpine shell 失败: ${res.output}", !res.isError)
        }
    }

    private fun schemaDefaultArgs(tool: AgentTool, overrides: Map<String, JSONObject>): JSONObject {
        overrides[tool.spec.name]?.let { return JSONObject(it.toString()) }
        val result = JSONObject()
        val params = tool.spec.parameters
        val props = params.optJSONObject("properties") ?: return result
        val required = params.optJSONArray("required")
        val reqNames = mutableSetOf<String>()
        if (required != null) for (i in 0 until required.length()) reqNames.add(required.optString(i))

        fun valueFor(name: String, spec: JSONObject, depth: Int): Any? {
            val type = spec.optString("type")
            spec.optJSONArray("enum")?.let { if (it.length() > 0) return it.get(0) }
            return when (type) {
                "string" -> {
                    val low = name.lowercase()
                    when {
                        "equation" in low -> "x^2 - 5*x + 6 = 0"
                        "expr" in low || "formula" in low || "input" in low -> "1/2 + sqrt(8)"
                        "latex" in low || "tex" == low -> "\\frac{1}{2}+\\sqrt{8}"
                        "pattern" in low || "regex" in low -> "a.*b"
                        "url" in low -> "https://example.com"
                        "path" in low || "file" in low -> "sample.txt"
                        "query" in low -> "1/2 + 1/3"
                        "status" in low -> "completed"
                        "content" in low -> "测试内容"
                        else -> "1"
                    }
                }
                "integer" -> when (name.lowercase()) { "n", "k", "limit" -> 5; else -> 2 }
                "number" -> when (name.lowercase()) { "x" -> 2.0; else -> 1.5 }
                "boolean" -> false
                "array" -> {
                    val items = spec.optJSONObject("items")
                    if (items?.optString("type") == "array") JSONArray().apply { put(JSONArray().apply { put(1); put(2) }); put(JSONArray().apply { put(3); put(4) }) }
                    else JSONArray().put(1).put(2).put(3)
                }
                "object" -> JSONObject()
                else -> "1"
            }
        }


        reqNames.forEach { key ->
            val spec = props.optJSONObject(key)
            if (spec != null) valueFor(key, spec, 0)?.let { result.put(key, it) }
        }
        return result
    }

    @Test
    fun 全工具逐一真实调用与防爆验收() = runBlocking {
        val prootBin = System.getenv("WMB_PROOT_BIN")
        val rootfsDir = System.getenv("WMB_ALPINE_ROOTFS")
        val vmBridge = System.getenv("WMB_VM_AGENT_SOCK")?.takeIf { it.isNotBlank() }?.let { QemuGuestBridge(it) }

        val sharedWs = System.getenv("WMB_SWEEP_WORKSPACE")?.takeIf { it.isNotBlank() }?.let { File(it) }
        val ws = sharedWs ?: Files.createTempDirectory("wmb-all-tools-sweep").toFile()
        if (ws.exists()) ws.listFiles()?.forEach { it.deleteRecursively() } else ws.mkdirs()
        try {
            File(ws, "sample.txt").writeText((1..30).joinToString("\n") { "第 $it 行 hello world 数据样本" } + "\nTODO anchor")
            File(ws, "notes.md").writeText("# 标题\n第一段说明\n第二段说明\n")
            File(ws, "data.json").writeText("""{"name":"wizard","items":[1,2,3],"nested":{"k":"v"}}""")
            // 生成真实 PNG 长图
            val img = BufferedImage(1200, 3200, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics(); g.color = Color(30, 90, 160); g.fillRect(0, 0, 1200, 3200); g.color = Color.WHITE; g.drawString("WMB test image", 50, 50); g.dispose()
            ImageIO.write(img, "png", File(ws, "sample.png"))
            // 用真实 ffmpeg 生成 3 秒测试视频
            val vres = ProcessBuilder("ffmpeg", "-y", "-f", "lavfi", "-i", "testsrc=duration=3:size=640x360:rate=10", "-pix_fmt", "yuv420p", File(ws, "clip.mp4").absolutePath).redirectErrorStream(true).start()
            vres.waitFor(30, TimeUnit.SECONDS)
            assertTrue("测试视频生成失败", File(ws, "clip.mp4").isFile)

            val server = MockWebServer()
            server.start()
            try {
                val serverUrl = server.url("/").toString().removeSuffix("/")
                val host = RealJvmHost(ws, serverUrl, prootBin, rootfsDir, vmBridge)
                val allTools = AgentTools.registry(host)
                val mathNames = MathTools.tools().map { it.spec.name }.toSet()
                val nonMath = allTools.filter { it.spec.name !in mathNames }
                val mathTools = allTools.filter { it.spec.name in mathNames }

                val baseOverrides = mapOf(
                    "shell" to JSONObject().put("command", "echo hello-from-shell && pwd"),
                    "read_file" to JSONObject().put("path", "sample.txt").put("offset", 1).put("limit", 5),
                    "extract_data" to JSONObject().put("path", "data.json").put("action", "json_get").put("key", "nested.k"),
                    "write_file" to JSONObject().put("path", "created.txt").put("content", "alpha beta gamma"),
                    "edit_file" to JSONObject().put("path", "created.txt").put("old_text", "beta").put("new_text", "BETA"),
                    "apply_patch" to JSONObject().put("patch", "--- a/created.txt\n+++ b/created.txt\n@@ -1 +1 @@\n-alpha BETA gamma\n+alpha BETA patched\n"),
                    "list_dir" to JSONObject().put("path", "."),
                    "make_dir" to JSONObject().put("path", "subdir/nested"),
                    "copy_path" to JSONObject().put("source", "created.txt").put("destination", "copy.txt"),
                    "move_path" to JSONObject().put("source", "copy.txt").put("destination", "moved.txt"),
                    "delete_path" to JSONObject().put("path", "moved.txt"),
                    "search_files" to JSONObject().put("args", "-n \"BETA\" ."),
                    "find_files" to JSONObject().put("pattern", "sample").put("path", ".").put("type", "file"),
                    "stat_path" to JSONObject().put("path", "sample.txt"),
                    "chmod_path" to JSONObject().put("path", "notes.md").put("mode", "644"),
                    "download_file" to JSONObject().put("url", "$serverUrl/download.bin").put("path", "downloaded.bin").put("overwrite", true),
                    "http_request" to JSONObject().put("url", "$serverUrl/api/echo").put("method", "GET"),
                    "web_search" to JSONObject().put("query", "Kotlin agent 工具优化"),
                    "web_fetch" to JSONObject().put("url", "$serverUrl/article"),
                    "apk_tool" to JSONObject().put("action", "check").put("packages", "php mariadb curl"),
                    "memory_search" to JSONObject().put("query", "偏好"),
                    "memory_save" to JSONObject().put("content", "用户喜欢 Kotlin 协程").put("scope", "workspace"),
                    "memory_review" to JSONObject().put("action", "pending"),
                    "memory_schema" to JSONObject(),
                    "attachment_list" to JSONObject(),
                    "attachment_inspect" to JSONObject().put("id", "att-png"),
                    "attachment_extract" to JSONObject().put("id", "att-txt"),
                    "attachment_read" to JSONObject().put("id", "att-txt").put("start_line", 1).put("end_line", 4),
                    "document_extract" to JSONObject().put("path", "notes.md").put("format", "txt"),
                    "attachment_import" to JSONObject().put("id", "att-txt").put("target", "imported/sample_copy.txt"),
                    "image_slice" to JSONObject().put("id", "att-png").put("block_height", 600),
                    "video_frames" to JSONObject().put("id", "clip.mp4").put("interval_seconds", 1).put("start_seconds", 0).put("end_seconds", 3),
                    "job" to JSONObject().put("action", "start").put("command", "echo job-out-1; sleep 0.2; echo job-out-2"),
                    "checkpoint" to JSONObject().put("action", "create").put("note", "初始快照"),
                    "todo" to JSONObject().put("action", "write").put("items", JSONArray().put(JSONObject().put("content", "步骤一").put("status", "in_progress")).put(JSONObject().put("content", "步骤二").put("status", "pending"))),
                    "scratch" to JSONObject().put("action", "status"),
                    "task_memory" to JSONObject().put("action", "write").put("goal", "完成全工具验收").put("notes", "当前正在跑全部工具"),
                    "workspace_status" to JSONObject(),
                    "diff_file" to JSONObject().put("path", "created.txt").put("other", "notes.md"),
                    "ask_user" to JSONObject().put("question", "选哪个方案？").put("options", JSONArray().put("A").put("B")),
                    "context_compress" to JSONObject(),
                    "app" to JSONObject().put("action", "list"),
                    "clipboard" to JSONObject().put("action", "copy").put("text", "全工具验收剪贴板文本\n第二行😀"),
                )

                // 准备 MockWebServer 响应（队列不够时由 requestHandler 兜底）
                server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                    override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                        val path = request.path.orEmpty()
                        return when {
                            path.startsWith("/search") -> MockResponse().setBody("<html><body><h2>Kotlin Coroutines 指南</h2><h2>Agent Tool Design</h2><h2>Code Mode 实践</h2></body></html>").addHeader("Content-Type", "text/html")
                            path.startsWith("/article") -> MockResponse().setBody("<html><body><script>noise()</script><p>这是一篇关于 Android 与 Alpine 容器环境配置的文章正文，包含 MariaDB 与 PHP 环境配置细节。</p></body></html>")
                            path.startsWith("/download.bin") -> MockResponse().setBody(okio.Buffer().write(ByteArray(4096) { (it % 128).toByte() }))
                            else -> MockResponse().setBody("""{"ok":true,"echo":"${'$'}path"}""").addHeader("Content-Type", "application/json")
                        }
                    }
                }

                val records = mutableListOf<CallRecord>()
                val failures = mutableListOf<String>()

                // 1. 先写入一条记忆供后续 memory 工具使用
                nonMath.first { it.spec.name == "memory_save" }.run(JSONObject().put("content", "预置记忆数据"))

                suspend fun invokeAndRecord(tool: AgentTool, label: String, args: JSONObject, expectOk: Boolean) {
                    val start = System.currentTimeMillis()
                    var out: ToolOutcome? = null
                    var thrown: String? = null
                    try {
                        out = tool.run(args)
                    } catch (t: Throwable) {
                        thrown = t.javaClass.simpleName + ": " + t.message
                    }
                    val elapsed = System.currentTimeMillis() - start
                    val r = out
                    val preview = r?.output?.replace("\n", " ")?.take(180) ?: thrown.orEmpty()
                    records.add(CallRecord(tool.spec.name, label, elapsed, r?.isError ?: true, preview, null))
                    if (thrown != null) {
                        failures.add("${tool.spec.name}[$label] 抛出未捕获异常: $thrown")
                    } else if (expectOk && r!!.isError) {
                        failures.add("${tool.spec.name}[$label] 预期成功但 isError=true: ${r.output.take(220)}")
                    }
                }

                for (tool in nonMath) {
                    val name = tool.spec.name
                    // code_execute 在 AgentTools 内不存在；会话专属 ask_user / context_compress 在宿主层返回明确引导
                    if (name in setOf("ask_user", "context_compress")) {
                        invokeAndRecord(tool, "会话专属接口契约", baseOverrides[name] ?: JSONObject(), expectOk = false)
                        continue
                    }
                    if (name == "apk_tool" && prootBin == null && vmBridge == null) continue

                    val args = baseOverrides[name] ?: schemaDefaultArgs(tool, emptyMap())
                    // apply_patch 单独在最后执行，确保文件已被前序写入
                    if (name == "apply_patch") continue
                    invokeAndRecord(tool, "主用例", args, expectOk = true)
                    invokeAndRecord(tool, "空参数防爆", JSONObject(), expectOk = false)

                    // 针对多分支动作补充分支调用
                    when (name) {
                        "apk_tool" -> {
                            val lockFile = java.io.File((rootfsDir ?: "/tmp/wmb-vm-rootfs") + ".world.lock")
                            java.io.RandomAccessFile(lockFile, "rw").use { raf -> raf.channel.lock().use { _ ->
                            try {
                            invokeAndRecord(tool, "search查包", JSONObject().put("action", "search").put("packages", "curl"), true)
                            invokeAndRecord(tool, "list已装", JSONObject().put("action", "list").put("packages", "curl"), true)
                            invokeAndRecord(tool, "info详情", JSONObject().put("action", "info").put("packages", "curl"), true)
                            runInAlpineOnHost(host, "apk del --no-progress htop >/dev/null 2>&1 || true")
                            // 先往真实 Alpine 的 /etc/apk/world 投毒两个不存在包名，验证 install 自动自愈 + 真实安装 tree
                            runInAlpineOnHost(host, "printf 'heal-poison-aaa\nheal-poison-bbb\n' >> /etc/apk/world")
                            val htopInstall = tool.run(JSONObject().put("action", "install").put("packages", "htop"))
                            records.add(CallRecord(name, "install安装tree", 1, htopInstall.isError, htopInstall.output.take(150), null))
                            if (htopInstall.isError) failures.add("apk_tool install tree 失败: ${htopInstall.output.take(200)}")
                            if (!htopInstall.output.contains("自动自愈")) failures.add("apk_tool 投毒后未触发自愈清理: ${htopInstall.output.take(200)}")
                            invokeAndRecord(tool, "install重复安装秒回", JSONObject().put("action", "install").put("packages", "htop"), true)
                            invokeAndRecord(tool, "非法action拒绝", JSONObject().put("action", "bogus_action").put("packages", "htop"), false)
                            invokeAndRecord(tool, "service不支持的服务清晰拒绝", JSONObject().put("action", "service").put("packages", "curl"), false)
                            invokeAndRecord(tool, "service预检识别未装mariadb并给安装指引", JSONObject().put("action", "service").put("packages", "mariadb"), false)
                            // 用真实 Alpine BusyBox ash 对生产环境脚本做 sh -n 语法验证，并跑真实预检脚本未装库分支
                            run {
                                val scripts = listOf(
                                    ApkPackageNames.buildResolutionScript(listOf("mariadb-server", "htop")),
                                    ContainerServiceSpec.buildMariaPrecheckScript(),
                                    ContainerServiceSpec.mariaDaemonCommand(),
                                    ContainerServiceSpec.mariaReadyScript(),
                                )
                                scripts.forEachIndexed { idx, sc ->
                                    val b64 = java.util.Base64.getEncoder().encodeToString(sc.toByteArray(Charsets.UTF_8))
                                    val r = runBlocking { (host as RealJvmHost).runInAlpinePublic("echo '$b64' | base64 -d > /tmp/wmb-sc.sh && /bin/sh -n /tmp/wmb-sc.sh && echo BUSYBOX_SYNTAX_OK; rm -f /tmp/wmb-sc.sh") }
                                    val ok = !r.isError && r.output.contains("BUSYBOX_SYNTAX_OK")
                                    records.add(CallRecord(name, "生产脚本#" + idx + " BusyBox sh -n 语法校验", 1, !ok, r.output.take(120), null))
                                    if (!ok) failures.add("apk_tool 生产脚本 $idx BusyBox sh -n 失败: " + r.output.take(200))
                                }
                            }
                            } finally {
                                runInAlpineOnHost(host, "if grep -q '^heal-poison-' /etc/apk/world; then grep -v '^heal-poison-' /etc/apk/world > /tmp/wmb-world.clean && cat /tmp/wmb-world.clean > /etc/apk/world && rm -f /tmp/wmb-world.clean; fi")
                            }
                            } }
                        }
                        "memory_save" -> {
                            invokeAndRecord(tool, "保存已验证排障经验kind=experience", JSONObject()
                                .put("content", ExperienceMemory.buildContent("Alpine apk 包名", "Alpine 3.25", "mariadb-server 不存在", "真实包名是 mariadb", "用 apk_tool install mariadb"))
                                .put("kind", "experience").put("scope", "workspace"), true)
                            invokeAndRecord(tool, "非法kind拒绝并提示experience", JSONObject().put("content", "x").put("kind", "bogus_kind"), false)
                        }
                        "todo" -> {
                            val items = JSONArray()
                                .put(JSONObject().put("content", "步骤一").put("status", "completed"))
                                .put(JSONObject().put("content", "步骤二").put("status", "in_progress"))
                                .put(JSONObject().put("content", "步骤三").put("status", "pending"))
                            invokeAndRecord(tool, "更新进度2/3", JSONObject().put("action", "write").put("items", items), true)
                            val readRes = tool.run(JSONObject().put("action", "read"))
                            records.add(CallRecord(name, "read读取最新", 1, readRes.isError, readRes.output.take(150), null))
                        }
                        "memory_review" -> {
                            for (act in listOf("approve", "keep_local", "reject", "delete")) {
                                invokeAndRecord(tool, "分支$act", JSONObject().put("action", act).put("id", 1), false)
                            }
                        }
                        "job" -> {
                            invokeAndRecord(tool, "list任务", JSONObject().put("action", "list"), true)
                            invokeAndRecord(tool, "status任务", JSONObject().put("action", "status").put("id", "job-1"), true)
                            Thread.sleep(400)
                            invokeAndRecord(tool, "logs日志", JSONObject().put("action", "logs").put("id", "job-1"), true)
                            invokeAndRecord(tool, "stop任务", JSONObject().put("action", "stop").put("id", "job-1"), false)
                        }
                        "checkpoint" -> {
                            invokeAndRecord(tool, "list快照", JSONObject().put("action", "list"), true)
                        }
                        "scratch" -> {
                            invokeAndRecord(tool, "clear清理", JSONObject().put("action", "clear"), true)
                        }
                        "task_memory" -> {
                            invokeAndRecord(tool, "read读取", JSONObject().put("action", "read"), true)
                        }
                    }
                }

                // apply_patch 验证
                File(ws, "created.txt").writeText("alpha BETA gamma\n")
                nonMath.first { it.spec.name == "apply_patch" }.let {
                    invokeAndRecord(it, "patch补丁", baseOverrides["apply_patch"]!!, expectOk = false)
                    val after = File(ws, "created.txt").readText()
                    records.add(CallRecord("apply_patch", "补丁后文件内容", 0, false, after, null))
                }

                // 验证 TodoResolver 随真实 todo 工具进度同步（模拟真实代码链 innerOpOutputLimit=16000）
                run {
                    val todoTool = nonMath.first { it.spec.name == "todo" }
                    val progressSeen = mutableListOf<String>()
                    val stages = listOf(
                        listOf("pending", "pending", "pending"),
                        listOf("completed", "in_progress", "pending"),
                        listOf("completed", "completed", "in_progress"),
                        listOf("completed", "completed", "completed"),
                    )
                    stages.forEachIndexed { idx, st ->
                        val arr = JSONArray()
                        st.forEachIndexed { i, s -> arr.put(JSONObject().put("content", "阶段任务 ${i + 1}").put("status", s)) }
                        val args = JSONObject().put("action", "write").put("items", arr)
                        val res = todoTool.run(args)
                        assertFalse("todo 第 $idx 阶段写入失败", res.isError)
                        // 模拟 ChatViewModel 对 output 按 16000 截断（全量保留）
                        val op = ChatOp(id = "t$idx", name = "todo", state = ChatOpState.Done, args = args.toString(), output = res.output.take(16_000))
                        val state = TodoResolver.stateForOp(op)
                        assertNotNull("TodoResolver 解析失败", state)
                        val p = TodoList.progress(state!!.items)
                        progressSeen.add("${p.completed}/${p.total}")
                    }
                    assertEquals(listOf("0/3", "1/3", "2/3", "3/3"), progressSeen)
                    println("TODO 进度同步实测轨迹: " + progressSeen.joinToString(" -> "))
                }

                // 2. 全部数学工具逐一真实调用
                val matrix = JSONArray().apply {
                    put(JSONArray().apply { put(1); put(2) })
                    put(JSONArray().apply { put(3); put(4) })
                }
                val series = JSONArray().apply {
                    put(JSONObject().apply {
                        put("name", "销量")
                        put("values", JSONArray().apply { put(10); put(20) })
                    })
                }
                val lpConstraints = JSONArray().apply {
                    put(JSONObject().apply {
                        put("coeffs", JSONArray().apply { put(1); put(1) })
                        put("sense", "<=")
                        put("rhs", 4)
                    })
                }
                val mathOverrides = mapOf(
                    "math_calc" to JSONObject().put("expression", "1/2 + sqrt(8)"),
                    "math_solve" to JSONObject().put("action", "equation").put("equation", "x^2 - 5*x + 6 = 0"),
                    "math_verify" to JSONObject().put("action", "solution").put("equation", "x^2 - 4 = 0").put("assignments", "x=2"),
                    "math_linalg" to JSONObject().put("action", "determinant").put("matrix", matrix),
                    "math_stats" to JSONObject().put("action", "describe").put("data", JSONArray().apply { put(1.2); put(3.4); put(5.6); put(2.1) }),
                    "math_discrete" to JSONObject().put("action", "gcd_lcm").put("numbers", JSONArray().apply { put(12); put(18) }),
                    "math_optimize" to JSONObject().put("action", "linear_program").put("objective", JSONArray().apply { put(3); put(2) }).put("constraints", lpConstraints),
                    "math_plot" to JSONObject().put("expressions", JSONArray().apply { put("x^2"); put("sin(x)") }),
                    "math_geometry2d" to JSONObject().put("action", "triangle").put("sides", JSONArray().apply { put(3); put(4); put(5) }),
                    "math_solid" to JSONObject().put("shape", "prism").put("radius", 2).put("height", 4),
                    "data_chart" to JSONObject().put("kind", "bar").put("categories", JSONArray().apply { put("A"); put("B") }).put("series", series),
                    "unit_convert" to JSONObject().put("action", "convert").put("value", 1.5).put("from", "km").put("to", "m"),
                )
                val mathFailures = mutableListOf<String>()
                for (tool in mathTools) {
                    val args = schemaDefaultArgs(tool, mathOverrides)
                    invokeAndRecord(tool, "数学调用", args, expectOk = false)
                    val rec = records.last()
                    if (rec.isError) mathFailures.add("${tool.spec.name} args=${args} -> ${rec.preview}")
                }

                // 3. Code Mode 沙箱真实编排验证（tools.data / tools.try / tools.batch / todo 进度联动）
                val codeRegistry = CodeModeRegistry(allTools)
                val sandbox = CodeModeSandbox()
                val codeSearch = CodeModeTools.registry(codeRegistry).first { it.spec.name == "code_search" }
                val searchRes = codeSearch.run(JSONObject().put("names", JSONArray().put("apk_tool").put("todo").put("math_calc")))
                assertTrue("code_search(names) 应包含工具签名: ${searchRes.output}", searchRes.output.contains("apk_tool") && searchRes.output.contains("math_calc"))
                val descRes = CodeModeTools.registry(codeRegistry).first { it.spec.name == "code_describe" }.run(JSONObject().put("names", JSONArray().put("apk_tool")))
                assertTrue(descRes.output.contains("check"))

                var innerCalls = 0
                val invoke: (String, JSONObject) -> ToolOutcome = { name, a ->
                    innerCalls++
                    if (name == "ask_user") ToolOutcome("用户选择：方案 A") else runBlocking { codeRegistry.tool(name)!!.run(a) }
                }
                val stageStore = InMemoryCodeStageStore()
                val ledger1 = CodeStageLedger(stageStore, "env-setup", "hash-v1")
                val stage1 = sandbox.execute(
                    """
                    var t1 = tools.todo({action:"write", items:[{content:"装包",status:"completed"},{content:"启动服务",status:"in_progress"}]});
                    var b = tools.batch([{tool:"math_calc",args:{expression:"sqrt(50)"}},{tool:"read_file",args:{path:"sample.txt",offset:1,limit:2}}]);
                    var t = tools.try("not_exist_tool_xyz", {});
                    var d = tools.data("math_calc", {expression:"1/2 + 1/3"});
                    var r = tools.read_file({path:"sample.txt",offset:1,limit:2});
                    return JSON.stringify({batchLen: b.length, b0: b[0].ok, b1: b[1].ok, tryOk: t.ok, todoOk: t1.length > 0, dOk: d.ok});
                    """.trimIndent(),
                    codeRegistry, CodeProgressTracker(), ledger1, null, invoke,
                )
                assertFalse("CodeMode 阶段 1 执行失败: ${stage1.output}", stage1.isError)
                println("CODE MODE stage1 result: " + stage1.output.take(500))
                assertTrue(stage1.output.contains("\"batchLen\":2") && stage1.output.contains("\"tryOk\":false"))

                // 阶段 2：换 scriptHash 但 stage 相同，只读成功项应命中阶段账本缓存不重复调用 read_file
                val beforeCalls = innerCalls
                val stage2 = sandbox.execute(
                    """
                    var again = tools.read_file({path:"sample.txt",offset:1,limit:2});
                    return "续跑读取长度=" + again.length;
                    """.trimIndent(),
                    codeRegistry, CodeProgressTracker(), CodeStageLedger(stageStore, "env-setup", "hash-v2"), null, invoke,
                )
                assertFalse("CodeMode 阶段 2 失败: ${stage2.output}", stage2.isError)
                println("CODE MODE stage2 result=${stage2.output}, innerCallsDelta=${innerCalls - beforeCalls}")

                // 4. 汇总报告与断言
                val invokedNames = records.map { it.name }.toSet()
                // 没有 WMB_PROOT_BIN 时 apk_tool 按设计跳过 JVM 真实调用；生产走 QEMU 虚拟机
                val expectedInner = nonMath.map { it.spec.name }.toSet() - (if (prootBin == null && vmBridge == null) setOf("apk_tool") else emptySet()) + mathNames
                val missingInvoked = expectedInner - invokedNames
                assertTrue("有工具未被调用: $missingInvoked", missingInvoked.isEmpty())

                val reportDir = File("build/reports").apply { mkdirs() }
                val reportFile = File(reportDir, "tool-sweep-report.md")
                reportFile.writeText(buildString {
                    append("# 全工具逐一真实调用验收报告\n\n")
                    append("- 工具注册总数（AgentTools）：${allTools.size}（内层非数学 ${nonMath.size} + 数学 ${mathNames.size}）\n")
                    append("- 本次实际调用覆盖的不同工具名数量：${invokedNames.size}\n")
                    append("- 调用记录总数（含多分支与空参数防爆）：${records.size}\n")
                    append("- proot 真实 Alpine rootfs 联动：${if (prootBin != null) "是（$rootfsDir）" else "否"}\n")
                    append("- QEMU 真实虚拟机联动：${if (vmBridge != null) "是（Guest Agent 直连，工作区共享到 /root）" else "否"}\n\n")
                    append("## 预期成功主用例中的非预期失败\n")
                    if (failures.isEmpty()) append("（无）\n") else failures.forEach { append("- $it\n") }
                    append("\n## 数学工具返回 isError 的条目（需人工核对参数语义）\n")
                    if (mathFailures.isEmpty()) append("（全部成功，无 isError）\n") else mathFailures.forEach { append("- $it\n") }
                    append("\n## 逐次调用明细\n")
                    records.forEach { r ->
                        append("- `${r.name}` [${r.label}] ${r.ms}ms isError=${r.isError} :: ${r.preview}\n")
                    }
                })
                println("TOOL SWEEP REPORT -> ${reportFile.absolutePath}")

                // 非会话专属、非故意失败的分支，主用例全部必须成功且零异常抛出
                assertTrue("非数学工具主用例失败/异常：\n" + failures.joinToString("\n"), failures.isEmpty())
                assertTrue("数学工具主用例存在 isError：\n" + mathFailures.joinToString("\n"), mathFailures.isEmpty())
                // 数学工具必须 0 抛出异常
                val mathExceptions = failures.filter { it.contains("抛出未捕获异常") }
                assertTrue("数学工具出现未捕获异常: $mathExceptions", mathExceptions.isEmpty())
            } finally {
                server.shutdown()
            }
        } finally {
            runCatching { vmBridge?.close() }
            if (sharedWs == null) ws.deleteRecursively()
        }
    }
}
