/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * `.meng` 包内多级目录的准入规则。
 *
 * 【为什么这份要紧】这条判定是「整包拒装」的开关——返回 false 的条目会让
 * `installFromFile` 直接 `return InstallResult(false)`，用户的包根本装不上，
 * 而错误信息只有一个条目名。反过来，判定太松就是路径穿越：包作者写
 * `assets/../../databases/x` 就能覆盖宿主自己的数据库。
 *
 * 所以这份测试两头都要钉：**合法的一律放行**（否则正规包装不上），
 * **可疑的一律拒绝**（否则攻击面洞开）。
 */
class MengPackageNestedTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun kind(name: String) = MengPackage.nestedKind(name)

    // ===== 合法路径：三个顶层目录，各自允许的扩展名 =====

    @Test
    fun assetsAcceptsEveryDeclaredExtension() {
        // assets 收素材：图片、动画贴纸、音效。少认一种，贴纸包就装不上。
        listOf("png", "jpg", "jpeg", "webp", "gif", "tgs", "mp3", "wav", "ogg", "m4a").forEach {
            assertEquals("assets/a.$it", "assets", kind("assets/a.$it"))
        }
    }

    @Test
    fun dataAcceptsEveryDeclaredExtension() {
        listOf("json", "txt", "csv", "tsv", "md", "lua", "yaml", "yml").forEach {
            assertEquals("assets/a.$it", "data", kind("data/a.$it"))
        }
    }

    @Test
    fun dictAcceptsOnlyTxt() {
        assertEquals("dict", kind("dict/poetry.txt"))
        // 词典只能是纯文本：进去别的格式，建库时会当二进制读成乱码，
        // 而那时已经装完了，用户只会看到「词典装了但搜不出东西」。
        assertNull(kind("dict/poetry.json"))
        assertNull(kind("dict/poetry.db"))
    }

    @Test
    fun upToThreeLevelsBelowTop() {
        // 总段数上限 4：assets/ + 最多两级子目录 + 文件名
        assertEquals("assets", kind("assets/s.png"))
        assertEquals("assets", kind("assets/a/s.png"))
        assertEquals("assets", kind("assets/a/b/s.png"))
        // 第五段开始拒收：路径越深，宿主的「这是素材」判断越站不住，
        // 而且给了包作者一棵几乎无限深的树，解包时全扫一遍并不便宜。
        assertNull(kind("assets/a/b/c/s.png"))
    }

    @Test
    fun extensionCheckIsCaseInsensitive() {
        assertEquals("assets", kind("assets/A.PNG"))
    }

    // ===== 非法：路径穿越与形状问题 =====

    @Test
    fun parentTraversalIsRejected() {
        // 这一组是整份测试的重点：每一条都指向插件目录之外。
        assertNull(kind("assets/../x.png"))
        assertNull(kind("assets/a/../../x.png"))
        assertNull(kind("../assets/x.png"))
        assertNull(kind("data/..%2f..%2fx.json")) // 编码形态也挡（%2f 不是合法段字符）
    }

    @Test
    fun absoluteAndEmptySegmentsAreRejected() {
        assertNull(kind("/assets/x.png"))
        assertNull(kind("assets//x.png")) // 空段
        assertNull(kind("assets/x.png/")) // 尾随斜杠（目录项走另一条判定）
    }

    @Test
    fun hiddenNamesAreRejected() {
        // `.hidden` 与 `..` 都靠「段首字符不能是点」挡下
        assertNull(kind("assets/.hidden.png"))
        assertNull(kind("assets/.x/y.png"))
    }

    @Test
    fun unknownTopDirectoryIsRejected() {
        // 只认三个有语义的顶层目录。放开任意目录名，宿主就再说不出
        // 「这是素材还是数据」，UI 分类与升级保值都无从下手。
        assertNull(kind("images/x.png"))
        assertNull(kind("docs/x.md"))
        assertNull(kind("assetsx/x.png"))
    }

    @Test
    fun wrongExtensionForTopIsRejected() {
        // 扩展名必须在「该目录」的清单里，不能借用别的目录
        assertNull(kind("assets/x.json"))
        assertNull(kind("data/x.png"))
        assertNull(kind("dict/x.png"))
    }

    @Test
    fun topLevelFileWithoutSubdirIsRejected() {
        // `assets/x.png` 至少两段；单段名走根目录平铺白名单，不走这条规则
        assertNull(kind("x.png"))
    }

    @Test
    fun overlongPathIsRejected() {
        val deep = "assets/" + "a".repeat(200) + ".png"
        assertNull(kind(deep))
    }

    // ===== 目录项（zip 里 `assets/` 这种）=====

    @Test
    fun directoryEntriesAreAllowed() {
        // 用命令行工具打包会写出目录项。不认它，正规 zip 反而装不上。
        assertTrue(MengPackage.nestedDirAllowed("assets/"))
        assertTrue(MengPackage.nestedDirAllowed("assets/a/"))
        assertTrue(MengPackage.nestedDirAllowed("dict/"))
    }

    @Test
    fun directoryEntriesOutsideWhitelistAreRejected() {
        assertFalse(MengPackage.nestedDirAllowed("images/"))
        assertFalse(MengPackage.nestedDirAllowed("assets/../"))
        assertFalse(MengPackage.nestedDirAllowed("assets/a/b/c/")) // 超深
        assertFalse(MengPackage.nestedDirAllowed("/"))
    }

    // ===== dstOf：写盘前的最后一道 =====

    @Test
    fun dstOfCreatesParentDirectories() {
        val root = tmp.newFolder("plug")
        val f = MengPackage.dstOf(root, "assets/a/b/s.png")
        // 父目录必须建好：不建的话 outputStream() 会抛 FileNotFoundException，
        // 错误信息只有一个文件名，看不出「多级目录才是原因」。
        assertTrue(f.parentFile!!.isDirectory)
        assertEquals(
            java.io.File(root, "assets/a/b/s.png").path,
            f.path
        )
    }

    @Test
    fun dstOfRejectsEscape() {
        val root = tmp.newFolder("plug2")
        // 正则已经挡过一轮，这里是纵深防御：符号链接/大小写折叠这类
        // 正则看不见的缝，靠 canonical 判定兜住。
        runCatching { MengPackage.dstOf(root, "../escape.txt") }
            .onSuccess { throw AssertionError("越界路径没有被拒绝: ${it.path}") }
    }

    @Test
    fun dstOfAcceptsRootLevelFile() {
        // 平铺条目同样走 dstOf（统一收口），根目录下的相对路径不能误判成越界
        val root = tmp.newFolder("plug3")
        val f = MengPackage.dstOf(root, "plugin.js")
        assertEquals(java.io.File(root, "plugin.js").path, f.path)
    }
}