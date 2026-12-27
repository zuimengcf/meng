/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import androidx.fragment.app.Fragment
import androidx.preference.PreferenceCategory
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.plugin.PluginHost
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginOptionFetcher
import org.fcitx.fcitx5.android.plugin.PluginSetting
import org.fcitx.fcitx5.android.utils.addPreferenceEx

/**
 * 插件自定义设置的渲染（switch / select / profiles / 文本输入弹窗）。
 *
 * 【为什么从 PluginDetailFragment 抽出来】插件设置页现在有两个入口：
 * 详情页（小组件直出）和分组子页（设置太多时每组一屏）。两处各写一份渲染
 * 必然漂移——一处加了遮罩另一处没加，用户在不同入口看到的值就不一致。
 * 逻辑只有一份，两个壳共用。
 */
class PluginSettingPrefs(
    private val fragment: Fragment,
    private val pluginId: String,
    /** 保存设置后的整屏重建（就地刷新不可用时的兜底） */
    private val rebuild: () -> Unit,
) {
    /**
     * 宿主支持的动作白名单。
     *
     * 【为什么是白名单而不是插件随意指定】动作是在宿主进程里执行的，
     * 插件若能在 manifest 里写任意动作名，就等于让插件指挥宿主做任何事。
     * 只认这里列出的名字，插件只能「请求已实现的功能」，不能扩展它。
     *
     * 新增动作时要同时：① 在这里登记；② 在 [runAction] 里分支实现；
     * ③ 在 check_settings.py 的白名单里登记（否则打包校验会拦）。
     */
    private companion object {
        val SUPPORTED_ACTIONS = setOf("ttsPreview", "webviewLogin")
    }

    /**
     * 执行一个动作型设置。
     *
     * 【为什么放在设置页而不是插件面板】这些设置是「设置页上的旋钮」，
     * 用户在这里调完参数，紧接着就想听效果。跳去别处试听再回来，
     * 调一次参数要来回两次，这个功能就等于没用。
     */
    private fun runAction(action: String, ctx: android.content.Context, st: PluginSetting? = null) {
        // 【必须留痕】这个动作跨了三层：设置页点击 → 宿主动作分发 → TtsAudioCommit
        // 合成 → 播放器。任一层没接上，现象都是「点了没反应」或「走了别的路」，
        // 而设置页不会报错。logcat 里留下这一行，就能判断是「没点到」还是
        // 「点到了但动作名对不上」——否则只能靠猜。
        android.util.Log.i("MengTts", "action=$action plugin=$pluginId")
        when (action) {
            "ttsPreview" -> {
                // 试听文本：优先用当前设置里的示例文本，没有就用一句通用话术。
                // 不读输入框——设置页里没有输入框，读出来的是别的应用的文本，
                // 用户会听到一段跟自己无关的话。
                val text = PluginHost.settingOf(pluginId, "previewText", "").trim()
                    .ifEmpty { "这是一段语音试听，用来确认音色和语速。" }
                android.util.Log.i("MengTts", "preview text(${text.length})=${text.take(30)}")
                android.widget.Toast.makeText(ctx, R.string.tts_previewing, android.widget.Toast.LENGTH_SHORT).show()
                // TtsAudioCommit 需要 InputMethodService；设置页没有，用应用上下文
                // 走同一个 object 的合成能力（合成不依赖 service，只有提交才依赖）。
                org.fcitx.fcitx5.android.input.TtsAudioCommit.previewInBackground(text, ctx)
            }
            // 「登录网站」：弹一个全屏对话框内嵌 WebView，用户在网页里登录，
            // 登录产生的 Cookie 按 host 存进插件的 cookies.json——与插件面板
            // 的 webviewUrl 格子走同一份存储，之后插件请求同 host 自动附带。
            "webviewLogin" -> {
                // 目标站点由 manifest 设置项的 defaultValue 声明（如 pixiv 登录页）
                val url = st?.defaultValue?.takeIf { it.startsWith("http") }
                    ?: "https://www.pixiv.net/login.php"
                showWebviewLogin(url)
            }
            else -> android.widget.Toast.makeText(
                ctx, R.string.tts_action_unknown, android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    /**
     * 登录窗口（webviewLogin 动作）：Dialog 内嵌 WebView 打开登录页。
     *
     * 与插件面板的 webviewUrl 格子同一条 Cookie 链路：每次页面加载完把
     * CookieManager 里的 Cookie 按 host 写进插件的 cookies.json，
     * 此后插件经 NetForwarder 的同 host 请求自动附带登录态。
     * 登录完成后用户点「完成」关闭即可，无需任何回喂协议——
     * 设置页没有「重跑抓取」的语境，插件下次请求时自然读到新 Cookie。
     */
    private fun showWebviewLogin(url: String) {
        val ctx = fragment.requireContext()
        // 【必须开独立 Activity】AlertDialog 里的 WebView 没有输入连线，点网页输入框
        // 系统会打印 "Ignoring showSoftInput() ... is not served" 并丢掉键盘请求，
        // 账号密码一个字也打不出来。工程里所有要敲字的窗口都是独立 Activity
        // （剪贴板搜索 / 主题试打 / 待办表单），这里走同一条路。
        ctx.startActivity(
            android.content.Intent(
                ctx, org.fcitx.fcitx5.android.ui.main.WebviewLoginActivity::class.java
            )
                .putExtra(org.fcitx.fcitx5.android.ui.main.WebviewLoginActivity.EXTRA_PLUGIN_ID, pluginId)
                .putExtra(org.fcitx.fcitx5.android.ui.main.WebviewLoginActivity.EXTRA_URL, url)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** 密钥类设置：摘要只露末四位（完整值绝不写进 summary） */
    private fun maskSecret(raw: String): String = when {
        raw.isBlank() -> "未填"
        raw.length <= 4 -> "已填（…" + raw.takeLast(2) + "）"
        else -> "已填（…" + raw.takeLast(4) + "）"
    }

    /**
     * 一条设置的摘要：密钥遮罩 / 多行显字数 / 普通文本原样。
     * profiles 类显示「几套、当前用哪套」，绝不把底层 JSON 摊给用户看。
     */
    fun summaryOf(st: PluginSetting): String {
        val raw = PluginHost.settingOf(pluginId, st.key, st.defaultValue)
        val valuePart = when {
            st.type == "profiles" -> ProfilesEditor.briefOf(st, raw)
            st.secret -> maskSecret(raw)
            st.multiline -> if (raw.isBlank()) "未填（用内置默认）" else "${raw.length} 字，点此编辑"
            raw.isBlank() -> "未填"
            raw.length > 60 -> raw.take(60) + "…"
            else -> raw
        }
        // hint 是「什么时候该改它」，与当前值一起显示：两者都要，缺一个都得靠猜
        return if (st.hint.isNotBlank()) "$valuePart\n${st.hint}" else valuePart
    }

    /**
     * 按类型把一条设置渲染进分组（switch / select / profiles / text）。
     */
    fun addSettingItem(
        category: PreferenceCategory,
        m: PluginManifest,
        st: PluginSetting,
    ) {
        val ctx = fragment.requireContext()
        when (st.type) {
            "switch" -> {
                val sp = androidx.preference.SwitchPreferenceCompat(ctx).apply {
                    isSingleLineTitle = false
                    title = st.label
                    summary = st.hint.ifBlank { null }
                    isChecked = PluginHost.settingOf(m.id, st.key, st.defaultValue) == "true"
                    setOnPreferenceChangeListener { _, nv ->
                        val checked = nv as Boolean
                        PluginHost.setSetting(m.id, st.key, checked.toString())
                        if (checked && PluginHost.isOnceMode(m.id, st.key)) {
                            PluginHost.clearOnceMode(m.id, st.key, st.defaultValue)
                        }
                        true
                    }
                }
                category.addPreference(sp)
                // ⚡单次（quick 开关专属）：只对「关闭」的功能生效
                if (st.quick) {
                    val funcOn = PluginHost.settingOf(m.id, st.key, st.defaultValue) == "true"
                    val onceChecked = PluginHost.isOnceMode(m.id, st.key)
                    val op = androidx.preference.SwitchPreferenceCompat(ctx).apply {
                        isSingleLineTitle = false
                        title = "⚡仅下一次：${st.label}"
                        summary = when {
                            funcOn -> "功能已开启，单次不生效（仅对关闭的功能有效）"
                            onceChecked -> "已授权，下一次粘贴生效一次后自动关闭"
                            else -> "功能关闭时勾选 = 下一次粘贴临时开启一次"
                        }
                        isChecked = onceChecked
                        isEnabled = !funcOn
                        setOnPreferenceChangeListener { _, nv ->
                            if (nv as Boolean) {
                                PluginHost.enableOnceMode(m.id, st.key, st.defaultValue)
                            } else {
                                PluginHost.clearOnceMode(m.id, st.key, st.defaultValue)
                            }
                            true
                        }
                    }
                    category.addPreference(op)
                }
            }
            // 动作型设置：点一下执行一件事，不存值
            //
            // 「试听」是典型例子：它不是可保存的配置，是一个动作。
            // 用 switch 表达就要「打开再关掉」，语义完全错位。
            // 动作名由宿主定义白名单——插件只能请求宿主已经实现的动作，
            // 否则一个恶意/过期的插件就能让设置页去执行任意操作。
            "action" -> {
                val known = st.doAction in SUPPORTED_ACTIONS
                category.addPreferenceEx(
                    st.label,
                    st.hint.ifBlank { if (known) null else "动作 ${st.doAction} 宿主不认识" },
                ) {
                    if (!known) {
                        android.widget.Toast.makeText(
                            ctx, R.string.tts_action_unknown, android.widget.Toast.LENGTH_SHORT
                        ).show()
                        return@addPreferenceEx
                    }
                    runAction(st.doAction, ctx, st)
                }
            }
            // 多条目配置：插件声明字段，宿主出原生列表+编辑界面
            "profiles" -> {
                lateinit var prPref: androidx.preference.Preference
                prPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    ProfilesEditor.open(ctx, m, st) {
                        prPref.summary = summaryOf(st)
                    }
                }
            }
            "select" -> {
                lateinit var selPref: androidx.preference.Preference
                selPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showSelectSetting(m, st, selPref)
                }
            }
            // 动态选项：点开时向服务现拉列表，再在同一个弹窗里点选
            "dynamic" -> {
                lateinit var dynPref: androidx.preference.Preference
                dynPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showDynamicSetting(m, st, dynPref)
                }
            }
            "number" -> {
                lateinit var numPref: androidx.preference.Preference
                numPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showNumberSetting(m, st, numPref)
                }
            }
            else -> {
                lateinit var txtPref: androidx.preference.Preference
                txtPref = category.addPreferenceEx(st.label, summaryOf(st)) {
                    showTextSetting(m, st, txtPref)
                }
            }
        }
    }

    /** select 设置：当前值对应的显示标签（支持 "值|标签" 格式，否则显示原值） */
    private fun selectDisplayLabel(st: PluginSetting): String {
        val current = PluginHost.settingOf(pluginId, st.key, st.defaultValue)
        return effectiveOptions(st).firstOrNull { it.substringBefore('|') == current }
            ?.substringAfter('|', missingDelimiterValue = current) ?: current
    }

    /**
     * select 设置的生效选项：manifest 静态 options + 宿主运行期追加的动态选项。
     *
     * 【为什么需要动态追加】「合成通道」这类下拉的候选有一部分只有宿主知道：
     * 当前装了哪些声明 tts 能力的插件。manifest 是作者安装时写死的文本，
     * 追加项在作者预料之外。这里在**渲染时**现查现拼，列表永远反映当下状态。
     *
     * 【为什么只对 key="ttsEngine" 生效而不是所有 select】动态选项要求宿主里
     * 存在一个「该到哪儿去查」的通用函数，而全宿主只有 TTS 一处有这种需求。
     * 泛化它就得发明一套「select 的运行期数据源」声明——为单个用例造协议，
     * 等第二个用例出现时几乎必然改设计。先窄后宽：等第二个用例出现再抽。
     */
    private fun effectiveOptions(st: PluginSetting): List<String> {
        if (st.key != "ttsEngine" || st.type != "select") return st.options
        val base = st.options.toMutableList()
        PluginHost.ttsSourceChoices().forEach { (value, name) -> base.add("$value|$name") }
        return base
    }

    /** 单选设置：弹窗选择（选项支持 "值|标签" 格式） */
    private fun showSelectSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        // 【系统音色】候选不是写死的：要向系统 TTS 引擎现拉 getVoices()。
        // 全宿主只有这一个 select 需要「先问一遍系统再出弹窗」，所以单独走一条路，
        // 不复用 effectiveOptions（那是在渲染时同步算的，等 8 秒会卡住设置页）。
        if (st.key == "systemVoice") {
            showSystemVoiceSetting(m, st, pref)
            return
        }
        val current = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        val opts = effectiveOptions(st)
        val labels = opts.map { it.substringAfter('|', missingDelimiterValue = it) }.toTypedArray()
        val curIdx = opts.indexOfFirst { it.substringBefore('|') == current }.let { if (it < 0) 0 else it }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setSingleChoiceItems(labels, curIdx) { dialog, which ->
                PluginHost.setSetting(m.id, st.key, opts[which].substringBefore('|'))
                dialog.dismiss()
                // 有本行引用就就地刷新摘要，没有就整屏重建（兜底）
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 系统音色选择：向系统 TTS 引擎拉 getVoices() 后弹单选框。
     *
     * 【为什么要后台线程】TextToSpeech 的初始化/查询要走主线程消息，但调用方
     * 本来就在设置页的 UI 线程上——直接等会把界面卡住 8 秒。这里开线程等它回，
     * 再 post 回主线程出弹窗（与 mtts 的 dynamic 拉取同一个套路）。
     */
    private fun showSystemVoiceSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val current = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        val progress = android.app.ProgressDialog(ctx).apply {
            setMessage("正在读取系统 TTS 音色列表…")
            setCancelable(true)
            setCanceledOnTouchOutside(false)
            show()
        }
        Thread({
            val names = org.fcitx.fcitx5.android.input.TtsAudioCommit.listSystemVoices(ctx)
            fragment.activity?.runOnUiThread {
                if (progress.isShowing) progress.dismiss()
                if (!fragment.isAdded) return@runOnUiThread
                if (names.isEmpty()) {
                    android.widget.Toast.makeText(
                        ctx, "没读到系统音色（TTS 引擎未就绪？）", android.widget.Toast.LENGTH_LONG
                    ).show()
                    showTextSetting(m, st, pref)
                    return@runOnUiThread
                }
                // 第一项固定「用引擎默认」：值空串 = 不调 setVoice
                val values = mutableListOf("")
                val labels = mutableListOf("用引擎默认（自动）")
                for (n in names) { values.add(n); labels.add(n) }
                if (current.isNotEmpty() && current !in values) {
                    values.add(0, current); labels.add(0, "$current（当前值，不在列表里）")
                }
                val curIdx = values.indexOf(current).let { if (it < 0) 0 else it }
                android.app.AlertDialog.Builder(ctx)
                    .setTitle(st.label)
                    .setSingleChoiceItems(labels.toTypedArray(), curIdx) { dialog, which ->
                        PluginHost.setSetting(m.id, st.key, values[which])
                        dialog.dismiss()
                        if (pref != null) pref.summary = summaryOf(st) else rebuild()
                    }
                    .setNeutralButton("刷新") { _, _ -> showSystemVoiceSetting(m, st, pref) }
                    .setPositiveButton("手动填写") { _, _ -> showTextSetting(m, st, pref) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }, "meng-system-voice-${st.key}").start()
    }
    /** 数值设置：数字键盘输入，越界自动夹取并提示区间 */
    private fun showNumberSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val cur = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        // 区间文案：只写了上下限中的一个时也要正确表达
        val rangeText = when {
            st.min != null && st.max != null -> "${fmtNum(st.min!!)} ~ ${fmtNum(st.max!!)}"
            st.min != null -> "不小于 ${fmtNum(st.min!!)}"
            st.max != null -> "不大于 ${fmtNum(st.max!!)}"
            else -> ""
        }
        val input = android.widget.EditText(ctx).apply {
            setText(cur)
            // 数字键盘：用户不必在字母键盘上找小数点，也不会误输中文
            inputType = if (st.float) {
                android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                android.text.InputType.TYPE_CLASS_NUMBER
            }
            setSelectAllOnFocus(true)
            hint = rangeText.ifBlank { null }
        }
        val dialog = android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setMessage(rangeText.ifBlank { null })
            .setView(input)
            .setPositiveButton(android.R.string.ok, null) // 校验不通过时不关闭，先占位
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val raw = input.text.toString().trim()
                val v = raw.toDoubleOrNull()
                if (v == null) {
                    // 空或非数字：不保存、不回退，让用户改——静默存 ""
                    // 会让插件拿到一个非法值，比明确报错糟得多
                    input.error = "请填数字"
                    return@setOnClickListener
                }
                // 宿主侧夹取：存下来的一定落在区间内，插件不必再猜用户填了什么
                var clamped = v
                if (st.min != null && clamped < st.min) clamped = st.min
                if (st.max != null && clamped > st.max) clamped = st.max
                val out = if (st.float) fmtNum(clamped) else clamped.toLong().toString()
                PluginHost.setSetting(m.id, st.key, out)
                // 夹取过就说明用户填超了，明确告知改成了什么，别让他以为原值生效了
                if (clamped != v) {
                    android.widget.Toast.makeText(
                        ctx, "超出范围，已改为 $out", android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
                dialog.dismiss()
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
        }
        dialog.show()
    }

    /** 数字格式化：整数去掉小数点，小数保留原样（1.5 不显示成 1.5000001） */
    private fun fmtNum(d: Double): String =
        if (d == Math.floor(d) && !d.isInfinite()) d.toLong().toString() else d.toString()

    /**
     * 动态选项设置：点开时先向服务拉列表，再弹单选。
     *
     * 【为什么不复用 showSelectSetting】select 的选项写死在 manifest 里；动态选项的
     * 候选值只有对端知道（mtts 的发音人按引擎不同而不同），必须现拉。这里把
     * 「拉取中 / 拉取失败 / 拉到了」三种状态都摆在用户面前：
     *   - 拉取中：弹一个不可点掉的进度对话框，避免用户重复点；
     *   - 失败：给原因 + 「手动填写」「重试」两个出口，**绝不把用户卡死**；
     *   - 成功：单选列表，选中即存。
     */
    private fun showDynamicSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val src = st.optionsFrom
        if (src == null) {
            // 声明成 dynamic 却没给 optionsFrom：退回手填，比崩掉或空列表好
            showTextSetting(m, st, pref)
            return
        }
        val current = PluginHost.settingOf(m.id, st.key, st.defaultValue)
        val progress = android.app.ProgressDialog(ctx).apply {
            setMessage(fragment.getString(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_loading
            ))
            setCancelable(true)
            setCanceledOnTouchOutside(false)
            show()
        }
        // 占位替换读的是「同插件其它设置」的当前值：音色列表要跟引擎代码走，
        // token 头要跟访问 token 走——两者都是用户此刻填在别的设置项里的内容。
        //
        // 【回退值必须取 manifest 声明的默认值，不能给空串】用户没碰过「mtts 服务地址」
        // 时，存储里没有这一项；若这里回退成 ""，`{mttsUrl}/api/v1/voices` 就变成
        // `/api/v1/voices?engine=`——不是合法 URL，一拉就失败。而设置页面上显示的
        // 明明是默认地址，用户看到的和请求实际用的不是同一个值，于是「拉不到发音人」
        // 且看不出原因。给 settingDefaultOf，页面上显示什么就请求什么。
        val resolve: (String) -> String = { key ->
            PluginHost.settingOf(m.id, key, PluginHost.settingDefaultOf(m.id, key, ""))
        }
        Thread({
            val result = PluginOptionFetcher.fetch(src, resolve)
            fragment.activity?.runOnUiThread {
                if (progress.isShowing) progress.dismiss()
                if (!fragment.isAdded) return@runOnUiThread
                when (result) {
                    is PluginOptionFetcher.Result.Ok -> showDynamicPick(m, st, pref, result.options, current)
                    is PluginOptionFetcher.Result.Fail -> showDynamicFailed(m, st, pref, result.reason, current)
                }
            }
        }, "meng-opt-fetch-${st.key}").start()
    }

    /** 拉到了：单选列表 */
    private fun showDynamicPick(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference?,
        options: List<PluginOptionFetcher.Option>,
        current: String,
    ) {
        val ctx = fragment.requireContext()
        // 列表里可能没有当前值（换了引擎，旧发音人不在新表里）：补一条「自定义」，
        // 否则用户会以为当前设置被悄悄清了。
        val labels = options.map { it.label }.toMutableList()
        val values = options.map { it.value }.toMutableList()
        if (current.isNotEmpty() && current !in values) {
            labels.add(0, "$current（当前值，不在列表里）")
            values.add(0, current)
        }
        val curIdx = values.indexOfFirst { it == current }.let { if (it < 0) 0 else it }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setSingleChoiceItems(labels.toTypedArray(), curIdx) { dialog, which ->
                PluginHost.setSetting(m.id, st.key, values[which])
                dialog.dismiss()
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
            .setNeutralButton(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_manual
            ) { _, _ -> showTextSetting(m, st, pref) }
            .setPositiveButton(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_refresh
            ) { _, _ -> showDynamicSetting(m, st, pref) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 没拉到：给原因，并保留手填与重试两条路 */
    private fun showDynamicFailed(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference?,
        reason: String,
        current: String,
    ) {
        val ctx = fragment.requireContext()
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setMessage(fragment.getString(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_failed, reason
            ))
            .setPositiveButton(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_retry
            ) { _, _ -> showDynamicSetting(m, st, pref) }
            .setNeutralButton(
                org.fcitx.fcitx5.android.R.string.plugin_setting_dynamic_manual
            ) { _, _ -> showTextSetting(m, st, pref) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 文本设置：弹窗输入 */
    private fun showTextSetting(
        m: PluginManifest,
        st: PluginSetting,
        pref: androidx.preference.Preference? = null,
    ) {
        val ctx = fragment.requireContext()
        val input = android.widget.EditText(ctx).apply {
            setText(PluginHost.settingOf(m.id, st.key, st.defaultValue))
            if (st.multiline) {
                // 提示词这类几百字的段落，单行 EditText 改起来是酷刑
                setSingleLine(false)
                minLines = 6
                gravity = android.view.Gravity.TOP or android.view.Gravity.START
            }
            if (st.secret) {
                inputType = android.text.InputType.TYPE_CLASS_TEXT or
                    android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }
        android.app.AlertDialog.Builder(ctx)
            .setTitle(st.label)
            .setView(input)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                PluginHost.setSetting(m.id, st.key, input.text.toString())
                if (pref != null) pref.summary = summaryOf(st) else rebuild()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
