/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.autofill

import android.app.PendingIntent
import android.app.assist.AssistStructure
import android.app.assist.AssistStructure.ViewNode
import android.content.Intent
import android.os.Build
import android.os.CancellationSignal
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.data.password.PasswordEntry
import org.fcitx.fcitx5.android.data.password.PasswordStore

/**
 * 梦输入法的系统自动填充服务（Android 官方 AutofillService 实现）。
 *
 * 【它为什么存在】输入法（IME）只能拿到 [android.view.inputmethod.EditorInfo]：
 * 知道是不是密码框、是哪个 App，但**拿不到网页域名、也拿不到 autofillHints**。
 * 那些东西只在 [AssistStructure] 里、只发给 AutofillService。
 * 所以「网站 → 密码」的自动匹配只能走这里，输入法面板只能做兑底。
 *
 * 【用户怎么开】设置 → 密码与自动填充 → 自动填充服务 → 选「梦输入法」。
 */
class MengAutofillService : AutofillService() {

    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback
    ) {
        val structure = request.fillContexts.lastOrNull()?.structure
        if (structure == null) {
            callback.onSuccess(null)
            return
        }

        val info = collectFields(structure)
        val usernameId = info.usernameId
        val passwordId = info.passwordId

        // 既没有用户名也没有密码框的请求，不掺和。
        if (usernameId == null && passwordId == null) {
            callback.onSuccess(null)
            return
        }

        val entries = matchEntries(info.webDomain, info.packageName)
        if (entries.isEmpty()) {
            // 没有匹配条目：给一个能打开管理页的空响应，别让用户以为服务没工作。
            val ids = listOfNotNull(usernameId, passwordId).toTypedArray()
            callback.onSuccess(buildOpenVaultResponse(ids))
            return
        }

        val response = FillResponse.Builder()
        for (entry in entries.take(MAX_SUGGESTIONS)) {
            runCatching { response.addDataset(buildDataset(entry, usernameId, passwordId)) }
        }
        response.setFooter(buildFooter())
        callback.onSuccess(response.build())
    }

    override fun onSaveRequest(request: SaveRequest, callback: SaveCallback) {
        // 本版不做自动「保存密码」：让用户自己去密码库添加（避免错存 / 误覆盖）。
        callback.onSuccess()
    }

    // ---- AssistStructure 遍历 ----

    private class FieldInfo {
        var webDomain: String? = null
        var packageName: String? = null
        var usernameId: AutofillId? = null
        var passwordId: AutofillId? = null
    }

    private fun collectFields(structure: AssistStructure): FieldInfo {
        val info = FieldInfo()
        info.packageName = structure.activityComponent?.packageName
        for (i in 0 until structure.windowNodeCount) {
            walk(structure.getWindowNodeAt(i).rootViewNode, info)
        }
        return info
    }

    private fun walk(node: ViewNode, info: FieldInfo) {
        val id = node.autofillId
        if (id != null) {
            // 【官方约定】网页域名挂在带 autofillHints 的节点上（ViewNode.webDomain，API 26+）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val domain = node.webDomain
                if (!domain.isNullOrBlank()) info.webDomain = domain
            }

            // hints 优先（官方推荐做法）；hints 里最可靠的是 password / username / email
            val hints = node.autofillHints
            if (hints != null) {
                for (h in hints) {
                    when (h) {
                        View.AUTOFILL_HINT_USERNAME,
                        View.AUTOFILL_HINT_EMAIL_ADDRESS,
                        View.AUTOFILL_HINT_PHONE -> if (info.usernameId == null) info.usernameId = id
                        View.AUTOFILL_HINT_PASSWORD -> if (info.passwordId == null) info.passwordId = id
                    }
                }
            }
            // 没标 hints 的兑底：按 inputType 认密码框（与输入法同一套规则）
            if (info.passwordId == null && isPasswordInput(node.inputType)) {
                info.passwordId = id
            }
        }
        for (i in 0 until node.childCount) {
            walk(node.getChildAt(i), info)
        }
    }

    private fun isPasswordInput(inputType: Int): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
    }

    // ---- 匹配 ----

    private fun matchEntries(webDomain: String?, packageName: String?): List<PasswordEntry> =
        // v3.x：打分式匹配在 PasswordStore.match 里（域名/包名/邮箱域名三路，
        // 未命中时回落到整库按站名序）——输入法内部填充走的是同一份
        PasswordStore.match(webDomain, packageName)

    // ---- Dataset ----

    /** 一个候选：把用户名 / 密码分别绑到对应字段上。 */
    private fun buildDataset(
        entry: PasswordEntry,
        usernameId: AutofillId?,
        passwordId: AutofillId?
    ): Dataset {
        val presentation = RemoteViews(packageName, R.layout.autofill_dataset)
        presentation.setTextViewText(R.id.autofill_site, entry.site.ifBlank { entry.username })
        presentation.setTextViewText(R.id.autofill_user, entry.username.ifBlank { entry.site })

        val builder = Dataset.Builder(presentation)
        // 【关键】值必须绑在真实字段的 AutofillId 上，不能自己造 id
        if (usernameId != null) {
            builder.setValue(usernameId, AutofillValue.forText(entry.username), presentation)
        }
        if (passwordId != null) {
            builder.setValue(passwordId, AutofillValue.forText(entry.password), presentation)
        }
        return builder.build()
    }

    private fun buildOpenVaultResponse(ids: Array<AutofillId>): FillResponse {
        val intent = Intent(this, PasswordVaultActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val presentation = RemoteViews(packageName, R.layout.autofill_dataset).apply {
            setTextViewText(R.id.autofill_site, getString(R.string.autofill_open_vault))
            setTextViewText(R.id.autofill_user, getString(R.string.autofill_open_vault_hint))
        }
        return FillResponse.Builder()
            .setAuthentication(ids, pending.intentSender, presentation)
            .build()
    }

    private fun buildFooter(): RemoteViews {
        val rv = RemoteViews(packageName, R.layout.autofill_footer)
        rv.setTextViewText(R.id.autofill_footer_text, getString(R.string.autofill_footer))
        return rv
    }

    companion object {
        private const val MAX_SUGGESTIONS = 5
    }
}
