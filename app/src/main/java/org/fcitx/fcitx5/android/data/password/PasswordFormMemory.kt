/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.password

/**
 * 「同一个登录表单」的最小记忆：输入法只拿得到当前焦点的 EditorInfo，
 * 拿不到整棵 View 树（那是 AutofillService 的 AssistStructure）。
 *
 * 但两次焦点切换在时间上是连着的：用户先点账号框 → 再点密码框，
 * 中间的包名、时间戳、他刚填了哪个条目，都是 IME 自己看得见的。
 * 把「刚才在哪个 App 的账号框里填了哪条」记下来，密码框聚焦时
 * 就能把那条顶到第一位 —— 相当于把两个框当成同一个表单。
 *
 * 只在内存里（不落盘、不进备份）：它只是「这次登录的提示」，
 * 不是需要长期保存的数据；进程被系统杀掉时一起丢掉，没有副作用。
 */
object PasswordFormMemory {
    /** 记住的条目只在这个时间窗口内有效：超过 5 分钟就算另一回事了 */
    private const val WINDOW_MS = 5 * 60 * 1000L
    private var pkg: String = ""
    private var entryId: String = ""
    private var at: Long = 0L

    /** 用户在账号框里填了某条（或从某条里取了用户名）——记下它 */
    fun remember(packageName: String?, entryId: String) {
        pkg = packageName.orEmpty()
        this.entryId = entryId
        at = System.currentTimeMillis()
    }

    /** 同包名、时间够近 → 返回那条条目 id；否则 null */
    fun entryFor(packageName: String?): String? {
        if (entryId.isEmpty()) return null
        if (System.currentTimeMillis() - at > WINDOW_MS) return null
        val now = packageName.orEmpty()
        return if (now == pkg) entryId else null
    }

    /** 把记着的那条挪到列表最前（没记着 / 不在列表里就原样返回） */
    fun prefer(packageName: String?, list: List<PasswordEntry>): List<PasswordEntry> {
        val id = entryFor(packageName) ?: return list
        val hit = list.firstOrNull { it.id == id } ?: return list
        if (list.first() === hit) return list
        return listOf(hit) + list.filter { it !== hit }
    }
}
