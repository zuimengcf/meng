/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.autofill

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordStore
import java.util.UUID

/**
 * 密码库管理页（纯代码 UI，不依赖布局 XML）。
 *
 * 【为什么用代码而不是 XML】这个页面的元素很固定（列表 + 搜索 + 编辑对话框），
 * 写 XML 再用 ViewBinding 反而多一倍维护成本；插件/剪贴板那些页是复杂布局才用 XML。
 *
 * 【解锁门】从设置入口、自动填充「打开密码库」进来的第一屏都是锁：
 *   - 设备设置了锁屏凭据（KeyguardManager.isDeviceSecure）→ 先过系统
 *     createConfirmDeviceCredentialIntent 验证，通过才显示条目；
 *   - 设备没设锁屏 → 没有可验证的东西，降级直进并提示（库本体仍是
 *     AndroidKeyStore AES/GCM 加密落盘，见 PasswordStore）；
 *   - 解锁一次 5 分钟内再进不重复弹（unlockedUntilElapsed），避免管理几个
 *     条目就要验证 N 次把人逼疯。
 * 注意服务端（MengAutofillService）的填充解密不经这道门：填充发生在用户
 * 点击填充建议之后，设备此时必然处于解锁状态，再设 UI 门只会坏体验。
 */
class PasswordVaultActivity : Activity() {

    companion object {
        /**
         * 【解锁预算】unlock 一次后 5 分钟内再进不再弹凭据。
         * 用 elapsedRealtime 而不是墙钟：改系统时间不该顺带延长解锁状态。
         */
        @Volatile
        private var unlockedUntilElapsed = 0L
        private const val UNLOCK_BUDGET_MS = 5 * 60_000L
        private const val RC_CONFIRM_CREDENTIAL = 4001

        fun isUnlocked(): Boolean = SystemClock.elapsedRealtime() < unlockedUntilElapsed

        private fun markUnlocked() {
            unlockedUntilElapsed = SystemClock.elapsedRealtime() + UNLOCK_BUDGET_MS
        }
    }

    private enum class Mode { Lock, Vault }

    private var mode = Mode.Lock
    /** 用户点过「显示」的条目 id；重新拉列表时保持显示状态 */
    private val shownPasswords = mutableSetOf<String>()
    private var filterQuery = ""

    private lateinit var listBox: LinearLayout
    private lateinit var countView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.gravity = Gravity.TOP
        if (deviceHasSecureLock() && !isUnlocked()) {
            showLockScreen()
        } else {
            if (!deviceHasSecureLock()) {
                Toast.makeText(this, "设备未设置锁屏，密码库未启用解锁验证", Toast.LENGTH_LONG).show()
            }
            markUnlocked()
            enterVault()
        }
    }

    private fun deviceHasSecureLock(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val kgm = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return false
        return kgm.isDeviceSecure
    }

    // ==================== 解锁门 ====================

    private fun showLockScreen() {
        mode = Mode.Lock
        val pad = (24 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad * 2, pad, pad * 2, pad)
        }
        root.addView(TextView(this).apply {
            text = "🔒"
            textSize = 44f
            gravity = Gravity.CENTER
        })
        root.addView(TextView(this).apply {
            text = "密码库已锁定"
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad / 4)
        })
        root.addView(TextView(this).apply {
            text = "验证设备锁屏凭据后才能查看与编辑密码"
            textSize = 13f
            alpha = 0.7f
            gravity = Gravity.CENTER
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, 0)
        }
        btnRow.addView(Button(this).apply {
            text = "解锁"
            setOnClickListener { launchConfirmCredential() }
        })
        btnRow.addView(Button(this).apply {
            text = "取消"
            setOnClickListener { finish() }
        })
        root.addView(btnRow)
        setContentView(root)
    }

    private fun launchConfirmCredential() {
        val kgm = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val intent = kgm?.createConfirmDeviceCredentialIntent("密码库", "验证锁屏凭据以继续")
        if (intent == null) {
            // 拿不到系统凭据界面（罕见）：降级直进。库本体仍是 AndroidKeyStore 加密。
            markUnlocked()
            enterVault()
            return
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, RC_CONFIRM_CREDENTIAL)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != RC_CONFIRM_CREDENTIAL) return
        if (resultCode == RESULT_OK) {
            markUnlocked()
            enterVault()
        } else {
            Toast.makeText(this, "未通过验证", Toast.LENGTH_SHORT).show()
        }
    }

    // ==================== 管理页 ====================

    private fun enterVault() {
        mode = Mode.Vault
        setContentView(buildVaultView())
        refreshList()
    }

    private fun buildVaultView(): View {
        val pad = (32 * resources.displayMetrics.density).toInt()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, pad / 4)
        }
        header.addView(TextView(this).apply {
            text = "密码库"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
        })
        countView = TextView(this).apply {
            textSize = 12f
            alpha = 0.6f
            setPadding(pad / 2, 0, 0, 0)
        }
        header.addView(countView)

        val searchInput = EditText(this).apply {
            hint = "搜索站点 / 用户名"
            setSingleLine()
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(s: android.text.Editable?) {
                    filterQuery = s?.toString() ?: ""
                    refreshList()
                }

                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            })
        }

        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val scroll = ScrollView(this).apply {
            addView(
                listBox,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        val addBtn = Button(this).apply {
            text = "＋ 添加条目"
            setOnClickListener { showEditDialog(null) }
        }

        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(this@PasswordVaultActivity).apply {
                text = "系统自动填充（设置 → 自动填充服务 → 梦输入法）与键盘工具栏的锁按钮（密码快速填充）共用这份密码库。锁按钮只把内容填进输入框，不显示密码明文。"
                textSize = 12f
                alpha = 0.7f
            })
            addView(header)
            addView(searchInput)
            addView(
                scroll,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                ).apply { setMargins(0, pad / 2, 0, pad / 2) }
            )
            addView(addBtn)
        }
    }

    private fun refreshList() {
        if (mode != Mode.Vault) return
        listBox.removeAllViews()
        val all = PasswordStore.list()
        val q = filterQuery.trim().lowercase()
        val entries = all
            .filter {
                q.isEmpty() || it.site.lowercase().contains(q) ||
                    it.username.lowercase().contains(q) || it.note.lowercase().contains(q)
            }
            .sortedBy { it.site.lowercase() }
        countView.text = "共 ${all.size} 条"
        if (entries.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = if (q.isEmpty()) "（还没有条目，点下方按钮添加）" else "（没有匹配的条目）"
                alpha = 0.6f
                setPadding(0, (16 * resources.displayMetrics.density).toInt(), 0, 0)
            })
            return
        }
        for (e in entries) {
            listBox.addView(entryCard(e))
        }
    }

    private fun entryCard(e: PasswordEntry): View {
        val gap = (16 * resources.displayMetrics.density).toInt()
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                (20 * resources.displayMetrics.density).toInt(), (16 * resources.displayMetrics.density).toInt(),
                (20 * resources.displayMetrics.density).toInt(), (12 * resources.displayMetrics.density).toInt()
            )
            background = GradientDrawable().apply {
                cornerRadius = 28f
                setColor(0x1F808080)
            }
        }
        card.addView(TextView(this).apply {
            text = e.site
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })
        if (e.username.isNotEmpty()) {
            // 点击复制用户名
            card.addView(TextView(this).apply {
                text = e.username
                textSize = 13f
                alpha = 0.75f
                setOnClickListener { copyToClipboard("用户名", e.username) }
            })
        }
        val passShown = e.id in shownPasswords
        card.addView(TextView(this).apply {
            text = if (passShown) {
                e.password.ifEmpty { "（无密码）" }
            } else {
                "•".repeat(e.password.length.coerceAtLeast(4))
            }
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setPadding(0, gap / 4, 0, 0)
            // 点击复制密码（不显示内容，打码状态也一样）
            setOnClickListener { copyToClipboard("密码", e.password) }
        })
        if (e.note.isNotEmpty()) {
            card.addView(TextView(this).apply {
                text = e.note
                textSize = 12f
                alpha = 0.6f
                setPadding(0, gap / 4, 0, 0)
            })
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(actionText(if (passShown) "隐藏" else "显示") {
            if (passShown) shownPasswords.remove(e.id) else shownPasswords.add(e.id)
            refreshList()
        })
        actions.addView(actionText("复制密码") { copyToClipboard("密码", e.password) })
        actions.addView(actionText("编辑") { showEditDialog(e) })
        actions.addView(actionText("删除") { confirmDelete(e) })
        card.addView(actions)

        return card
    }

    private fun actionText(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 13f
        setPadding(24, 12, 24, 12)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isEmpty()) {
            Toast.makeText(this, "内容为空", Toast.LENGTH_SHORT).show()
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, "已复制$label", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(e: PasswordEntry) {
        AlertDialog.Builder(this)
            .setTitle("删除条目")
            .setMessage("确定删除「${e.site}」的这条记录吗？")
            .setPositiveButton("删除") { _, _ ->
                PasswordStore.remove(e.id)
                shownPasswords.remove(e.id)
                refreshList()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showEditDialog(existing: PasswordEntry?) {
        val pad = (48 * resources.displayMetrics.density).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val site = EditText(this).apply {
            hint = "站点 / 应用名（如 taobao 或 com.taobao.taobao）"
            setText(existing?.site ?: "")
        }
        val user = EditText(this).apply {
            hint = "用户名 / 邮箱 / 手机号"
            setText(existing?.username ?: "")
        }
        val pass = EditText(this).apply {
            hint = "密码"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(existing?.password ?: "")
        }
        val note = EditText(this).apply {
            hint = "备注（可选）"
            setText(existing?.note ?: "")
        }
        val showPass = CheckBox(this).apply {
            text = "显示密码"
            setOnCheckedChangeListener { _, checked ->
                pass.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
            }
        }
        box.addView(site)
        box.addView(user)
        box.addView(pass)
        box.addView(showPass)
        box.addView(note)

        AlertDialog.Builder(this)
            .setTitle(if (existing == null) "添加条目" else "编辑条目")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val s = site.text.toString().trim()
                if (s.isEmpty()) {
                    Toast.makeText(this, "站点不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val base = existing ?: PasswordEntry(id = UUID.randomUUID().toString())
                val entry = base.copy(
                    site = s,
                    username = user.text.toString().trim(),
                    password = pass.text.toString(),
                    note = note.text.toString().trim()
                )
                if (existing == null) PasswordStore.add(entry) else PasswordStore.update(entry)
                refreshList()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}