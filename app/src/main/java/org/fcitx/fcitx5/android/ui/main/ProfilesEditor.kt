/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginSetting
import org.fcitx.fcitx5.android.plugin.PluginSettingField
import org.json.JSONArray
import org.json.JSONObject

/**
 * 多条目配置编辑器（对应 manifest 里 type 为 profiles 的设置项）。
 *
 * 要解决的问题：插件需要存「多套配置」——比如 AI 助手有主力/备胎几套提供商，
 * 每套含 名称/提供商/地址/密钥/模型。宿主原本只有扁平的 键→字符串，
 * 于是插件只能把整个结构序列化成 JSON 文本让用户手写：
 * 用户得知道字段名、得手动补引号逗号、写错一个括号整份配置就失效。
 * 那是把存储格式暴露给用户，不是界面。
 *
 * 现在的做法：插件在 manifest 里声明这个设置项有哪些字段（fields），
 * 宿主据此生成原生界面：
 *  - 列表页：每项一行（名称 + 关键信息），点按编辑；
 *  - 底栏：新建、清空全部；
 *  - 编辑页：按字段类型（text/secret/select/multiline）逐项弹窗填写，
 *    另可设为主力、删除本条。
 * 用户全程看不到 JSON，序列化与容错全由宿主负责。
 *
 * 存储格式保持兼容：写的仍是 {"active":"0","items":[{...}]} 这种字符串，
 * 所以插件侧的解析代码一行都不用改；旧的 slots 键名在读取时被接受，
 * 首次保存后统一为 items。
 */

/** 配置集合：当前激活序号 + 条目列表（每项是「字段键→值」的有序 Map） */
private class ProfileStore(
    val active: Int,
    val items: List<LinkedHashMap<String, String>>,
)

/** 把存储里的字符串读成结构；坏数据一律当作空集合，绝不让界面崩掉 */
private fun readProfiles(raw: String?, fields: List<PluginSettingField>): ProfileStore {
    val keys = fields.map { it.key }
    val items = mutableListOf<LinkedHashMap<String, String>>()
    var active = 0
    if (raw.isNullOrBlank()) return ProfileStore(0, items)
    runCatching {
        val o = JSONObject(raw)
        // 兼容两种键名：新的 items、旧的 slots（AI 助手 1.1.x 用 slots）
        val arr: JSONArray = o.optJSONArray("items") ?: o.optJSONArray("slots") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val row = LinkedHashMap<String, String>()
            // 只取声明过的字段：多余字段丢弃、缺失字段补空，
            // 免得插件改了字段构成后旧数据把界面搞乱
            keys.forEach { k -> row[k] = e.optString(k, "") }
            items.add(row)
        }
        active = o.optString("active", "0").toIntOrNull() ?: 0
    }
    if (active < 0 || active >= items.size) active = 0
    return ProfileStore(active, items)
}

/** 序列化回字符串（写库）。空列表存空串，与「未配置」同义。 */
private fun writeProfiles(store: ProfileStore): String {
    if (store.items.isEmpty()) return ""
    val o = JSONObject()
    o.put("active", store.active.toString())
    val arr = JSONArray()
    store.items.forEach { row ->
        val e = JSONObject()
        row.forEach { (k, v) -> e.put(k, v) }
        arr.put(e)
    }
    o.put("items", arr)
    return o.toString()
}

/** 一条配置在列表里显示的两行摘要：名称 + 两三个能区分身份的值 */
private fun profileSummaryOf(row: LinkedHashMap<String, String>, fields: List<PluginSettingField>): String {
    val main = row[fields.firstOrNull()?.key ?: ""]?.takeIf { it.isNotBlank() } ?: "(未命名)"
    val extras = fields.drop(1)
        .mapNotNull { f ->
            val v = row[f.key].orEmpty()
            when {
                v.isBlank() -> null
                f.type == "secret" -> "…" + v.takeLast(4)   // 密钥只露末四位
                v.length > 18 -> v.take(18) + "…"
                else -> v
            }
        }
        .take(2)
    return if (extras.isEmpty()) main else main + "\n" + extras.joinToString(" · ")
}

/** 「字段名：值」一行文本（密钥遮罩、空值明示、单选显标签） */
private fun profileFieldLine(context: Context, f: PluginSettingField, value: String): String {
    val shown = when {
        f.type == "secret" ->
            if (value.isBlank()) context.getString(R.string.plugin_profiles_unset)
            else "已填（…${value.takeLast(4)}）"
        value.isBlank() -> context.getString(R.string.plugin_profiles_unset)
        f.type == "select" -> f.options.firstOrNull { it.substringBefore('|') == value }
            ?.substringAfter('|', missingDelimiterValue = value) ?: value
        else -> value
    }
    return f.label + "：" + shown
}

/** 单个字段的输入：按类型给单行/密文/多行/单选 */
private fun profileInputField(
    context: Context,
    f: PluginSettingField,
    current: String,
    onDone: (String) -> Unit,
) {
    if (f.type == "select" && f.options.isNotEmpty()) {
        val labels = f.options.map { it.substringAfter('|', missingDelimiterValue = it) }.toTypedArray()
        val cur = f.options.indexOfFirst { it.substringBefore('|') == current }.let { if (it < 0) 0 else it }
        AlertDialog.Builder(context)
            .setTitle(f.label)
            .setSingleChoiceItems(labels, cur) { d, which ->
                onDone(f.options[which].substringBefore('|'))
                d.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        return
    }
    val input = EditText(context).apply {
        setText(current)
        if (f.type == "secret") {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            hint = context.getString(R.string.plugin_profiles_secret_hint)
        }
        if (f.type == "multiline") {
            setSingleLine(false)
            minLines = 4
            gravity = Gravity.TOP
        }
    }
    val body: View = if (f.type == "multiline") ScrollView(context).apply { addView(input) } else input
    AlertDialog.Builder(context)
        .setTitle(f.label)
        .setView(body)
        .setPositiveButton(android.R.string.ok) { _, _ -> onDone(input.text.toString().trim()) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}

/**
 * 编辑器主体。做成类而不是一串局部函数，是因为「列表 ↔ 编辑」会来回跳，
 * 局部函数互相前向引用在 Kotlin 里编译不过。
 */
private class ProfilesDialog(
    private val context: Context,
    private val manifest: PluginManifest,
    private val setting: PluginSetting,
    private val fields: List<PluginSettingField>,
    private val onChange: () -> Unit,
) {
    private var store = readProfiles(
        PluginHost.settingOf(manifest.id, setting.key, setting.defaultValue),
        fields,
    )

    private fun persist() {
        PluginHost.setSetting(manifest.id, setting.key, writeProfiles(store))
        onChange()
    }

    fun showList() {
        val labels = store.items.mapIndexed { i, row ->
            (if (i == store.active) "● " else "○ ") + profileSummaryOf(row, fields)
        }.toTypedArray()

        val builder = AlertDialog.Builder(context).setTitle(setting.label)
        if (labels.isEmpty()) {
            builder.setMessage(R.string.plugin_profiles_empty_hint)
        } else {
            builder.setItems(labels) { _, which -> showEdit(which) }
        }
        builder.setPositiveButton(R.string.plugin_profiles_new) { _, _ -> createNew() }
        builder.setNeutralButton(R.string.plugin_profiles_clear) { dialog, _ ->
            // 清空要二次确认：一次误触抹掉几套密钥，重新填很麻烦
            AlertDialog.Builder(context)
                .setTitle(R.string.plugin_profiles_clear)
                .setMessage(R.string.plugin_profiles_clear_confirm)
                .setPositiveButton(android.R.string.ok) { _, _ ->
                    store = ProfileStore(0, emptyList())
                    persist()
                    showList()
                }
                .setNegativeButton(android.R.string.cancel) { _, _ -> showList() }
                .show()
            dialog.dismiss()
        }
        builder.setNegativeButton(android.R.string.cancel, null)
        builder.show()
    }

    /** 新建：字段默认值起一条，名称自动编号，免得用户被迫先想名字 */
    private fun createNew() {
        val row = LinkedHashMap<String, String>()
        fields.forEach { row[it.key] = it.defaultValue }
        val nameKey = fields.first().key
        if (row[nameKey].isNullOrBlank()) {
            row[nameKey] = context.getString(R.string.plugin_profiles_default_name, store.items.size + 1)
        }
        val list = store.items.toMutableList()
        list.add(row)
        store = ProfileStore(store.active, list)
        persist()
        showEdit(list.size - 1)
    }

    fun showEdit(index: Int) {
        if (index < 0 || index >= store.items.size) return
        val row = LinkedHashMap(store.items[index])
        val builder = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.plugin_profiles_edit_title, index + 1))
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        fields.forEach { f ->
            val tv = TextView(context).apply {
                textSize = 15f
                setPadding(0, 20, 0, 20)
                isClickable = true
                text = profileFieldLine(context, f, row[f.key].orEmpty())
                setOnClickListener {
                    profileInputField(context, f, row[f.key].orEmpty()) { v ->
                        row[f.key] = v
                        // 就地刷新这一行，不重建弹窗（重建会丢焦点和滚动位置）
                        text = profileFieldLine(context, f, v)
                    }
                }
            }
            box.addView(tv)
        }
        // 删除：至少留一条，否则用户会掉进「什么都没有」的空状态却不知道发生了什么
        box.addView(TextView(context).apply {
            text = context.getString(R.string.plugin_profiles_delete)
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 28, 0, 20)
            isClickable = true
            setTextColor(0xFFD32F2F.toInt())
            setOnClickListener { confirmDelete(index, row) }
        })
        builder.setView(ScrollView(context).apply { addView(box) })
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            val list = store.items.toMutableList()
            list[index] = row
            store = ProfileStore(store.active, list)
            persist()
            showList()
        }
        // 设为当前使用：这一步以前只能在插件面板里点，现在设置页也能做
        if (store.items.size > 1 && index != store.active) {
            builder.setNeutralButton(R.string.plugin_profiles_set_active) { _, _ ->
                val list = store.items.toMutableList()
                list[index] = row
                store = ProfileStore(index, list)
                persist()
                Toast.makeText(context, R.string.plugin_profiles_activated, Toast.LENGTH_SHORT).show()
                showList()
            }
        }
        builder.setNegativeButton(android.R.string.cancel) { _, _ -> showList() }
        builder.show()
    }

    private fun confirmDelete(index: Int, row: LinkedHashMap<String, String>) {
        if (store.items.size <= 1) {
            Toast.makeText(context, R.string.plugin_profiles_keep_one, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(context)
            .setTitle(R.string.plugin_profiles_delete)
            .setMessage(profileSummaryOf(row, fields))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val list = store.items.toMutableList()
                list.removeAt(index)
                // 删掉的若是当前激活项，激活位拉回第一条，避免越界
                val newActive = when {
                    index < store.active -> store.active - 1
                    store.active >= list.size -> 0
                    else -> store.active
                }
                store = ProfileStore(newActive, list)
                persist()
                showList()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> showEdit(index) }
            .show()
    }
}

object ProfilesEditor {

    /**
     * 设置页上「这一项现在是什么状态」的一句话摘要。
     * 不显示原始串（用户看不懂 JSON），只说几套、当前用哪套。
     */
    fun briefOf(setting: PluginSetting, raw: String): String {
        val fields = setting.fields
        if (fields.isEmpty()) return "未配置"
        val store = readProfiles(raw, fields)
        if (store.items.isEmpty()) return "未配置"
        val name = store.items.getOrNull(store.active)
            ?.get(fields.first().key)?.takeIf { it.isNotBlank() } ?: "(未命名)"
        return if (store.items.size == 1) "1 套配置：$name"
        else "${store.items.size} 套配置，当前使用：$name"
    }

    /**
     * 打开编辑器。保存时经 PluginHost 落盘，格式由宿主保证。
     *
     * @param onChange 保存后回调（设置页用它就地刷新这一项的摘要）
     */
    fun open(
        context: Context,
        manifest: PluginManifest,
        setting: PluginSetting,
        onChange: () -> Unit,
    ) {
        if (setting.fields.isEmpty()) {
            Toast.makeText(context, R.string.plugin_profiles_no_fields, Toast.LENGTH_SHORT).show()
            return
        }
        ProfilesDialog(context, manifest, setting, setting.fields, onChange).showList()
    }
}
