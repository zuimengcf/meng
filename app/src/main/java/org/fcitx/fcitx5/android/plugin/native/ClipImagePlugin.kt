/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native

import org.fcitx.fcitx5.android.data.clipboard.ClipImageStore
import org.fcitx.fcitx5.android.plugin.PluginManifest
import org.fcitx.fcitx5.android.plugin.PluginPanelRenderer
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 图片剪贴板（原生面板插件，id = `clip-images`）。
 *
 * ## 它是什么
 *
 * 剪贴板里的图片从这里看。图片不再进 `clipboard` 表（宿主捕获到图以后只往
 * [ClipImageStore] 写），本插件是它唯一的界面：
 *   - 缩略图网格，点图直接发送（走宿主图片直插）；
 *   - 每张图下面的「☰」进详情：发送 / 大图 / 分享 / 置顶 / 删除；
 *   - 「批量」模式下点图打勾，可一次删掉多张；
 *   - 按时间倒序、置顶在前，名称下方显示张数与尺寸。
 *
 * ## 为什么是原生插件
 *
 * 数据全在 Kotlin 手里（[ClipImageStore]），UI 是一棵 JSON 面板树，由
 * [PluginPanelRenderer] 渲染。入口在剪贴板顶栏的「图片」按钮。
 */
class ClipImagePlugin(override val manifest: PluginManifest) : NativePlugin, NativePanelHook {

    override fun panelModel(query: String?, ctxJson: String?): String? {
        val action = runCatching { JSONObject(ctxJson ?: "").optJSONObject("action") }.getOrNull()
        val op = action?.optString("op", "") ?: ""
        val name = action?.optString("name", "") ?: ""
        return when (op) {
            "menu" -> menuModel(name)
            "view" -> viewModel(name)
            "share", "send" -> menuModel(name)
            // 置顶/取消置顶必须真的写进索引：此前这里只是重新渲染菜单，
            // ClipImageStore.setPinned 从没被调过，图标永远不变 = 点了没反应。
            "pin" -> { ClipImageStore.setPinned(name, true); menuModel(name) }
            "unpin" -> { ClipImageStore.setPinned(name, false); menuModel(name) }
            // 删除同理：旧代码只回 homeModel()，文件与索引条目一个都没动，
            // 于是「删除」点下去图片还在——这就是「删不掉内容图片」的真因。
            "del" -> { ClipImageStore.delete(name); homeModel() }
            "batch" -> { batch = true; selected.clear(); homeModel() }
            "leave" -> { batch = false; selected.clear(); homeModel() }
            "tog" -> {
                if (name.isNotEmpty()) {
                    if (!selected.add(name)) selected.remove(name)
                }
                homeModel()
            }
            "delsel" -> {
                ClipImageStore.deleteMany(selected)
                selected.clear(); batch = false
                homeModel()
            }
            else -> homeModel()
        }
    }

    // ---- 主页：缩略图网格 ----

    private fun homeModel(): String {
        val all = ClipImageStore.list()
        if (all.isEmpty()) {
            return JSONObject()
                .put("type", "label")
                .put("text", "还没有图片。\n复制一张图片，它会出现在这里。")
                .put("size", 15)
                .toString()
        }
        val cells = JSONArray()
        val shown = all.take(MAX_SHOWN)
        val title = if (batch) {
            "已选 ${selected.size} 张 · 点图打勾"
        } else {
            "共 ${all.size} 张 · 点图直接发送 · 点 ☰ 看详情"
        }
        cells.put(
            JSONObject().put("text", title).put("commit", "").put("span", 3)
        )
        for (im in shown) {
            // 缩略图：image 落点由渲染器拼成插件目录下的路径；点击直接图片直插
            cells.put(
                JSONObject()
                    .put("image", "images/${im.name}")
                    .put("imageHeight", 96)
                    .put("commit", if (batch) ACTION + JSONObject().put("op", "tog").put("name", im.name)
                    else PluginPanelRenderer.IMAGE_COMMIT_PREFIX + "images/" + im.name)
            )
            val mark = if (batch) (if (selected.contains(im.name)) "☑ " else "☐ ") else "☰ "
            cells.put(
                JSONObject()
                    .put("text", mark + sizeLabel(im) + " " + timeLabel(im.ts))
                    .put("commit", ACTION + JSONObject().put("op", "menu").put("name", im.name))
            )
        }
        if (batch) {
            cells.put(
                JSONObject().put("text", "删除已选 ${selected.size} 张")
                    .put("commit", ACTION + JSONObject().put("op", "delsel")).put("span", 3)
            )
            cells.put(
                JSONObject().put("text", "退出批量")
                    .put("commit", ACTION + JSONObject().put("op", "leave")).put("span", 3)
            )
        } else {
            cells.put(
                JSONObject().put("text", "批量管理")
                    .put("commit", ACTION + JSONObject().put("op", "batch")).put("span", 3)
            )
        }
        return JSONObject().put("type", "grid").put("cols", 3).put("cells", cells).toString()
    }

    // ---- 详情页 ----

    private fun menuModel(name: String): String {
        val im = ClipImageStore.list().firstOrNull { it.name == name } ?: return homeModel()
        val cells = JSONArray()
        cells.put(
            JSONObject()
                .put("text", sizeLabel(im) + " · " + timeLabel(im.ts) + (if (im.pinned) " · 置顶中" else ""))
                .put("commit", "").put("span", 3)
        )
        cells.put(
            JSONObject().put("image", "images/${im.name}").put("imageHeight", 150)
                .put("commit", PluginPanelRenderer.IMAGE_COMMIT_PREFIX + "images/" + im.name).put("span", 3)
        )
        cells.put(
            JSONObject().put("text", "发送")
                .put("commit", PluginPanelRenderer.IMAGE_COMMIT_PREFIX + "images/" + im.name)
        )
        // 识图：交给 AI 助手去做（宿主 OPEN_PLUGIN_CTX 通道跳到 ai-assistant 并跑 vision）。
        // 本插件不重实现识图——模型、密钥、提示词都在 AI 助手那边，同一套配置才不会两处不一致。
        cells.put(
            JSONObject().put("text", "识图")
                .put("commit", OPEN_PLUGIN_CTX_PREFIX + JSONObject()
                    .put("plugin", AiConstPluginId)
                    .put("ctx", JSONObject().put("action", JSONObject()
                        .put("feature", "vision").put("img", im.name))))
        )
        cells.put(
            JSONObject().put("text", "大图")
                .put("commit", ACTION + JSONObject().put("op", "view").put("name", im.name))
        )
        cells.put(
            JSONObject().put("text", "分享")
                .put("commit", PluginPanelRenderer.FILE_COMMIT_PREFIX +
                    JSONObject().put("path", "images/${im.name}").toString())
        )
        cells.put(
            JSONObject().put("text", if (im.pinned) "取消置顶" else "置顶")
                .put("commit", ACTION + JSONObject().put("op", if (im.pinned) "unpin" else "pin")
                    .put("name", im.name))
        )
        cells.put(
            JSONObject().put("text", "删除")
                .put("commit", ACTION + JSONObject().put("op", "del").put("name", im.name))
        )
        cells.put(
            JSONObject().put("text", "返回")
                .put("commit", ACTION + JSONObject().put("op", "home"))
        )
        return JSONObject().put("type", "grid").put("cols", 3).put("cells", cells).toString()
    }

    private fun viewModel(name: String): String {
        val im = ClipImageStore.list().firstOrNull { it.name == name } ?: return homeModel()
        val cells = JSONArray()
        cells.put(
            JSONObject().put("text", sizeLabel(im) + " · " + timeLabel(im.ts))
                .put("commit", "").put("span", 3)
        )
        cells.put(
            JSONObject().put("image", "images/${im.name}").put("imageHeight", 260)
                .put("commit", PluginPanelRenderer.IMAGE_COMMIT_PREFIX + "images/" + im.name).put("span", 3)
        )
        cells.put(
            JSONObject().put("text", "返回")
                .put("commit", ACTION + JSONObject().put("op", "menu").put("name", im.name)).put("span", 3)
        )
        return JSONObject().put("type", "grid").put("cols", 3).put("cells", cells).toString()
    }

    private fun sizeLabel(im: ClipImageStore.Image): String =
        if (im.w > 0 && im.h > 0) "${im.w}×${im.h}" else im.name

    private fun timeLabel(ts: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

    companion object {
        /** 插件 id（与 [org.fcitx.fcitx5.android.data.clipboard.ClipImageStore.PLUGIN_ID] 一致） */
        const val PLUGIN_ID = "clip-images"

        /** 面板一次最多列的缩略图张数（超过的交由列表滚动，避免一次建上百个 ImageView） */
        private const val MAX_SHOWN = 60

        /** ACTION 前缀（与 PluginPanelWindow.ACTION_PREFIX 同值，走宿主重渲染通道） */
        private val ACTION = "\uE002ACTION\uE002"
        /**
         * 带首屏 ctx 的插件跳转前缀（与 PluginPanelWindow.OPEN_PLUGIN_CTX_PREFIX 逐字符同值）。
         *
         * 前缀 + {"plugin":"ai-assistant","ctx":{"action":{"feature":"vision","img":"x.jpg"}}}
         * → 宿主切到 ai-assistant 面板并直接把这份 ctx 交给它（一打开就跑识图）。
         * 识图是 AI 助手的能力（模型/密钥/提示词都在那边），本插件只负责把「哪张图」带过去。
         */
        private val OPEN_PLUGIN_CTX_PREFIX = "\uE018OPENPLUGINCTX\uE018"
        /** AI 助手的插件 id（识图跳转的目标） */
        private const val AiConstPluginId = "ai-assistant"

        /** 批量模式与已选集合：跨渲染保留（插件实例可能被重建，故放静态） */
        @Volatile
        private var batch = false
        private val selected = java.util.concurrent.CopyOnWriteArraySet<String>()

        private val MANIFEST_JSON = """
            {
              "id": "clip-images",
              "name": "图片剪贴板",
              "version": "1.0",
              "apiVersion": 2,
              "type": "code",
              "action": "panel",
              "ui": "frame",
              "hooks": [],
              "icon": "image",
              "priority": 190,
              "description": "图片剪贴板：复制过的图片都以缩略图列在这里，点图直接发送，可置顶、看大图、分享、批量删除。剪贴板顶栏的「图片」按钮打开的就是它。"
            }
        """.trimIndent()

        val DEF = NativePlugins.Definition(MANIFEST_JSON) { m -> ClipImagePlugin(m) }
    }
}