package com.uploader.github

import android.content.ContentResolver
import android.net.Uri
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLongArray

data class UploadItem(
    val uri: Uri,
    val name: String,
    val relPath: String,
    val size: Long
)

object Util {
    fun normalizeRepo(input: String?): String? {
        if (input == null) return null
        var s = input.trim()
        s = s.replace(Regex("^(https?://)?(www\\.)?github\\.com/", RegexOption.IGNORE_CASE), "")
        if (s.startsWith("git@github.com:", ignoreCase = true)) s = s.substring(15)
        s = s.substringBefore('?').substringBefore('#').trim('/')
        val parts = s.split('/')
        if (parts.size < 2) return null
        val owner = parts[0]
        var repo = parts[1]
        if (repo.endsWith(".git", ignoreCase = true)) repo = repo.dropLast(4)
        val ok = Regex("^[A-Za-z0-9_.\\-]+$")
        return if (ok.matches(owner) && ok.matches(repo)) "$owner/$repo" else null
    }

    fun cleanRelPath(s: String?): String {
        if (s == null) return ""
        return s.replace('\\', '/')
            .split('/')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
            .joinToString("/")
    }

    fun escapePath(path: String): String {
        val clean = cleanRelPath(path)
        if (clean.isEmpty()) return ""
        return clean.split('/').joinToString("/") {
            URLEncoder.encode(it, "UTF-8").replace("+", "%20")
        }
    }

    fun formatBytes(bytes: Double): String {
        if (bytes >= 1073741824.0) return String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        if (bytes >= 1048576.0) return String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        if (bytes >= 1024.0) return String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        return String.format(Locale.US, "%.0f B", bytes)
    }

    fun sha256(resolver: ContentResolver, uri: Uri): String {
        val md = MessageDigest.getInstance("SHA-256")
        resolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(1 shl 18)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun gitBlobSha1(resolver: ContentResolver, uri: Uri, size: Long): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update("blob $size\u0000".toByteArray(Charsets.US_ASCII))
        resolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(1 shl 18)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

class GitHubApi(
    val repo: String,
    val token: String,
    proxyStr: String
) {
    val apiBase = "https://api.github.com/repos/$repo"
    val client: OkHttpClient

    init {
        val builder = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
        val p = parseProxy(proxyStr)
        if (p != null) builder.proxy(p) else builder.proxy(Proxy.NO_PROXY)
        client = builder.build()
    }

    private fun parseProxy(raw: String): Proxy? {
        val s = raw.trim().removePrefix("http://").removePrefix("https://")
        if (s.isEmpty()) return null
        val idx = s.lastIndexOf(':')
        if (idx <= 0) return null
        val host = s.substring(0, idx)
        val port = s.substring(idx + 1).toIntOrNull() ?: return null
        return Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port))
    }

    fun request(method: String, url: String, jsonBody: String? = null): Pair<Int, String> {
        val body = jsonBody?.toRequestBody("application/json; charset=utf-8".toMediaType())
            ?: if (method in listOf("POST", "PUT", "PATCH")) ByteArray(0).toRequestBody(null) else null
        val req = Request.Builder()
            .url(url)
            .method(method, body)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "GitHubReleaseUploader-Android")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        } catch (e: Exception) {
            0 to (e.message ?: "Network error")
        }
    }

    fun streamFile(
        method: String,
        url: String,
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        cancelled: AtomicBoolean,
        onBytes: (Long) -> Unit
    ): Pair<Int, String> {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = size
            override fun writeTo(sink: BufferedSink) {
                resolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(1 shl 17)
                    var sent = 0L
                    while (!cancelled.get()) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        onBytes(sent)
                    }
                } ?: throw IllegalStateException("Cannot open file stream")
            }
        }
        val req = Request.Builder()
            .url(url)
            .method(method, body)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "GitHubReleaseUploader-Android")
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        } catch (e: Exception) {
            0 to (e.message ?: "Upload failed")
        }
    }

    fun sendFileJsonBase64(
        method: String,
        url: String,
        prefix: String,
        suffix: String,
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        cancelled: AtomicBoolean,
        onBytes: (Long) -> Unit
    ): Pair<Int, String> {
        val preBytes = prefix.toByteArray(Charsets.UTF_8)
        val sufBytes = suffix.toByteArray(Charsets.UTF_8)
        val b64Len = ((size + 2) / 3) * 4
        val body = object : RequestBody() {
            override fun contentType() = "application/json; charset=utf-8".toMediaType()
            override fun contentLength() = preBytes.size + b64Len + sufBytes.size
            override fun writeTo(sink: BufferedSink) {
                sink.write(preBytes)
                resolver.openInputStream(uri)?.use { input ->
                    val buf = ByteArray(3 * 65536) // 3 的倍数，Base64 分块无填充
                    var sent = 0L
                    while (!cancelled.get()) {
                        val n = readFull(input, buf)
                        if (n <= 0) break
                        val enc = Base64.encode(buf, 0, n, Base64.NO_WRAP)
                        sink.write(enc)
                        sent += n
                        onBytes(sent)
                        if (n < buf.size) break
                    }
                }
                sink.write(sufBytes)
            }
        }
        val req = Request.Builder()
            .url(url)
            .method(method, body)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "GitHubReleaseUploader-Android")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string() ?: "")
            }
        } catch (e: Exception) {
            0 to (e.message ?: "Upload failed")
        }
    }

    private fun readFull(input: InputStream, buf: ByteArray): Int {
        var total = 0
        while (total < buf.size) {
            val n = input.read(buf, total, buf.size - total)
            if (n <= 0) break
            total += n
        }
        return total
    }
}

class UploadRunner(
    private val resolver: ContentResolver,
    private val api: GitHubApi,
    private val items: List<UploadItem>,
    private val parallel: Int,
    private val retry: Int,
    private val onLog: (String) -> Unit
) {
    val cancelled = AtomicBoolean(false)
    val doneBytes = AtomicLongArray(items.size)
    val links = mutableListOf<String>()
    val failureCount = AtomicInteger(0)

    fun totalDone(): Long {
        var s = 0L
        for (i in 0 until doneBytes.length()) s += doneBytes.get(i)
        return s
    }

    fun runRelease(tag: String, createRelease: Boolean, overwrite: Boolean): Boolean {
        val dupCheck = mutableSetOf<String>()
        for (it in items) {
            if (!dupCheck.add(it.name.lowercase(Locale.US))) {
                onLog("× 重名文件：${it.name}（Release 不分目录，不能同名）")
                return false
            }
        }
        val (st, body) = api.request("GET", "${api.apiBase}/releases/tags/${Util.escapePath(tag)}")
        var releaseId = 0L
        var releaseUrl = ""
        if (st == 200) {
            val obj = JSONObject(body)
            releaseId = obj.optLong("id")
            releaseUrl = obj.optString("html_url")
            onLog("找到 Release：$releaseUrl")
        } else if (st == 404 && createRelease) {
            val payload = JSONObject().put("tag_name", tag).put("name", tag).put("draft", false)
            val (cs, cb) = api.request("POST", "${api.apiBase}/releases", payload.toString())
            if (cs !in 200..201) {
                onLog("× 创建 Release 失败 HTTP $cs: $cb")
                return false
            }
            val obj = JSONObject(cb)
            releaseId = obj.optLong("id")
            releaseUrl = obj.optString("html_url")
            onLog("已创建 Release：$releaseUrl")
        } else {
            onLog("× 读取 Release 失败 HTTP $st")
            return false
        }

        val existing = fetchAssets(releaseId)
        val skip = BooleanArray(items.size)
        for (i in items.indices) {
            val it = items[i]
            val found = existing.find {
                it.optString("name").equals(items[i].name, true) ||
                    it.optString("label").equals(items[i].name, true)
            }
            if (found != null) {
                val state = found.optString("state")
                val id = found.optLong("id")
                if (state != "uploaded" || overwrite) {
                    api.request("DELETE", "${api.apiBase}/releases/assets/$id")
                    onLog("删除旧附件：${it.name}")
                } else if (found.optLong("size") == it.size) {
                    skip[i] = true
                    doneBytes.set(i, it.size)
                    synchronized(links) { links.add(found.optString("browser_download_url")) }
                    onLog("跳过已存在：${it.name}")
                } else {
                    onLog("× ${it.name} 已存在且大小不同，未勾选覆盖")
                    failureCount.incrementAndGet()
                    skip[i] = true
                }
            }
        }

        runWorkers { idx ->
            if (skip[idx]) return@runWorkers
            val it = items[idx]
            val url = "https://uploads.github.com/repos/${api.repo}/releases/$releaseId/assets?name=${
                URLEncoder.encode(it.name, "UTF-8").replace("+", "%20")
            }&label=${URLEncoder.encode(it.name, "UTF-8").replace("+", "%20")}"
            var ok = false
            for (attempt in 0..retry) {
                if (cancelled.get()) break
                doneBytes.set(idx, 0)
                val (code, respBody) = api.streamFile("POST", url, resolver, it.uri, it.size, cancelled) { b ->
                    doneBytes.set(idx, b)
                }
                if (code == 201) {
                    val j = JSONObject(respBody)
                    val dlUrl = j.optString("browser_download_url")
                    val digest = j.optString("digest")
                    var hashNote = ""
                    if (digest.startsWith("sha256:")) {
                        val localHash = Util.sha256(resolver, it.uri)
                        val match = localHash.equals(digest.removePrefix("sha256:"), true)
                        hashNote = if (match) " [sha256 一致]" else " [sha256 不一致!]"
                    }
                    synchronized(links) { if (dlUrl.isNotEmpty()) links.add(dlUrl) }
                    doneBytes.set(idx, it.size)
                    onLog("√ ${it.name} (${Util.formatBytes(it.size.toDouble())})$hashNote")
                    ok = true
                    break
                } else {
                    onLog("× ${it.name} 第 ${attempt + 1} 次失败 HTTP $code")
                    if (code == 401 || code == 404) break
                }
            }
            if (!ok && !cancelled.get()) failureCount.incrementAndGet()
        }
        onLog("Release: $releaseUrl")
        return failureCount.get() == 0 && !cancelled.get()
    }

    fun runPush(branchInput: String, dirInput: String, msgInput: String): Boolean {
        val dir = Util.cleanRelPath(dirInput)
        val paths = items.map { Util.cleanRelPath(if (dir.isNotEmpty()) "$dir/${it.relPath}" else it.relPath) }
        val (rs, rb) = api.request("GET", api.apiBase)
        if (rs != 200) {
            onLog("× 读取仓库失败 HTTP $rs")
            return false
        }
        val repoObj = JSONObject(rb)
        val defBranch = repoObj.optString("default_branch").ifEmpty { "main" }
        val branch = branchInput.trim().ifEmpty { defBranch }

        var (hs, hb) = api.request("GET", "${api.apiBase}/git/ref/heads/${Util.escapePath(branch)}")
        if (hs == 409) {
            onLog("空仓库：改用 Contents API 逐个提交到 $defBranch")
            for (i in items.indices) {
                if (cancelled.get()) break
                val it = items[i]
                val msg = msgInput.trim().ifEmpty { "Upload ${paths[i]}" }
                val (cs, _) = api.sendFileJsonBase64(
                    "PUT",
                    "${api.apiBase}/contents/${Util.escapePath(paths[i])}",
                    "{\"message\":${JSONObject.quote(msg)},\"content\":\"",
                    "\"}",
                    resolver, it.uri, it.size, cancelled
                ) { b -> doneBytes.set(i, b) }
                if (cs in 200..201) {
                    doneBytes.set(i, it.size)
                    synchronized(links) {
                        links.add("https://raw.githubusercontent.com/${api.repo}/${Util.escapePath(defBranch)}/${Util.escapePath(paths[i])}")
                    }
                    onLog("√ ${paths[i]}")
                } else {
                    failureCount.incrementAndGet()
                    onLog("× ${paths[i]} HTTP $cs")
                }
            }
            return failureCount.get() == 0 && !cancelled.get()
        }

        var headSha = if (hs == 200) JSONObject(hb).getJSONObject("object").getString("sha") else ""
        if (headSha.isEmpty() && hs == 404 && branch != defBranch) {
            val (bs, bb) = api.request("GET", "${api.apiBase}/git/ref/heads/${Util.escapePath(defBranch)}")
            if (bs != 200) { onLog("× 读取默认分支失败 HTTP $bs"); return false }
            val baseSha = JSONObject(bb).getJSONObject("object").getString("sha")
            val (cs, _) = api.request("POST", "${api.apiBase}/git/refs",
                JSONObject().put("ref", "refs/heads/$branch").put("sha", baseSha).toString())
            if (cs != 201) { onLog("× 新建分支失败 HTTP $cs"); return false }
            headSha = baseSha
            onLog("已从 $defBranch 新建分支 $branch")
        }
        if (headSha.isEmpty()) { onLog("× 读取分支失败 HTTP $hs"); return false }

        val (cs, cb) = api.request("GET", "${api.apiBase}/git/commits/$headSha")
        if (cs != 200) { onLog("× 读取最新提交失败"); return false }
        var treeSha = JSONObject(cb).getJSONObject("tree").getString("sha")

        val blobShas = arrayOfNulls<String>(items.size)
        val changed = BooleanArray(items.size)

        runWorkers { idx ->
            val it = items[idx]
            val localSha1 = Util.gitBlobSha1(resolver, it.uri, it.size)
            var ok = false
            for (attempt in 0..retry) {
                if (cancelled.get()) break
                doneBytes.set(idx, 0)
                val (bs, bb) = api.sendFileJsonBase64(
                    "POST", "${api.apiBase}/git/blobs",
                    "{\"encoding\":\"base64\",\"content\":\"", "\"}",
                    resolver, it.uri, it.size, cancelled
                ) { b -> doneBytes.set(idx, b) }
                if (bs == 201 && JSONObject(bb).optString("sha").equals(localSha1, true)) {
                    blobShas[idx] = localSha1
                    changed[idx] = true
                    doneBytes.set(idx, it.size)
                    onLog("√ ${paths[idx]} (${Util.formatBytes(it.size.toDouble())})")
                    ok = true
                    break
                } else {
                    onLog("× ${paths[idx]} 第 ${attempt + 1} 次失败 HTTP $bs")
                    if (bs == 401 || bs == 404 || bs == 422) break
                }
            }
            if (!ok && !cancelled.get()) failureCount.incrementAndGet()
        }

        if (cancelled.get()) return false
        val entries = JSONArray()
        for (i in items.indices) {
            if (!changed[i] || blobShas[i] == null) continue
            entries.put(JSONObject().put("path", paths[i]).put("mode", "100644").put("type", "blob").put("sha", blobShas[i]))
        }
        if (entries.length() == 0) {
            onLog("没有可提交的文件")
            return failureCount.get() == 0
        }

        val msg = msgInput.trim().ifEmpty { "Upload ${entries.length()} file(s)" }
        var committed = false
        for (attempt in 1..4) {
            val (ts, tb) = api.request("POST", "${api.apiBase}/git/trees",
                JSONObject().put("base_tree", treeSha).put("tree", entries).toString())
            if (ts != 201) break
            val newTree = JSONObject(tb).getString("sha")
            val (cms, cmb) = api.request("POST", "${api.apiBase}/git/commits",
                JSONObject().put("message", msg).put("tree", newTree).put("parents", JSONArray().put(headSha)).toString())
            if (cms != 201) break
            val commitSha = JSONObject(cmb).getString("sha")
            val (ps, _) = api.request("PATCH", "${api.apiBase}/git/refs/heads/${Util.escapePath(branch)}",
                JSONObject().put("sha", commitSha).put("force", false).toString())
            if (ps == 200) {
                onLog("已提交 ${commitSha.take(7)}: https://github.com/${api.repo}/commit/$commitSha")
                committed = true
                break
            }
            if (ps == 422 || ps == 409) {
                val (nhs, nhb) = api.request("GET", "${api.apiBase}/git/ref/heads/${Util.escapePath(branch)}")
                if (nhs != 200) break
                headSha = JSONObject(nhb).getJSONObject("object").getString("sha")
                val (ncs, ncb) = api.request("GET", "${api.apiBase}/git/commits/$headSha")
                if (ncs != 200) break
                treeSha = JSONObject(ncb).getJSONObject("tree").getString("sha")
            } else break
        }
        if (!committed) return false
        for (i in items.indices) {
            if (changed[i]) {
                synchronized(links) {
                    links.add("https://raw.githubusercontent.com/${api.repo}/${Util.escapePath(branch)}/${Util.escapePath(paths[i])}")
                }
            }
        }
        return failureCount.get() == 0
    }

    private fun fetchAssets(releaseId: Long): List<JSONObject> {
        val list = mutableListOf<JSONObject>()
        val (st, body) = api.request("GET", "${api.apiBase}/releases/$releaseId/assets?per_page=100")
        if (st == 200) {
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) list.add(arr.getJSONObject(i))
        }
        return list
    }

    private fun runWorkers(block: (Int) -> Unit) {
        val next = AtomicInteger(0)
        val count = parallel.coerceIn(1, items.size.coerceAtLeast(1))
        val threads = (0 until count).map {
            Thread {
                while (!cancelled.get()) {
                    val idx = next.getAndIncrement()
                    if (idx >= items.size) break
                    try { block(idx) } catch (e: Exception) {
                        failureCount.incrementAndGet()
                        onLog("× ${items[idx].name}: ${e.message}")
                    }
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
    }
}
