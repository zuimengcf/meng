/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.input.password

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordFieldKind
import org.fcitx.fcitx5.android.data.password.PasswordStore
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.input.keyboard.KeyboardWindow
import org.fcitx.fcitx5.android.input.wm.InputWindow
import org.fcitx.fcitx5.android.input.wm.InputWindowManager
import org.mechdancer.dependency.manager.must

/**
 * 【内部快速填充】密码库 → 当前输入框，不依赖系统 AutofillService。
 *
 * 【为什么还要这一套】系统自动填充只有「App 主动登记了 autofillId、标了
 * autofillHints / 网页域名」才工作。国内 App 大量是 WebView / 自绘输入框，
 * 既不标 hint 也不登记，系统面板根本不弹——密码库装满了也用不上。
 * 输入法自己在键盘上，知道当前焦点的 inputType 是不是密码框、属于哪个包名，
 * 所以能补上这一块：工具栏锁按钮 → 本窗口 → 一句「点哪个填哪个」。
 *
 * 【三种填法】
 *   - 当前是密码框 → 直接填该条目的密码，并退回键盘（密码框里不需要看内容）；
 *   - 当前不是密码框（典型：登录页的用户名框）→ 填用户名；
 *   - 每条右侧还有一个「账号」小按钮：先填用户名再填密码（同一个 App 里连填）。
 *
 * 【为什么不自动判断账号框+密码框两个字段】输入法只拿到**当前焦点**这一个
 * EditorInfo，拿不到整棵 View 树（那是 AutofillService 才有的 AssistStructure）。
 * 所以只能「填当前框」——这也正是「你可以点两次」的理由。
 */
class PasswordFillWindow(
    /**
     * 强制显示：来自隐藏命令 `.key`（见 FcitxInputMethodService.consumeHiddenKeyCommand）。
     *
     * 默认 false：Other 框里整个窗口是空壳（见 buildRoot 里那道判断）。
     * 但 `.key` 的用途恰恰是「这个框我认不出来，可它八成就是登录框」——
     * 用户自己下的命令，替他拦掉等于把唯一的后路也堵死，所以此时照常列条目。
     */
    private val forceShow: Boolean = false,
) : InputWindow.ExtendedInputWindow<PasswordFillWindow>(),
    InputBroadcastReceiver {

    private val service: FcitxInputMethodService by manager.inputMethodService()
    private val windowManager: InputWindowManager by manager.must()
    private val theme by manager.theme()

    /** 当前焦点框的分类——决定「允不允许填、填什么」。 */
    private fun fieldKind(): PasswordFieldKind {
        val info = runCatching { service.currentInputEditorInfo }.getOrNull()
        return PasswordFieldKind.of(info)
    }

    private fun dp(v: Int): Int = (v * context.resources.displayMetrics.density + 0.5f).toInt()

    private val listBox by lazy {
        LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    }

    private var matched: List<PasswordEntry> = emptyList()

    /** 候选列表：按当前 App 包名打分排序（与系统自动填充同一套 match） */
    private fun loadEntries() {
        val pkg = runCatching { service.currentInputEditorInfo.packageName?.toString() }.getOrNull()
        // 同一个登录表单里刚在账号框填过哪条，就把那条顶到最前（见 PasswordFormMemory）
        matched = org.fcitx.fcitx5.android.data.password.PasswordFormMemory.prefer(
            pkg, PasswordStore.match(null, pkg)
        )
    }

    /**
     * 点一行：按当前框类型决定填什么。
     *
     * 【Other 直接不响应】搜索框、聊天框、数字框这些地方，本窗口本来就不会被
     * 打开（入口不显示，见 KawaiiBarComponent）；这里只是兜底：真到了这一步
     * 也什么都不做——不 toast、不留痕。
     */
    private fun onRowClick(e: PasswordEntry) {
        when (fieldKind()) {
            PasswordFieldKind.Password -> fill(e, WHAT_PASSWORD)
            PasswordFieldKind.Username -> fill(e, WHAT_USERNAME)
            /* forceShow（.key 强制打开）：用户明确要填，Other 框按密码填。 */
            PasswordFieldKind.Other -> if (forceShow) fill(e, WHAT_PASSWORD)
        }
    }

    /** 「填密码」小按钮：Other 直接不响应（同上，兜底）。 */
    private fun onPassClick(e: PasswordEntry) {
        if (fieldKind() == PasswordFieldKind.Other && !forceShow) return
        fill(e, WHAT_PASSWORD)
    }

    /** 点了一条：填字段，然后回键盘。 */
    private fun fill(entry: PasswordEntry, what: Int) {
        val ic = service.currentInputConnection
        if (ic == null) {
            windowManager.attachWindow(KeyboardWindow)
            return
        }
        val text = when (what) {
            WHAT_PASSWORD -> entry.password
            WHAT_USERNAME -> entry.username
            WHAT_BOTH -> buildString {
                if (entry.username.isNotEmpty()) append(entry.username)
                if (entry.password.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(entry.password)
                }
            }
            else -> entry.password
        }
        if (text.isEmpty()) {
            windowManager.attachWindow(KeyboardWindow)
            return
        }
        // 【记住这一条】在账号框填了哪条，下一次点密码框时把它顶到最前。
        // 只认「账号框」——密码框里填完就等于表单结束了。
        if (fieldKind() == PasswordFieldKind.Username || (forceShow && fieldKind() != PasswordFieldKind.Password)) {
            runCatching {
                val pkg = service.currentInputEditorInfo.packageName?.toString()
                org.fcitx.fcitx5.android.data.password.PasswordFormMemory.remember(pkg, entry.id)
            }
        }
        // 用 commitText 直填（不走统计、不进学习：密码不是单词）
        service.commitPaste(text)
        android.widget.Toast.makeText(
            context, context.getString(R.string.password_quick_fill_done), android.widget.Toast.LENGTH_SHORT
        ).show()
        windowManager.attachWindow(KeyboardWindow)
    }

    private fun entryRow(e: PasswordEntry): View {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(theme.clipboardEntryColor)
            }
            setOnClickListener { onRowClick(e) }
        }
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        info.addView(TextView(context).apply {
            text = e.site.ifBlank { e.username }
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme.keyTextColor)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (e.username.isNotEmpty()) {
            info.addView(TextView(context).apply {
                text = e.username
                textSize = 12f
                setTextColor(theme.keyTextColor)
                alpha = 0.65f
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        /* 「填密码」小按钮：默认点击按当前框类型走（密码框→密码，账号框→用户名），
         * 这个按钮则无条件填密码——用户在账号框里也能直接点它填密码（比如
         * 很多 App 用户名和密码在同一个页面、焦点停在用户名框时）。 */
        row.addView(TextView(context).apply {
            text = context.getString(R.string.password_quick_fill_fill_pass)
            textSize = 12f
            setTextColor(theme.genericActiveForegroundColor)
            setBackgroundColor(theme.genericActiveBackgroundColor)
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setOnClickListener { onPassClick(e) }
        })
        return row
    }

    private fun buildRoot(): View {
        // 【Other 什么都不显示】不是密码框/账号框时，窗口里不列任何条目、
        // 也不写「不能填」这种字——入口本来就不出现在这些框里（见
        // KawaiiBarComponent 的 passwordButton / passwordSuggestionEntry），
        // 这里只是兜底一个空壳。
        if (fieldKind() == PasswordFieldKind.Other && !forceShow) {
            return View(context)
        }
        loadEntries()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(theme.keyboardColor)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val header = TextView(context).apply {
            val kind = fieldKind()
            text = context.getString(R.string.password_quick_fill_title) + when (kind) {
                PasswordFieldKind.Password -> ""
                PasswordFieldKind.Username -> "（当前是账号框）"
                PasswordFieldKind.Other -> ""
            }
            textSize = 12f
            setTextColor(theme.keyTextColor)
            alpha = 0.8f
            setPadding(dp(4), 0, dp(4), dp(6))
        }
        root.addView(header)
        val scroll = ScrollView(context).apply {
            addView(listBox, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        // 列表重建：每次都拿最新的库（用户在别处刚加完条目就点进来）
        listBox.removeAllViews()
        if (matched.isEmpty()) {
            listBox.addView(TextView(context).apply {
                text = context.getString(R.string.password_quick_fill_empty)
                textSize = 13f
                setTextColor(theme.keyTextColor)
                alpha = 0.7f
                setPadding(dp(8), dp(16), dp(8), dp(8))
            })
        } else {
            matched.take(MAX_ROWS).forEach { e ->
                listBox.addView(entryRow(e), LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) })
            }
        }
        return root
    }

    override val showTitle: Boolean
        get() = true

    override val title: String by lazy {
        context.getString(R.string.password_quick_fill)
    }

    override fun onCreateView(): View = buildRoot()

    override fun onAttached() {
        // 进窗时刷新一次（当前 App 的匹配结果）
        loadEntries()
    }

    override fun onDetached() {}

    companion object {
        private const val WHAT_PASSWORD = 1
        private const val WHAT_USERNAME = 2
        private const val WHAT_BOTH = 3
        private const val MAX_ROWS = 12
    }
}