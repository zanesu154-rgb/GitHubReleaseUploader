package com.uploader.github

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import com.uploader.github.databinding.ActivityMainBinding
import kotlinx.coroutines.*
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private val items = mutableListOf<UploadItem>()
    private var runner: UploadRunner? = null
    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val junk = setOf("thumbs.db", "desktop.ini", ".ds_store")

    private val pickFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        var added = 0
        for (u in uris) {
            val (name, size) = queryMeta(u)
            if (items.none { it.uri == u }) {
                items.add(UploadItem(u, name, name, size))
                added++
            }
        }
        if (added > 0) updateFilesSummary()
    }

    private val pickFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri == null) return@registerForActivityResult
        val root = DocumentFile.fromTreeUri(this, treeUri) ?: return@registerForActivityResult
        val rootName = root.name ?: "folder"
        walkFolder(root, rootName)
        updateFilesSummary()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        loadPrefs()

        b.toggleMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val isPush = checkedId == R.id.btnModePush
            b.panelRelease.visibility = if (isPush) View.GONE else View.VISIBLE
            b.panelPush.visibility = if (isPush) View.VISIBLE else View.GONE
            b.btnStart.text = if (isPush) "开始推送" else "开始上传"
        }

        b.btnVerifyToken.setOnClickListener { verifyToken() }
        b.btnPickFiles.setOnClickListener { pickFilesLauncher.launch(arrayOf("*/*")) }
        b.btnPickFolder.setOnClickListener { pickFolderLauncher.launch(null) }
        b.btnClear.setOnClickListener {
            items.clear()
            updateFilesSummary()
        }
        b.btnStart.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener {
            runner?.cancelled?.set(true)
            appendLog("正在取消…")
        }
        b.btnCopyLinks.setOnClickListener {
            val links = runner?.links ?: return@setOnClickListener
            if (links.isEmpty()) return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("links", links.joinToString("\n")))
            Toast.makeText(this, "已复制 ${links.size} 个链接", Toast.LENGTH_SHORT).show()
        }
    }

    private fun walkFolder(dir: DocumentFile, prefix: String) {
        for (f in dir.listFiles()) {
            val name = f.name ?: continue
            if (f.isDirectory) {
                if (name.equals(".git", true)) continue
                walkFolder(f, "$prefix/$name")
            } else if (f.isFile) {
                if (name.lowercase() in junk) continue
                val u = f.uri
                if (items.none { it.uri == u }) {
                    items.add(UploadItem(u, name, "$prefix/$name", f.length()))
                }
            }
        }
    }

    private fun queryMeta(uri: Uri): Pair<String, Long> {
        var name = "file"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0) size = c.getLong(si)
            }
        }
        return name to size
    }

    private fun updateFilesSummary() {
        val total = items.sumOf { it.size }
        b.tvFilesSummary.text = if (items.isEmpty()) {
            "还没有选择文件"
        } else {
            "已选 ${items.size} 个文件，合计 ${Util.formatBytes(total.toDouble())}"
        }
    }

    private fun verifyToken() {
        val token = b.etToken.text?.toString()?.trim().orEmpty()
        if (token.isEmpty()) {
            Toast.makeText(this, "请先输入 GitHub Token", Toast.LENGTH_SHORT).show()
            return
        }
        savePrefs()
        b.tvAccount.text = "验证中…"
        scope.launch(Dispatchers.IO) {
            val api = GitHubApi("", token, b.etProxy.text?.toString().orEmpty())
            val (st, body) = api.request("GET", "https://api.github.com/user")
            withContext(Dispatchers.Main) {
                b.tvAccount.text = if (st == 200) {
                    "● 已登录 ${JSONObject(body).optString("login")}"
                } else {
                    "验证失败 (HTTP $st)"
                }
            }
        }
    }

    private fun startUpload() {
        val token = b.etToken.text?.toString()?.trim().orEmpty()
        val repo = Util.normalizeRepo(b.etRepo.text?.toString())
        if (token.isEmpty()) { Toast.makeText(this, "请填写 GitHub Token", Toast.LENGTH_SHORT).show(); return }
        if (repo == null) { Toast.makeText(this, "仓库格式应为 owner/repo", Toast.LENGTH_SHORT).show(); return }
        if (items.isEmpty()) { Toast.makeText(this, "请先选择文件", Toast.LENGTH_SHORT).show(); return }

        val isPush = b.toggleMode.checkedButtonId == R.id.btnModePush
        val tag = b.etTag.text?.toString()?.trim().orEmpty()
        if (!isPush && tag.isEmpty()) {
            Toast.makeText(this, "请填写 Release 标签", Toast.LENGTH_SHORT).show()
            return
        }

        savePrefs()
        b.tvLog.text = ""
        b.progressBar.progress = 0
        b.btnStart.isEnabled = false
        b.btnCancel.isEnabled = true
        b.btnCopyLinks.isEnabled = false

        val parallel = b.etParallel.text?.toString()?.toIntOrNull()?.coerceIn(1, 8) ?: 3
        val retry = b.etRetry.text?.toString()?.toIntOrNull()?.coerceIn(0, 10) ?: 2
        val proxy = b.etProxy.text?.toString().orEmpty()
        val totalBytes = items.sumOf { it.size }.coerceAtLeast(1L)

        val api = GitHubApi(repo, token, proxy)
        val r = UploadRunner(contentResolver, api, items.toList(), parallel, retry) { msg ->
            runOnUiThread { appendLog(msg) }
        }
        runner = r

        val ticker = scope.launch {
            while (isActive) {
                val done = r.totalDone()
                b.progressBar.progress = ((done * 1000.0) / totalBytes).toInt().coerceIn(0, 1000)
                b.tvStatus.text = "已上传 ${Util.formatBytes(done.toDouble())} / ${Util.formatBytes(totalBytes.toDouble())}"
                delay(400)
            }
        }

        job = scope.launch(Dispatchers.IO) {
            val ok = if (isPush) {
                r.runPush(
                    b.etBranch.text?.toString().orEmpty(),
                    b.etDir.text?.toString().orEmpty(),
                    b.etMessage.text?.toString().orEmpty()
                )
            } else {
                r.runRelease(tag, b.chkCreate.isChecked, b.chkOverwrite.isChecked)
            }
            ticker.cancel()
            withContext(Dispatchers.Main) {
                b.btnStart.isEnabled = true
                b.btnCancel.isEnabled = false
                b.btnCopyLinks.isEnabled = r.links.isNotEmpty()
                if (ok) {
                    b.progressBar.progress = 1000
                    b.tvStatus.text = "全部完成 ✔"
                } else {
                    b.tvStatus.text = if (r.cancelled.get()) "已取消" else "部分失败，请查看日志"
                }
            }
        }
    }

    private fun appendLog(msg: String) {
        b.tvLog.append(msg + "\n")
    }

    private fun savePrefs() {
        getSharedPreferences("cfg", MODE_PRIVATE).edit()
            .putString("token", b.etToken.text?.toString().orEmpty())
            .putString("repo", b.etRepo.text?.toString().orEmpty())
            .putString("tag", b.etTag.text?.toString().orEmpty())
            .putString("branch", b.etBranch.text?.toString().orEmpty())
            .putString("dir", b.etDir.text?.toString().orEmpty())
            .putString("proxy", b.etProxy.text?.toString().orEmpty())
            .apply()
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        b.etToken.setText(p.getString("token", ""))
        b.etRepo.setText(p.getString("repo", ""))
        b.etTag.setText(p.getString("tag", ""))
        b.etBranch.setText(p.getString("branch", ""))
        b.etDir.setText(p.getString("dir", ""))
        b.etProxy.setText(p.getString("proxy", ""))
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
