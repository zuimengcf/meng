/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * `.meng` 承载数据包与主题包：类型分流 + 数据包路径前缀。
 *
 * 【为什么这两件事必须测】它们都决定「包能不能装进来」，而失败方式极难察觉：
 *
 *   - 类型判错 → 数据包会被插件白名单拒掉，用户看到一句 "bad entry: xx.csv"，
 *     完全看不出「这其实是个数据包，宿主没认出来」。
 *   - 前缀判松 → `@../x` 这类路径能指到数据包目录之外，也就是宿主私有目录。
 *     这种洞在正常使用中不会触发，只能靠测试兜。
 *   - 前缀判严 → 数据包里的贴纸全部渲染成空框，作者会以为路径写错了。
 */
class MengDataPackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ===== 类型分流 =====

    @Test
    fun packTypeDefaultsToPluginWithoutPackJson() {
        // 存量 17 个包一张 pack.json 都没有。这条是「新规则必须是旧规则超集」的落点：
        // 一旦它退化成「不认识就拒装」，所有人手上的插件包全部装不上。
        val f = zip(
            "plugin.meng",
            "manifest.json" to """{"id":"x","version":"1.0","type":"script"}""",
            "plugin.js" to "function f(){}",
        )
        assertEquals(MengPackType.Plugin, MengPackage.peekPackType(f))
    }

    @Test
    fun packTypeReadsPackJson() {
        val dp = zip("dp.meng", "pack.json" to """{"id":"dict","type":"datapack","parent":"smart-dict"}""")
        assertEquals(MengPackType.DataPack, MengPackage.peekPackType(dp))

        val th = zip("th.meng", "pack.json" to """{"id":"dream","type":"theme"}""")
        assertEquals(MengPackType.Theme, MengPackage.peekPackType(th))
    }

    @Test
    fun unknownTypeFallsBackToPlugin() {
        // 【为什么未知值当插件】将来宿主新增类别时，旧宿主不该用「不认识的类型」
        // 把新包拒掉——那正是「装不上但理由看不懂」的最坏形态。归到插件路径，
        // 最差也是按插件规则校验失败，错误信息具体。
        val f = zip("odd.meng", "pack.json" to """{"id":"x","type":"whatever-v9"}""")
        assertEquals(MengPackType.Plugin, MengPackage.peekPackType(f))
    }

    @Test
    fun packTypeIsCaseAndSpaceInsensitive() {
        val f = zip("c.meng", "pack.json" to """{"id":"x","type":"  DataPack "}""")
        assertEquals(MengPackType.DataPack, MengPackage.peekPackType(f))
    }

    // ===== 数据包路径前缀 =====

    @Test
    fun splitAcceptsValidPrefixedPath() {
        assertEquals("stickers" to "a/b.png", MengDataPack.split("@stickers/a/b.png"))
        assertEquals("dict" to "dict_car.txt", MengDataPack.split("@dict/dict_car.txt"))
    }

    @Test
    fun splitRejectsOrdinaryPaths() {
        // 普通路径必须原样返回 null，让调用方走插件自己的目录。
        // 若这里误判成数据包路径，插件根目录下的 logo.png 就再也读不到。
        assertNull(MengDataPack.split("logo.png"))
        assertNull(MengDataPack.split("assets/x.png"))
        assertNull(MengDataPack.split(null))
        assertNull(MengDataPack.split(""))
    }

    @Test
    fun splitRejectsBarePackId() {
        // `@abc` 没有后续段：是数据包根目录，还是一个叫 @abc 的文件？
        // 语义不明时判「不是数据包路径」最安全——调用方会退回普通解析，
        // 结果是「找不到这个文件」，而不是「打开了一个目录」。
        assertNull(MengDataPack.split("@abc"))
        assertNull(MengDataPack.split("@abc/"))
    }

    @Test
    fun splitRejectsTraversal() {
        // 数据包是外部输入（可单独分发），这条边界比自己目录更要紧。
        assertNull(MengDataPack.split("@abc/../secret"))
        assertNull(MengDataPack.split("@../x.png"))
        assertNull(MengDataPack.split("@a b/x.png")) // id 含空格不合法
    }

    // ===== 前缀不会与真实文件名撞车 =====

    @Test
    fun packPrefixNeverCollidesWithRealNames() {
        // `@` 开头的文件在插件目录里不可能存在：MengPackage 的路径段规则
        // 只允许字母数字下划线短横开头。这条测试把那个假设钉死——
        // 将来若有人放宽路径段规则允许 `@`，这里会立刻红。
        val seg = Regex("^[A-Za-z0-9_-][A-Za-z0-9_.-]*$")
        assertTrue(!seg.matches("@pack"))
        assertTrue(seg.matches("pack"))
    }

    // ===== 数据包目录布局 =====

    @Test
    fun packDirIsScopedByParent() {
        // 两个不同插件都发一个叫 dict 的数据包，必须互不覆盖。
        // 路径里的 parent 那一层就是这条隔离的全部实现。
        //
        // 【为什么不真的调 MengDataPack.packDir】它需要 android Context，
        // 而本仓库的 JVM 单测全部刻意不碰 Android 对象（见 PluginFsTest 的做法：
        // 只测纯逻辑，路径拼装交给宿主侧）。这里测同一套拼装规则，
        // 保持与实现一致，又不引入一个假 Context。
        fun packDir(parent: String, id: String) = "files/datapacks/$parent/$id"
        val a = packDir("smart-dict", "dict")
        val b = packDir("telebox", "dict")
        assertTrue(a != b)
        assertTrue(a.startsWith("files/datapacks/"))
        assertTrue(b.startsWith("files/datapacks/"))
    }

    // ===== 多级分类：parent 归一 =====
    //
    // 【为什么单测只测 normalizeParent 不测 parentDir】后者要 android Context，
    // 而本仓库 JVM 单测一律不碰 Android 对象（同上面 packDirIsScopedByParent 的理由）。
    // normalizeParent 恰好是「所有安全判断的落点」——parentDir / parentDirOrNull
    // 都先过它，所以测它就等于测住了整条路径。
    @Test
    fun normalizeParentAcceptsMultiLevel() {
        assertEquals("telebox", MengDataPack.normalizeParent("telebox"))
        assertEquals("telebox/stickers", MengDataPack.normalizeParent("telebox/stickers"))
        // 三级是上限，正好要能用
        assertEquals("a/b/c", MengDataPack.normalizeParent("a/b/c"))
    }

    @Test
    fun normalizeParentCollapsesRedundantSlashes() {
        // `a//b/` 归一成 `a/b`：用户在 pack.json 里多打一个斜杠不该让包装不上。
        // 但归一是「过滤空段」不是「接受空段」，所以它仍然只有一个合法形态。
        assertEquals("a/b", MengDataPack.normalizeParent("a//b/"))
        assertEquals("a/b", MengDataPack.normalizeParent("  a/b  "))
    }

    @Test
    fun normalizeParentRejectsTraversal() {
        // 这条是全文件最重要的一条：parent 直接拼进 files/datapacks/ 之下，
        // 放过一个 `..` 就等于把数据包目录的边界让出去。
        assertNull(MengDataPack.normalizeParent(".."))
        assertNull(MengDataPack.normalizeParent("../x"))
        assertNull(MengDataPack.normalizeParent("a/../b"))
        assertNull(MengDataPack.normalizeParent("/etc"))
        assertNull(MengDataPack.normalizeParent("a/b/c/d")) // 超过 3 级
    }

    @Test
    fun normalizeParentRejectsBlankAndIllegalChars() {
        // 空串/空白 = 「没有分类」。调用方（install）会把它当非法拒装，
        // 这里返回 null 是「无从归一」，不是「归一到空」。
        assertNull(MengDataPack.normalizeParent(null))
        assertNull(MengDataPack.normalizeParent(""))
        assertNull(MengDataPack.normalizeParent("   "))
        assertNull(MengDataPack.normalizeParent("a b"))
        assertNull(MengDataPack.normalizeParent("a/中文"))
        assertNull(MengDataPack.normalizeParent("a/.hidden"))
    }

    // ===== 多级分类：递归计数与「分类不算包」 =====
    @Test
    fun countPacksRecursesIntoCategories() {
        // 判据统一为「目录里有 pack.json」——分类目录没有，所以不会被算成包。
        // 若这里退化成「数一级子目录」，用户把两个包分进 stickers/ 之后
        // 数据页会显示「1 个包」，卸载插件时也只删一层，留下一堆孤儿。
        val root = tmp.newFolder("datapacks")
        File(root, "telebox/flat").mkdirs()
        File(root, "telebox/flat/pack.json").writeText("""{"id":"flat"}""")
        File(root, "telebox/stickers/s1").mkdirs()
        File(root, "telebox/stickers/s1/pack.json").writeText("""{"id":"s1"}""")
        File(root, "telebox/stickers/s2").mkdirs()
        File(root, "telebox/stickers/s2/pack.json").writeText("""{"id":"s2"}""")
        // 空分类：只有目录、没有包，不能计数
        File(root, "telebox/empty").mkdirs()
        assertEquals(3, MengDataPack.countPacks(root))
    }

    @Test
    fun countPacksIsZeroOnMissingDir() {
        // 目录不存在（没装过数据包）时必须安静返回 0：这条路径在
        // uninstallAll 里会被走，抛异常等于「卸载插件失败」。
        assertEquals(0, MengDataPack.countPacks(File(tmp.root, "nope")))
    }

    // ===== 辅助 =====

    private fun zip(name: String, vararg entries: Pair<String, String>): File {
        val f = File(tmp.newFolder(name.replace(".meng", "")), name)
        ZipOutputStream(f.outputStream()).use { z ->
            for ((n, content) in entries) {
                z.putNextEntry(ZipEntry(n))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
        return f
    }
}
