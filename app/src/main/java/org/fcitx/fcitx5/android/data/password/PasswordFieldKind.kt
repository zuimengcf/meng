/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.data.password
import android.text.InputType
import android.view.inputmethod.EditorInfo
/**
 * 当前焦点输入框属于哪一类——决定「能不能填、填什么」。
 *
 * 【为什么必须做这个判断】输入法只知道光标所在的那一个 EditorInfo，看不到整页
 * 表单；而密码库里的条目是明文口令。如果不分类、见框就填，用户随手点一下搜索框
 * 或聊天框，密码就被提交进去了。所以只有「密码框」与「账号框」两类允许填充，
 * 其余一律不动（调用方不显示任何填充入口）。
 *
 * 【信号只来自 EditorInfo，不需要 Autofill 权限】能拿到的字段就这些：
 *
 *   inputType     —— 变体位（PASSWORD / WEB_PASSWORD / VISIBLE_PASSWORD / EMAIL…）
 *   hintText      —— 占位符（「请输入密码」「用户名/邮箱」）
 *   label         —— 宿主给的标签
 *   fieldName     —— View 的资源 id 名（`et_password`、`username`），WebView 里
 *                    常见是空的，原生 App 里命中率很高
 *   packageName   —— 当前 App 包名（交给 PasswordStore.match 打分排序，不当判定）
 *
 * 浏览器里拿不到网页域名（DOM 不在 IME 的可见范围），所以域名匹配只能靠用户在
 * 密码库里自填的站点名去和包名 / 用户名里的邮箱域名比对——见 PasswordStore.match。
 */
enum class PasswordFieldKind {
    /** 密码框：inputType 的 password 变体，或 hint/label/fieldName 标了 password */
    Password,

    /** 账号框：邮箱 / 手机 / 用户名（变体或 hint/label/fieldName 认出来的） */
    Username,
    /** 既不是密码框也不是账号框：搜索框、聊天框、数字框、多行框……一律不显示填充入口 */
    Other;
    companion object {
        fun of(info: EditorInfo?): PasswordFieldKind {
            if (info == null) return Other
            val inputType = info.inputType
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            // 三个文本来源合成一份「名字」：占位符 + 标签 + View id 名。
            // 只取 hint 时，Material 风格的输入框（hint 为空、label 写在 TextInputLayout 里）
            // 与 WebView（只有 fieldName，或者三样都空）都认不出来。
            val names = info.hintText?.toString().orEmpty() + " " +
                info.label?.toString().orEmpty() + " " +
                info.fieldName?.toString().orEmpty()
            /* ① 密码框：inputType 变体优先（宿主自己声明的，最可靠） */
            if (cls == InputType.TYPE_CLASS_TEXT && (
                    variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                        variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                    )
            ) return Password
            if (cls == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            ) return Password
            /* ② 名字里带 password（含 pwd / passcode / 密码 / 口令）。数字类的名字
             * （验证码框、支付密码键盘那种）不算——数字框是数字框。 */
            if (cls != InputType.TYPE_CLASS_NUMBER && hasAny(names, PASSWORD_WORDS)) return Password
            /* ③ 账号框：文本类或电话类，变体是「邮箱 / 人名」，或名字里带账号词 */
            if (cls == InputType.TYPE_CLASS_TEXT || cls == InputType.TYPE_CLASS_PHONE) {
                if (variation == InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS ||
                    variation == InputType.TYPE_TEXT_VARIATION_PERSON_NAME
                ) return Username
                if (hasAny(names, USERNAME_WORDS)) return Username
            }
            return Other
        }
        private fun hasAny(s: String, words: List<String>): Boolean {
            if (s.isEmpty()) return false
            val low = s.lowercase()
            return words.any { low.contains(it) }
        }
        private val PASSWORD_WORDS = listOf(
            "密码", "密碼", "口令", "password", "passwd", "pwd", "passcode"
        )
        private val USERNAME_WORDS = listOf(
            "账号", "帐号", "帐户", "账户", "用户名", "邮箱", "邮址", "手机号", "手机号码",
            "登录名", "昵称", "电邮", "user", "account", "email", "e-mail",
            "phone", "mobile", "login", "uid", "nickname"
        )
    }
}