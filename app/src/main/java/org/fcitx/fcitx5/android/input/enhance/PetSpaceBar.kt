/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.input.enhance

import android.graphics.Rect
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import org.fcitx.fcitx5.android.input.AutoScaleTextView
import org.fcitx.fcitx5.android.input.keyboard.TextKeyView
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * 空格键 = 桌宠的**台词显示屏**（对齐站点版 pet-lab 的 `setSpaceLine`）。
 *
 * 桌宠说的话直接写在空格键的字上，而不是另画一条浮空气泡——这才是站点版的做法：
 * 键盘最宽的那一格天生就是一条显示带，说话时字缩小、最多两行，说完还回（原来的字）。
 *
 * ## 为什么是「一组」空格键而不是一个
 *
 * 键盘不是只有一个空格键：Text / English 两套盘面各建一个 [TextKeyView]，
 * 设置页的预览键盘又是一个。[attach] 只记「最后一个」的话，后建的那个（多半是
 * 没显示的那块盘面）会把真正在屏幕上的那个顶掉——`isShown=false` → 算不出空格键
 * 的位置 → 桌宠只能退回画气泡。所以这里收**全部**空格键：
 * - [show] 写给每一个（看不见的那几个写也无害，界面不可见）；
 * - [boundsIn] 只认**正在显示**的那一个；
 * - [attach] 时若已经有台词在屏上，立刻补写（换盘面不会丢台词）。
 */
object PetSpaceBar {

    /**
     * 一个空格键的两件东西：
     * - [key] 键位本身（**定位用**，尺寸不随台词变）；
     * - [text] 键上的字（**写字用**，说台词时字号/行数会变，尺寸会抽动）。
     *
     * 【为什么必须分开】桌宠原来拿 text 的矩形当锚点，台词变两行时 text 变高、
     * 上沿上移，桌宠就跟着上下跳。键位矩形的尺寸只由键盘布局决定，与字无关。
     */
    private class Slot(val key: WeakReference<View>, val text: WeakReference<TextView>)

    /** 登记的空格键（弱引用：键盘重建不会泄漏） */
    private val keys = ArrayList<Slot>()

    /** 每个空格键「原来的字」（说话前的内容），说完还回去 */
    private val originals = WeakHashMap<TextView, CharSequence>()

    /** 每个空格键「我上一次写上去的字」：还原时只在「键盘没改过」时回原字 */
    private val lastWritten = WeakHashMap<TextView, CharSequence>()

    /** 最近一次要显示的文字（null = 正常状态） */
    private var shown: String? = null

    /** 空格键建好时调（BaseKeyboard 的 `if (def is SpaceKey)` 里） */
    fun attach(kv: View) {
        val tv = (kv as? TextKeyView)?.mainText ?: return
        keys.removeAll { it.key.get() == null || it.text.get() == null || it.key.get() === kv } // 去重 + 清理死引用
        keys.add(Slot(WeakReference(kv), WeakReference(tv)))
        // 换盘面 / 重建键盘：如果此刻正有一句台词在屏上，补写到这个新键上
        sync(kv, tv, shown)
    }

    /**
     * 把台词打到空格键上；传 null/空 = 还原成原来的字。
     *
     * 每帧都会被调用（桌宠的帧循环），所以这里是「对不上才写」：
     * 内容/行数/字号任何一项与期望不符才动 View，避免每帧 requestLayout。
     * 这同时兜住「键盘自己刷新把空格键的字冲掉」（IME 切换时
     * TextKeyboard 会往空格键写输入法名字）。
     */
    fun show(text: String?) {
        val t = text?.takeIf { it.isNotBlank() }
        shown = t
        val it = keys.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val tv = s.text.get()
            val kv = s.key.get()
            if (tv == null || kv == null) {
                it.remove()
                continue
            }
            sync(kv, tv, t)
        }
    }

    /** 当前屏上是哪句（调试/测试用） */
    fun current(): String? = shown

    /**
     * 空格键此刻在**桌宠层坐标系**里的矩形。
     *
     * 桌宠要站在空格键 1/4 处，就得知道空格键在哪；桌宠层是铺满 InputView 的 View，
     * 所以用「相对坐标差」换算（getLocationInWindow 两两相减），不依赖父容器层级。
     *
     * @return false = 当前没有正在显示的空格键（数字/符号键盘上），调用方退回底部中央
     */
    fun boundsIn(view: View, out: Rect): Boolean {
        val it = keys.iterator()
        while (it.hasNext()) {
            val s = it.next()
            val k = s.key.get()
            if (k == null || s.text.get() == null) {
                it.remove()
                continue
            }
            if (!k.isShown || k.width <= 0 || k.height <= 0) continue
            val a = IntArray(2)
            val b = IntArray(2)
            k.getLocationInWindow(a)
            view.getLocationInWindow(b)
            out.set(a[0] - b[0], a[1] - b[1], a[0] - b[0] + k.width, a[1] - b[1] + k.height)
            return true
        }
        return false
    }

    // ── 内部 ──

    /**
     * 把 [tv] 调成「显示 [t]」的样子（t=null 就是恢复正常）。
     *
     * 【超长文本加固】空格键的 [tv] 是 [AutoScaleTextView]，默认 `scaleMode=None`：
     * 文本比键宽还宽时**不缩放**，TextView 的 measuredWidth 就会超出键位，约束布局
     * 被撑坏（文本跑出键外、重排错位），视觉上就像空格键「空了/裂了」。
     * 说话时（t != null）把 [tv] 的可用宽钳到键位宽（含键帽边距），并按比例缩放，
     * 超长只缩不溢；恢复正常时关掉缩放，宽度随内容自然回弹。
     */
    private fun sync(kv: View, tv: TextView, t: String?) {
        val density = tv.resources.displayMetrics.density
        if (t == null) {
            // 恢复正常：只在「键盘没动过这个字」时还原原字。
            // - 没缓存原字（键盘刚建好、字还是空白）→ 不动，让 onInputMethodUpdate 自己写；
            // - 缓存过但当前字已不是我说的那句（键盘刷新/IME 切换重写过）→ 不动它，
            //   否则会把键盘刚写好的输入法名冲掉（「空白空格键」的来源之一）。
            val original = originalOf(tv)
            val wrote = lastWritten[tv]
            val unchanged = wrote == null || tv.text.toString().contentEquals(wrote)
            if (original != null && unchanged && !tv.text.toString().contentEquals(original)) {
                tv.text = original
            }
            lastWritten.remove(tv)
            // 刷新缓存：把「现在键盘显示的字」记为新原字，下次说话以它为准
            // （键盘在说话期间写过输入法名 / IME 切换过，缓存要跟上，别把旧的冲回来）。
            tv.text?.takeIf { it.isNotBlank() }?.let { originals[tv] = it }
        } else {
            if (!tv.text.toString().contentEquals(t)) tv.text = t
            lastWritten[tv] = t
        }
        val wantLines = if (t == null) 1 else 2
        if (tv.maxLines != wantLines) tv.maxLines = wantLines
        // 字号：说话时压到 9.5dp（站点版 13px→10px），说完还回 13dp
        val wantSize = if (t == null) 13f else 9.5f
        val wantPx = wantSize * density
        if (kotlin.math.abs(tv.textSize - wantPx) > 0.5f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, wantSize)
        }
        // 缩放模式：说话时开按比例缩放 + 宽度钳到键位可用宽；说完还原。
        val tvScaled = tv as? AutoScaleTextView
        if (t != null) {
            // 只钳「最大可用宽」：TextKeyView 用 wrapContent，不设 maxWidth 就会无限宽，
            // 超宽文本会把约束布局撑坏（文本跑出键外 / 重排错位），视觉上像空格键空了。
            val keyWidth = (kv.width - dp(density, 16f)).coerceAtLeast(1)
            if (tv.maxWidth != keyWidth) {
                tv.maxWidth = keyWidth
                tvScaled?.forceRecalc()
            }
            if (tvScaled != null) {
                // 超长只缩不溢：比例缩放按「键内可用宽 / 文本宽」缩，绝不出界
                if (tvScaled.scaleMode != AutoScaleTextView.Mode.Proportional) {
                    tvScaled.scaleMode = AutoScaleTextView.Mode.Proportional
                    tvScaled.forceRecalc()
                }
            }
        } else {
            if (tv.maxWidth != Int.MAX_VALUE) tv.maxWidth = Int.MAX_VALUE
            if (tvScaled != null && tvScaled.scaleMode != AutoScaleTextView.Mode.None) {
                tvScaled.scaleMode = AutoScaleTextView.Mode.None
                tvScaled.forceRecalc()
            }
        }
    }

    private fun dp(density: Float, v: Float): Int = (v * density).toInt()

    /**
     * 空格键「原来的字」：第一次说话前抓一份，之后一直用它还原。
     *
     * 【空白的坑】键盘刚建好时空格键的字还是 `displayText = " "`（空白），
     * 而 [TextKeyboard.onInputMethodUpdate] 稍后才会把输入法名（如「小鹤双拼」）
     * 写进来。若此刻抓原字就会抓到空格，说话结束就把输入法名冲成空白——
     * 这正是「空白空格键」的另一个来源。所以：**只有非空白才缓存**；
     * 没缓存时返回 null，由 [sync] 决定不动当前字（让键盘自己写）。
     */
    private fun originalOf(tv: TextView): CharSequence? {
        originals[tv]?.let { return it }
        val cur = tv.text
        return if (cur != null && cur.isNotBlank()) {
            originals[tv] = cur
            cur
        } else null
    }

}
