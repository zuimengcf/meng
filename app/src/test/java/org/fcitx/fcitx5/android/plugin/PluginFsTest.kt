/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 插件文件路径解析（[PluginFs.resolveUnder]）。
 *
 * 【为什么这份必须存在】这是全宿主唯一一处「插件给的字符串 → 真实文件」的
 * 转换点。它一旦判松，插件就能读写自己目录之外的任何文件（包括宿主的
 * SharedPreferences、其它插件的私有数据）。而这类漏洞在正常使用中**完全看不出来**，
 * 只有成心构造的路径才会触发 —— 正因如此只能靠测试兜。
 *
 * 反过来也要钉住「合法的必须放行」：判太严的话，多级目录里的素材全部读不出来，
 * 症状是贴纸面板一片空框，用户只会觉得插件坏了。
 */
class PluginFsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun root(name: String = "plug"): File = tmp.newFolder(name)

    // ===== 合法：裸名与相对路径都放行 =====

    @Test
    fun bareNameResolvesToRoot() {
        // 这是老契约的形态：19 个存量插件都传裸文件名。
        // 若这里要求必须带 assets/ 前缀，所有老插件立刻全坏。
        val r = root()
        val f = PluginFs.resolveUnder(r, "logo.png")
        assertNotNull(f)
        assertEquals(File(r, "logo.png").path, f!!.path)
    }

    @Test
    fun nestedPathResolvesUnderSubdir() {
        val r = root()
        val f = PluginFs.resolveUnder(r, "assets/stickers/001.png")
        assertNotNull(f)
        assertEquals(File(r, "assets/stickers/001.png").path, f!!.path)
    }

    @Test
    fun emptyMeansRootItself() {
        val r = root()
        assertEquals(r.path, PluginFs.resolveUnder(r, "")!!.path)
        assertEquals(r.path, PluginFs.resolveUnder(r, null)!!.path)
    }

    // ===== 非法：越界一律 null =====

    @Test
    fun parentTraversalIsRejected() {
        val r = root()
        // 这一组是核心：`..` 能拼出插件目录之外的路径，
        // 而插件目录之外就是宿主自己的私有目录。
        assertNull(PluginFs.resolveUnder(r, "../x.png"))
        assertNull(PluginFs.resolveUnder(r, "../../databases/meng.db"))
        assertNull(PluginFs.resolveUnder(r, "assets/../../x.png"))
        // 中间夹一层 a 再退两级，同样越过边界
        assertNull(PluginFs.resolveUnder(r, "assets/a/../../../x.png"))
    }

    @Test
    fun absolutePathIsRejected() {
        val r = root()
        // 绝对路径拼进来会「覆盖」base 前缀，必须单独挡
        assertNull(PluginFs.resolveUnder(r, "/etc/passwd"))
        assertNull(PluginFs.resolveUnder(r, "/data/data/com.meng.ime/files/x"))
    }

    @Test
    fun traversalThatStaysInsideIsAllowed() {
        // `assets/a/../b.png` 展开后仍在插件目录内，是可接受的写法。
        // 【为什么不能一律禁 `..`】插件可能拼路径时留下这种别名形态；
        // 只要最终没越界，拒掉就是无谓的严格。
        //
        // 返回的 File 保留原样（带 `..`），文件系统语义已正确；这里按
        // canonicalFile 比较，而不是比 path 字符串——后者会把
        // `assets/a/../b.png` 与 `assets/b.png` 判成不同，而它们是同一个文件。
        val r = root()
        val f = PluginFs.resolveUnder(r, "assets/a/../b.png")
        assertNotNull(f)
        assertEquals(
            File(r, "assets/b.png").canonicalPath,
            f!!.canonicalPath
        )
    }

    // ===== kindOf：ctx.assets 的类别标签 =====

    @Test
    fun kindOfClassifiesByExtension() {
        assertEquals("image", PluginFs.kindOf("a.png"))
        assertEquals("image", PluginFs.kindOf("A.JPEG")) // 大小写不敏感
        assertEquals("sticker", PluginFs.kindOf("a.tgs"))
        assertEquals("audio", PluginFs.kindOf("epiano_C4.mp3"))
        assertEquals("data", PluginFs.kindOf("template.json"))
        assertEquals("other", PluginFs.kindOf("plugin.js"))
        assertEquals("other", PluginFs.kindOf("noext"))
    }
}
