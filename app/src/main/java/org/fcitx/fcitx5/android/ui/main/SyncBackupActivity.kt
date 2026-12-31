/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.UserDataManager
import org.fcitx.fcitx5.android.data.clipboard.ClipboardPeerSync
import org.fcitx.fcitx5.android.data.webdav.WebDavClient
import org.fcitx.fcitx5.android.data.webdav.WebDavClipboardDelta
import org.fcitx.fcitx5.android.data.webdav.WebDavSyncManager
import org.fcitx.fcitx5.android.data.webdav.WebDavSyncStore
import org.fcitx.fcitx5.android.utils.toast
import splitties.dimensions.dp

/**
 * 梦 · 同步与备份：独立设置入口（设置首页「同步与备份」进入）。
 *
 * 承载两类能力，不再挂在剪切板管理页的弹窗链上：
 * - **WebDAV 云备份**：配置、立即备份、版本恢复、剪贴板增量、自动备份（7 天）、保留份数；
 * - **对等同步（局域网）**：状态展示 + 跳转剪切板管理页的同步菜单。
 */
class SyncBackupActivity : AppCompatActivity() {

    private val scope get() = lifecycleScope
    private lateinit var content: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val root = ScrollView(this)
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        root.addView(content)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            root.updatePadding(top = bars.top, bottom = bars.bottom)
            insets
        }
        rebuild()
    }

    // ---------------- UI 骨架 ----------------

    private fun section(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        updatePadding(top = dp(16), bottom = dp(6))
    }

    private fun status(text: String): TextView = TextView(this).apply {
        this.text = text
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundColor(0x14118888)
        setTextIsSelectable(true)
    }

    /**
     * 注意：不能用 MaterialButton —— 本 App 的主题是 Theme.FcitxAppTheme（AppCompat），
     * 不是 Theme.MaterialComponents，实例化会直接抛 "The style on this component requires
     * your app theme to be Theme.MaterialComponents"，把整个区块炸掉。
     * 这里用 AppCompatButton（纯 AppCompat，不挑主题）。
     */
    private fun button(label: String, onClick: () -> Unit): Button =
        androidx.appcompat.widget.AppCompatButton(this).apply {
            text = label
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun note(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setPadding(0, dp(10), 0, 0)
    }

    /** 每次操作后整页重画，状态永远新鲜。每个区块独立容错，一处异常不吞整页。 */
    private fun rebuild() {
        content.removeAllViews()
        content.addView(TextView(this).apply {
            text = "同步与备份"; textSize = 22f; updatePadding(top = dp(24), bottom = dp(8))
        })
        runCatching { peerSection() }
            .onFailure { addError("对等同步状态读取失败：${it.message}"); android.util.Log.w("SyncBackup", "peer section", it) }
        runCatching { webdavSection() }
            .onFailure { addError("WebDAV 状态读取失败：${it.message}"); android.util.Log.w("SyncBackup", "webdav section", it) }
    }

    private fun addError(msg: String) {
        content.addView(TextView(this).apply {
            text = msg; textSize = 13f; setPadding(0, dp(8), 0, 0)
        })
    }

    private fun peerSection() {
        content.addView(section("对等同步（局域网）"))
        content.addView(status(if (ClipboardPeerSync.running) {
            "已开启 · 已配对 ${ClipboardPeerSync.trustedPeers().size} 台 · 发现 ${ClipboardPeerSync.devices().size} 台"
        } else "未开启。同一 Wi-Fi 内配对后双向同步文字、图片与词库。"))
        content.addView(button("打开剪切板同步菜单") {
            startActivity(Intent(this, ClipboardManageActivity::class.java)
                .putExtra("show_sync", true))
        })

    }

    private fun webdavSection() {
        content.addView(section("WebDAV 云备份（端到端加密）"))
        if (!WebDavSyncStore.isConfigured()) {
            content.addView(status(
                "未配置。用 WebDAV 网盘（如坚果云）做加密云备份：\n" +
                    "① 填服务器地址 + 账号 + 应用密码；\n" +
                    "② 设一个「主密码」——备份用它加密，云端和服务器都看不到内容；\n" +
                    "③ 主密码忘了 = 备份作废，务必记牢。"
            ))
            content.addView(button("配置服务器与主密码") { showConfigDialog() })
            return
        }
        content.addView(status(
            "服务器：${WebDavSyncStore.serverUrl()}\n账号：${WebDavSyncStore.username()}\n" +
                "主密码：${if (WebDavSyncStore.cachedMasterPassword() != null) "已保存（无需再输）" else "未保存（下次操作会问一次）"}\n" +
                "自动备份：${if (WebDavSyncStore.autoBackup()) "开（7 天一次）" else "关"} · " +
                "保留 ${WebDavSyncStore.keepVersions()} 份版本"
        ))
        content.addView(button("测试连接") { doTestConnection() })
        content.addView(button("立即备份（整包加密上传）") { doBackup() })
        content.addView(button("查看 / 恢复云端备份") { showVersions() })
        content.addView(button("剪贴板增量：上传 / 拉取") { showDeltaDialog() })
        content.addView(button("自动备份：${if (WebDavSyncStore.autoBackup()) "开（7 天一次）" else "关"}") { toggleAutoBackup() })
        content.addView(button("保留版本数：${WebDavSyncStore.keepVersions()} 份") { pickKeepVersions() })
        content.addView(button("重新配置 / 更改主密码") { showConfigDialog() })
        content.addView(button("清除 WebDAV 配置") {
            AlertDialog.Builder(this)
                .setTitle("清除配置")
                .setMessage("只清除本机的服务器配置，不动云端已有的备份。确定？")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("清除") { _, _ -> WebDavSyncStore.clearAll(); rebuild() }
                .show()
        })
        content.addView(note(
            "备份内容 = 「导入用户数据」整包（设置 / 词库 / 剪贴板 / 插件设置项…），剔除主题本体与密码库；" +
                "用主密码端到端加密后上传，云端只存密文。"
        ))
    }

    // ---------------- 配置 ----------------

    // ---------------- 输入框（带标题、圆角描边、不再裸贴在白色对话框上） ----------------

    /** 一行小标题 + 一个带圆角描边的输入框；返回输入框本身。 */
    private fun labeledField(
        parent: LinearLayout,
        label: String,
        hint: String,
        value: String,
        password: Boolean = false,
        singleLine: Boolean = true,
    ): EditText {
        parent.addView(TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(0xFF6B6B7B.toInt())
            setPadding(dp(2), dp(14), 0, dp(5))
        })
        val edit = EditText(this).apply {
            this.hint = hint
            setHintTextColor(0xFFB0B0BE.toInt())
            setText(value)
            textSize = 14f
            setSingleLine(singleLine)
            setBackgroundResource(R.drawable.bg_input_field)
            setPadding(dp(12), dp(11), dp(12), dp(11))
            if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        parent.addView(edit, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        return edit
    }

    private fun showConfigDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(4))
        }
        box.addView(TextView(this).apply {
            text = "连接信息"
            textSize = 13f
            setTextColor(0xFF8888A0.toInt())
            setPadding(dp(2), dp(10), 0, 0)
        })
        val urlField = labeledField(
            box, "服务器地址", "https://dav.jianguoyun.com/dav/", WebDavSyncStore.serverUrl()
        )
        val userField = labeledField(box, "账号", "邮箱或用户名", WebDavSyncStore.username())
        val passField = labeledField(box, "应用密码", "网盘生成的第三方应用密码", "", password = true)

        box.addView(TextView(this).apply {
            text = "加密主密码"
            textSize = 13f
            setTextColor(0xFF8888A0.toInt())
            setPadding(dp(2), dp(22), 0, 0)
        })
        box.addView(TextView(this).apply {
            text = "备份在手机上用它加密后才上传，云端只存密文。忘了主密码 = 备份作废。"
            textSize = 12f
            setTextColor(0xFF9090A0.toInt())
            setPadding(dp(2), dp(4), 0, 0)
        })
        val masterField = labeledField(box, "主密码", "至少 8 位", "", password = true)
        val masterField2 = labeledField(box, "再输一遍", "确认主密码", "", password = true)

        val scroll = ScrollView(this).apply { addView(box) }
        val dialog = AlertDialog.Builder(this)
            .setTitle("WebDAV 配置")
            .setView(scroll)
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton("测试连接", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val url = urlField.text.toString().trim()
            val user = userField.text.toString().trim()
            val pass = passField.text.toString()
            if (url.isBlank() || user.isBlank() || pass.isBlank()) {
                toast("先填地址 / 账号 / 应用密码"); return@setOnClickListener
            }
            toast("正在测试连接…")
            scope.launch {
                val r = withContext(Dispatchers.IO) { WebDavClient.test(url, user, pass) }
                r.onSuccess { toast("✅ 连接成功") }
                    .onFailure { toast("❌ 连接失败：${it.message ?: it.javaClass.simpleName}") }
            }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val url = urlField.text.toString().trim()
            val user = userField.text.toString().trim()
            val pass = passField.text.toString()
            val m1 = masterField.text.toString()
            val m2 = masterField2.text.toString()
            when {
                url.isBlank() -> toast("服务器地址要填")
                user.isBlank() -> toast("账号要填")
                pass.isBlank() -> toast("应用密码要填")
                m1.length < 8 -> toast("主密码至少 8 位")
                m1 != m2 -> toast("两次主密码不一致")
                else -> {
                    dialog.dismiss()
                    WebDavSyncStore.saveConfig(url, user)
                    WebDavSyncStore.saveServerPassword(pass.toCharArray(), m1.toCharArray())
                    // 配置时把主密码缓存下来（Keystore 设备绑定），之后备份/恢复不再每次都问
                    runCatching { WebDavSyncStore.cacheMasterPasswordForAuto(m1.toCharArray()) }
                    toast("已保存，正在测试连接…")
                    scope.launch {
                        val client = WebDavSyncStore.client(m1.toCharArray())
                        val r = withContext(Dispatchers.IO) {
                            client?.ping() ?: Result.failure(IllegalStateException("服务器密码解不开（主密码不对？）"))
                        }
                        r.onSuccess { toast("✅ 连接成功") }
                            .onFailure { toast("❌ 连接失败：${it.message ?: it.javaClass.simpleName}") }
                        rebuild()
                    }
                }
            }
        }
    }

    // ---------------- 备份 / 恢复 ----------------

    /**
     * 取主密码：优先用 Keystore 缓存的（配置时存下的那份），不再每次操作都弹框。
     * 缓存没有/解不开时才让用户输一次，输完顺手缓存。
     */
    private fun askMasterPassword(onOk: (CharArray) -> Unit) {
        if (!WebDavSyncStore.isConfigured()) { showConfigDialog(); return }
        val cached = WebDavSyncStore.cachedMasterPassword()
        if (cached != null) { onOk(cached); return }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(4))
        }
        box.addView(TextView(this).apply {
            text = "备份用它加密/解密，输入错误会解不开（主密码不存云端）。"
            textSize = 12f
            setTextColor(0xFF9090A0.toInt())
            setPadding(dp(2), dp(10), 0, 0)
        })
        val input = labeledField(box, "主密码", "至少 8 位", "", password = true)
        val dialog = AlertDialog.Builder(this)
            .setTitle("输入主密码")
            .setView(box)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("确定", null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pw = input.text.toString()
            if (pw.isBlank()) toast("主密码不能为空")
            else {
                dialog.dismiss()
                // 输一次就缓存起来，以后不再问
                runCatching { WebDavSyncStore.cacheMasterPasswordForAuto(pw.toCharArray()) }
                onOk(pw.toCharArray())
            }
        }
    }

    /** 已保存配置的连通性测试：用缓存的主密码解出服务器密码再 PROPFIND。 */
    private fun doTestConnection() {
        askMasterPassword { master ->
            toast("正在测试连接…")
            scope.launch {
                val client = WebDavSyncStore.client(master)
                val r = withContext(Dispatchers.IO) {
                    client?.ping() ?: Result.failure(IllegalStateException("服务器密码解不开（主密码不对？）"))
                }
                r.onSuccess { toast("✅ 连接成功") }
                    .onFailure { toast("❌ 连接失败：${it.message ?: it.javaClass.simpleName}") }
            }
        }
    }

    private fun doBackup() {
        askMasterPassword { master ->
            toast("开始备份…")
            scope.launch {
                val r = withContext(Dispatchers.IO) { WebDavSyncManager.backupNow(master) }
                r.onSuccess { toast("备份完成：$it") }
                    .onFailure { toast("备份失败：${it.message}"); timber.log.Timber.w(it, "webdav backup failed") }
                rebuild()
            }
        }
    }

    private fun showVersions() {
        askMasterPassword { master ->
            toast("读取版本列表…")
            scope.launch {
                val versions = withContext(Dispatchers.IO) {
                    WebDavSyncManager.listVersions(master).getOrDefault(emptyList())
                }
                if (versions.isEmpty()) { toast("云端还没有备份"); return@launch }
                val labels = versions.map { v ->
                    runCatching {
                        val d = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).parse(v)!!
                        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(d)
                    }.getOrDefault(v)
                }
                AlertDialog.Builder(this@SyncBackupActivity)
                    .setTitle("云端备份（${versions.size} 份）")
                    .setItems(labels.toTypedArray()) { _, which ->
                        val v = versions[which]
                        AlertDialog.Builder(this@SyncBackupActivity)
                            .setTitle("恢复 $v？")
                            .setMessage("将用这份备份覆盖本机的设置、词库、剪贴板等全部用户数据（恢复会重启应用生效）。")
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton("恢复") { _, _ -> doRestore(v, master) }
                            .setNeutralButton("删除这份") { _, _ ->
                                scope.launch {
                                    withContext(Dispatchers.IO) { WebDavSyncManager.deleteVersion(v, master) }
                                    toast("已删除 $v")
                                }
                            }.show()
                    }
                    .setNegativeButton("关闭", null).show()
            }
        }
    }

    private fun doRestore(version: String, master: CharArray) {
        toast("恢复中…")
        scope.launch {
            val staging = withContext(Dispatchers.IO) {
                WebDavSyncManager.downloadForRestore(version, master).getOrNull()
            }
            if (staging == null) { toast("下载/解密失败（主密码不对？）"); return@launch }
            val r = withContext(Dispatchers.IO) { staging.inputStream().use { UserDataManager.import(it) } }
            staging.delete()
            r.onSuccess { toast("恢复成功，重启应用后生效") }
                .onFailure { toast("恢复失败：${it.message}"); timber.log.Timber.w(it, "webdav restore failed") }
        }
    }

    // ---------------- 剪贴板增量 ----------------

    private fun showDeltaDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(8), dp(24), dp(8)) }
        box.addView(TextView(this).apply {
            text = "只搬运上次水位之后变化的条目（每条小包加密），不整库上传。删除也会跟着传（墓碑）。\n" +
                WebDavClipboardDelta.stateLabel()
            setPadding(0, dp(8), 0, dp(12))
        })
        val dialog = AlertDialog.Builder(this).setTitle("剪贴板增量同步")
            .setView(ScrollView(this).apply { addView(box) }).setNegativeButton("关闭", null).create()
        fun act(label: String, onClick: () -> Unit) {
            box.addView(button(label) { dialog.dismiss(); onClick() })
        }
        act("上传本机变化") {
            askMasterPassword { master ->
                scope.launch {
                    val r = withContext(Dispatchers.IO) { WebDavClipboardDelta.pushChanges(master) }
                    r.onSuccess { toast(if (it == 0) "没有新变化" else "已上传 $it 条变化") }
                        .onFailure { toast("上传失败：${it.message}") }
                    rebuild()
                }
            }
        }
        act("拉取并合并对端变化") {
            askMasterPassword { master ->
                scope.launch {
                    val r = withContext(Dispatchers.IO) { WebDavClipboardDelta.pullChanges(master) }
                    r.onSuccess { toast(if (it == 0) "没有可合并的" else "已合并 $it 条") }
                        .onFailure { toast("拉取失败：${it.message}") }
                    rebuild()
                }
            }
        }
        act("重置游标（重新对齐）") {
            WebDavClipboardDelta.resetCursors(); toast("已重置"); rebuild()
        }
        dialog.show()
    }

    // ---------------- 自动备份 / 版本数 ----------------

    private fun toggleAutoBackup() {
        if (!WebDavSyncStore.autoBackup()) {
            askMasterPassword { master ->
                WebDavSyncStore.cacheMasterPasswordForAuto(master)
                WebDavSyncStore.setAutoBackup(true)
                toast("已开启：默认 7 天自动备份一次（键盘弹出/冷启动时检查）")
                rebuild()
            }
        } else {
            WebDavSyncStore.setAutoBackup(false)
            toast("已关闭自动备份")
            rebuild()
        }
    }

    private fun pickKeepVersions() {
        val options = intArrayOf(3, 7, 15, 30)
        AlertDialog.Builder(this)
            .setTitle("保留几份备份")
            .setItems(options.map { "$it 份" }.toTypedArray()) { _, which ->
                WebDavSyncStore.setKeepVersions(options[which])
                toast("已设为保留 ${options[which]} 份")
                rebuild()
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }
}