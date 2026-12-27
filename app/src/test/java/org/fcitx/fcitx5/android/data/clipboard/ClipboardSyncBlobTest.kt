/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.clipboard

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/**
 * 内容寻址图片（blob）：哈希校验、旧格式字节不变、快照引用集。
 *
 * 【重新写过一次】旧版还测了 blob/1 的能力协商与 ClipboardSyncDelta 清单对比，
 * 但那些类已经随「剪贴板同步引擎」一起删了（ClipboardSyncCapabilities /
 * ClipboardSyncWireRequest / ClipboardSyncDelta 不在源码里）。留着只会编译不过，
 * 于是只保留对**现存代码**的断言——全部围绕 ClipboardImageBlobs 与
 * 那条「imageSha256 为 null 时永不编码」的向后兼容红线。
 */
class ClipboardSyncBlobTest {
    private val inventoryJson = Json { encodeDefaults = true }
    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1, 2, 3)
    private val pngSha = ClipboardImageBlobs.sha256Hex(png)

    private fun entry(sha: String? = null) = SyncEntry(
        syncId = "a", text = "图片", pinned = false, timestamp = 1,
        type = "image/png", sensitive = false, deleted = false,
        updatedAt = 2, deviceId = "d", imageSha256 = sha,
    )

    @Test fun nullHashIsNeverEncodedSoLegacyInventoriesMatch() {
        val s = inventoryJson.encodeToString(entry())
        assertFalse(s.contains("imageSha256"))
        val op = ClipboardOplog.EntryOp("t", false, 1, "image/png", false, false)
        assertFalse(inventoryJson.encodeToString(op).contains("imageSha256"))
    }

    @Test fun hashIs64LowerHex() {
        assertEquals(64, pngSha.length)
        assertTrue(ClipboardImageBlobs.isSha256(pngSha))
        assertFalse(ClipboardImageBlobs.isSha256(pngSha.uppercase()))
        assertFalse(ClipboardImageBlobs.isSha256(pngSha.dropLast(1)))
        assertFalse(ClipboardImageBlobs.isSha256(null))
        assertFalse(ClipboardImageBlobs.isSha256("z".repeat(64)))
    }

    @Test fun storeVerifiesHashAndFindsByName() {
        val dir = Files.createTempDirectory("blobs").toFile()
        val f = ClipboardImageBlobs.store(dir, pngSha, png, "image/png")
        assertEquals("$pngSha.png", f.name)
        assertEquals(f.absolutePath, ClipboardImageBlobs.find(dir, pngSha)?.absolutePath)
        assertNull(ClipboardImageBlobs.find(dir, "0".repeat(64)))
        try {
            ClipboardImageBlobs.store(dir, "0".repeat(64), png, "image/png")
            fail("hash mismatch accepted")
        } catch (e: IllegalArgumentException) {
            // 预期：内容与哈希不符必须直接拒
        }
        assertEquals(1, dir.listFiles()!!.size) // 没留临时文件
    }

    @Test fun tamperedFileIsNotReturned() {
        val dir = Files.createTempDirectory("blobs").toFile()
        File(dir, "$pngSha.png").writeBytes(byteArrayOf(1, 2, 3))
        assertNull(ClipboardImageBlobs.find(dir, pngSha))
    }

    @Test fun inlineHashMatchesFileHash() {
        val b64 = Base64.getEncoder().encodeToString(png)
        assertEquals(pngSha, ClipboardImageBlobs.sha256OfBase64(b64, "history/x"))
        assertEquals(pngSha, ClipboardImageBlobs.sha256OfBase64(b64, "history/x")) // 走缓存那条
        assertNull(ClipboardImageBlobs.sha256OfBase64("!!not base64!!"))
        val dir = Files.createTempDirectory("blobs").toFile()
        assertEquals(pngSha, ClipboardImageBlobs.sha256OfFile(File(dir, "x.png").apply { writeBytes(png) }))
    }

    @Test fun referencedHashesSkipDeletedAndBadHashes() {
        val p = ClipboardSyncPacket(
            deviceId = "h",
            entries = listOf(
                entry(pngSha),
                entry("bad").copy(syncId = "b"),
                entry(pngSha.reversed()).copy(syncId = "c", deleted = true),
            ),
            history = listOf(
                SyncRevision("history/1", "a", 1, "history/1", "HISTORY_ENTRY",
                    ClipboardOplog.EntryOp("", false, 1, "image/png", false, false,
                        imageSha256 = pngSha.reversed()))
            ),
        )
        assertEquals(setOf(pngSha, pngSha.reversed()), ClipboardImageBlobs.referencedHashes(p))
    }

    @Test fun extensionFollowsMime() {
        assertEquals("png", ClipboardImageBlobs.extensionFor("image/png"))
        assertEquals("jpg", ClipboardImageBlobs.extensionFor("image/jpeg"))
        assertEquals("webp", ClipboardImageBlobs.extensionFor("image/webp"))
        assertEquals("gif", ClipboardImageBlobs.extensionFor("image/gif"))
        assertEquals("png", ClipboardImageBlobs.extensionFor("unknown/thing"))
    }
}
