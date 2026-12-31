/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin.native.ai

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 任务中心：AI 智能体一次执行 = 一条任务记录。
 *
 * ## 要解决的三件事（用户口径）
 *
 *  1. **进行中的任务要有独立入口**：跑着的时候面板可能被关掉、被别的点按顶掉，
 *     但任务本身还在后台线程跑。首屏必须能看到「🔄 N 个任务进行中」并点进去。
 *  2. **结果必须被「打开看过」才算送达**：跑完的答案面板若从未被渲染（渲染链被
 *     cancel），等于白跑。done 的任务带未读标记，用户打开（act=taskView）才清。
 *  3. **能停**：等待页点取消是「打断当前面板的链」；任务中心里还能按任务停
 *     （act=taskStop → interrupt 它的线程，AiAgent 在轮次边界观察到并放弃）。
 *
 * ## 持久化
 *
 * tasks.json（插件目录，与 session.json 同级），最多留 [KEEP_MAX] 条。
 * 进程被杀 / 异常退出时残留的 running 任务，由 [sweepStale] 在下次读取时
 * 判为已取消（线程已死或超时）。
 */
internal object AiTasks {

    private const val STATE_RUNNING = "running"
    private const val STATE_DONE = "done"
    private const val STATE_CANCELLED = "cancelled"
    private const val STATE_FAILED = "failed"

    /** 最多保留多少条任务记录（新的在前，超出的旧记录直接丢） */
    private const val KEEP_MAX = 20

    /** running 超过这么久仍没收尾 → 视为中断遗留，自动转已取消 */
    private const val STALE_MS = 15 * 60 * 1000L

    data class Task(
        val id: Long,
        val feature: String,
        val tag: String,
        val q: String,
        val startedAt: Long,
        var state: String = STATE_RUNNING,
        var error: String = "",
        /** 结果面板的 UI 树 JSON（done/failed/cancelled 都存，点开能看） */
        var model: String = "",
        var endedAt: Long = 0,
        var read: Boolean = false,
    ) {
        val isRunning: Boolean get() = state == STATE_RUNNING
        val unread: Boolean get() = state == STATE_DONE && !read
    }

    private val tasks = ArrayList<Task>()
    /** running 任务的执行线程（stop 时 interrupt 它；finish 时移除，绝不持久化） */
    private val threads = HashMap<Long, Thread>()
    private var loaded = false
    private var nextId = System.currentTimeMillis()

    private fun file(): File = File(AiContext.pluginDir(), "tasks.json")

    // ── 生命周期 ──

    /**
     * 登记一条新任务（在跑智能体的那条线程上调用——`threads` 记下它，
     * 之后 stop 才能真正掐断）。
     */
    @Synchronized
    fun begin(feature: String, tag: String, q: String): Task {
        ensureLoaded()
        sweepStale()
        val t = Task(
            id = ++nextId, feature = feature, tag = tag,
            q = q.take(200), startedAt = System.currentTimeMillis(),
        )
        tasks.add(0, t)
        threads[t.id] = Thread.currentThread()
        trim()
        persist()
        return t
    }

    /**
     * 收尾。`error == null` = 成功（model 是结果页）；非 null = 失败/取消，
     * model 是给用户看的说明屏。
     */
    @Synchronized
    fun finish(id: Long, model: String, error: String?) {
        ensureLoaded()
        val t = tasks.firstOrNull { it.id == id } ?: return
        threads.remove(id)
        t.endedAt = System.currentTimeMillis()
        if (error != null) {
            t.state = if (error == "cancelled") STATE_CANCELLED else STATE_FAILED
            t.error = error
            t.model = model
        } else {
            t.state = STATE_DONE
            t.model = model
            t.read = false
        }
        persist()
    }

    /** 异常路径的收尾（智能体内部不该抛，但抛了也不能让任务永远「进行中」） */
    @Synchronized
    fun fail(id: Long, error: String) = finish(id, "", error)

    /**
     * 停一个进行中的任务：interrupt 它的线程。
     * [AiAgent] 在每个轮次边界检查中断标志，会自己走完收尾（finish 带 cancelled）；
     * 线程已经死了的就地标记为已取消。
     */
    @Synchronized
    fun stop(id: Long): Boolean {
        ensureLoaded()
        val t = tasks.firstOrNull { it.id == id } ?: return false
        if (t.state != STATE_RUNNING) return true
        val th = threads[id]
        if (th != null && th.isAlive) {
            th.interrupt()
            // 收尾交给 AiAgent 的取消路径；万一它永远不返回（极端），
            // 下次读取时 sweepStale 会兜底转已取消。
        } else {
            threads.remove(id)
            t.state = STATE_CANCELLED
            t.error = "cancelled"
            t.endedAt = System.currentTimeMillis()
            persist()
        }
        return true
    }

    // ── 查询 ──

    @Synchronized
    fun runningCount(): Int {
        ensureLoaded()
        sweepStale()
        return tasks.count { it.isRunning }
    }

    @Synchronized
    fun unreadCount(): Int {
        ensureLoaded()
        return tasks.count { it.unread }
    }

    /** 清掉已结束的记录（进行中的不动） */
    @Synchronized
    fun clearEnded() {
        ensureLoaded()
        tasks.removeAll { !it.isRunning }
        persist()
    }

    // ── 面板 ──

    /** 任务中心列表屏 */
    @Synchronized
    fun screen(): JSONObject {
        ensureLoaded()
        sweepStale()
        val cells = ArrayList<JSONObject>()
        if (tasks.isEmpty()) {
            cells.add(AiUi.cell("📋 任务中心是空的"))
            cells.add(AiUi.cell("跑一次对话/词典/回复/润色，记录会出现在这里；后台跑完的结果要打开过才算送达。"))
            cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
            return AiUi.grid1(cells)
        }
        val runningN = tasks.count { it.isRunning }
        val unreadN = tasks.count { it.unread }
        cells.add(
            AiUi.cell(
                "📋 任务中心（进行中 $runningN · 未读 $unreadN · 共 ${tasks.size} 条）"
            )
        )
        for (t in tasks) {
            when {
                t.isRunning -> {
                    val sec = (System.currentTimeMillis() - t.startedAt) / 1000
                    cells.add(
                        AiUi.cell("🔄 进行中 · ${t.tag} · 已 ${sec} 秒\n　${t.q.take(30)}")
                    )
                    cells.add(
                        AiUi.cell(
                            "　✖ 停止这个任务",
                            AiPanel.actCommit("taskStop", extra = JSONObject().put("id", t.id))
                        )
                    )
                }
                t.state == STATE_DONE -> cells.add(
                    AiUi.cell(
                        (if (t.unread) "🔔 新结果" else "✓") + " · ${t.tag} · ${AiUi.shortTime(t.startedAt)}" +
                            "\n　问：${t.q.take(28)}",
                        AiPanel.actCommit("taskView", extra = JSONObject().put("id", t.id))
                    )
                )
                t.state == STATE_CANCELLED -> cells.add(
                    AiUi.cell(
                        "✖ 已取消 · ${t.tag} · ${AiUi.shortTime(t.startedAt)}\n　${t.q.take(24)}",
                        AiPanel.actCommit("taskView", extra = JSONObject().put("id", t.id))
                    )
                )
                else -> cells.add(
                    AiUi.cell(
                        "⚠ 失败 · ${t.tag} · ${AiUi.shortTime(t.startedAt)}\n　${t.q.take(24)}",
                        AiPanel.actCommit("taskView", extra = JSONObject().put("id", t.id))
                    )
                )
            }
        }
        cells.add(AiUi.cell("🗑 清除已结束的记录", AiPanel.actCommit("tasksClear")))
        cells.add(AiUi.cell("← 返回", AiPanel.actCommit("back")))
        return AiUi.grid1(cells)
    }

    /**
     * 打开一条任务的结果。**在这里标记已读**——这就是「确认用户打开看过」的落点。
     */
    @Synchronized
    fun viewScreen(id: Long): String {
        ensureLoaded()
        val t = tasks.firstOrNull { it.id == id }
            ?: return AiUi.err("任务不存在（可能已被清理）。").toString()
        if (t.isRunning) return AiUi.err("任务还在进行中。稍等，或回任务中心停止它。").toString()
        if (!t.read) {
            t.read = true
            persist()
        }
        return t.model.ifEmpty { AiUi.err("该任务没有留下结果。").toString() }
    }

    // ── 存取 ──

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        val f = file()
        if (!f.isFile) return
        runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                tasks.add(
                    Task(
                        id = o.optLong("id", 0L),
                        feature = o.optString("feature", ""),
                        tag = o.optString("tag", ""),
                        q = o.optString("q", ""),
                        startedAt = o.optLong("t", 0L),
                        state = o.optString("state", STATE_DONE),
                        error = o.optString("error", ""),
                        model = o.optString("model", ""),
                        endedAt = o.optLong("end", 0L),
                        read = o.optBoolean("read", true),
                    )
                )
            }
            nextId = maxOf(tasks.maxOfOrNull { it.id } ?: System.currentTimeMillis(), System.currentTimeMillis())
        }
    }

    /**
     * 清扫中断遗留：running 但线程已死 / 超时的 → 已取消。
     * 调用点都在读路径（begin/runningCount/screen），不必单独触发。
     */
    private fun sweepStale() {
        val now = System.currentTimeMillis()
        var dirty = false
        for (t in tasks) {
            if (t.state != STATE_RUNNING) continue
            val th = threads[t.id]
            val dead = th == null || !th.isAlive
            if (dead || now - t.startedAt > STALE_MS) {
                threads.remove(t.id)
                t.state = STATE_CANCELLED
                t.error = "cancelled"
                t.endedAt = now
                dirty = true
            }
        }
        if (dirty) persist()
    }

    private fun trim() {
        while (tasks.size > KEEP_MAX) {
            val idx = tasks.indexOfLast { !it.isRunning }
            if (idx < 0) break
            tasks.removeAt(idx)
        }
    }

    private fun persist() {
        runCatching {
            val arr = JSONArray()
            for (t in tasks) {
                arr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("feature", t.feature)
                        .put("tag", t.tag)
                        .put("q", t.q)
                        .put("t", t.startedAt)
                        .put("state", t.state)
                        .put("error", t.error)
                        .put("model", t.model)
                        .put("end", t.endedAt)
                        .put("read", t.read)
                )
            }
            file().writeText(arr.toString(), Charsets.UTF_8)
        }
    }
}