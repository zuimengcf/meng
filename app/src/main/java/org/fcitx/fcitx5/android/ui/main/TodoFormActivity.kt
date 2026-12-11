/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.ui.main

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import org.fcitx.fcitx5.android.databinding.ActivityTodoFormBinding
import org.fcitx.fcitx5.android.input.FcitxInputMethodService
import org.fcitx.fcitx5.android.utils.inputMethodManager

/**
 * TODO 插件的精确表单窗口（与 [ClipboardSearchActivity] 同一形态）：
 * 独立 Activity（顶部小窗，Theme.DialogTheme），有正常系统输入连线——
 * 避免在输入法视窗内直接建不相容的 AppCompat Dialog。
 *
 * 提交结果写静态 [result]（JSON 字符串），面板重渲染时由
 * PluginPanelWindow.handleAction 注入 ctx.formItem，插件 importPanel 消费。
 */
class TodoFormActivity : Activity() {
    private lateinit var binding: ActivityTodoFormBinding
    private var kind = "reminder"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.attributes.gravity = Gravity.TOP
        binding = ActivityTodoFormBinding.inflate(layoutInflater)
        setContentView(binding.root)
        kind = intent.getStringExtra(EXTRA_KIND) ?: "reminder"
        if (kind == "daily") {
            title = "新建每日任务"
            binding.todoFormAuto.visibility = android.view.View.VISIBLE
            binding.todoFormPkg.visibility = android.view.View.VISIBLE
            binding.todoFormNote.visibility = android.view.View.VISIBLE
            binding.todoFormDate.visibility = android.view.View.GONE
            binding.todoFormTime.visibility = android.view.View.GONE
            // 包名默认自动绑定当前应用（onBindInput 快照），不要求用户输入
            FcitxInputMethodService.currentPkg?.let { binding.todoFormPkg.hint = "绑定应用($it，留空=自动)" }
        } else {
            title = "新建到期提醒"
        }
        binding.todoFormOk.setOnClickListener { submit() }
        binding.todoFormCancel.setOnClickListener { finish() }
        inputMethodManager.showSoftInput(binding.todoFormTitle, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun submit() {
        val title = binding.todoFormTitle.text.toString().trim()
        if (title.isEmpty()) {
            binding.todoFormTitle.error = "请输入标题"
            return
        }
        val o = org.json.JSONObject()
        if (kind == "reminder") {
            val dateStr = binding.todoFormDate.text.toString().trim()
            val timeStr = binding.todoFormTime.text.toString().trim()
            val cal = java.util.Calendar.getInstance()
            try {
                if (dateStr.isNotEmpty()) {
                    val p = dateStr.split("-")
                    cal.set(java.util.Calendar.YEAR, p[0].toInt())
                    cal.set(java.util.Calendar.MONTH, p[1].toInt() - 1)
                    cal.set(java.util.Calendar.DAY_OF_MONTH, p[2].toInt())
                }
                if (timeStr.isEmpty()) {
                    Toast.makeText(this, "请填写时间", Toast.LENGTH_SHORT).show()
                    return
                }
                val tp = timeStr.split(":")
                cal.set(java.util.Calendar.HOUR_OF_DAY, tp[0].toInt())
                cal.set(java.util.Calendar.MINUTE, tp[1].toInt())
                cal.set(java.util.Calendar.SECOND, 0)
                cal.set(java.util.Calendar.MILLISECOND, 0)
            } catch (e: Exception) {
                Toast.makeText(this, "日期/时间格式不对，如 2026-12-31 与 18:30", Toast.LENGTH_SHORT).show()
                return
            }
            o.put("type", "reminder").put("title", title).put("at", cal.timeInMillis)
        } else {
            val auto = binding.todoFormAuto.isChecked
            val pkg = binding.todoFormPkg.text.toString().trim()
                .ifEmpty { FcitxInputMethodService.currentPkg ?: "" }
            o.put("type", "daily").put("title", title)
                .put("auto", auto && pkg.isNotEmpty()).put("pkg", pkg)
            binding.todoFormNote.text.toString().trim().takeIf { it.isNotEmpty() }?.let { o.put("note", it) }
        }
        result = o.toString()
        finish()
    }

    override fun onPause() {
        super.onPause()
        inputMethodManager.hideSoftInputFromWindow(binding.todoFormTitle.windowToken, 0)
    }

    companion object {
        const val EXTRA_KIND = "kind"
        /** 提交回传（JSON 字符串）；取消则保持空。面板重渲染时由宿主读走并清空。 */
        @Volatile
        var result: String = ""
    }
}