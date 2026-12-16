/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 分享通道的媒体识别：只验「给定文件头字节，认成什么」。
 *
 * 【为什么值得单独写一份】这套判断是「视频能不能分享出去」的唯一开关。
 * 它错的时候，用户看到的是「不支持的图片格式」——一句话把人送去找错方向，
 * 因为问题根本不在格式，而在宿主认不出 mp4。而在真机上验证需要一条带视频的
 * 推文、能联网、并且愿意点一次分享；这里用字节数组就能定案。
 *
 * 【字节从哪来】不是凭空编的，是 curl 拉真实文件的前 16 字节抄下来的：
 *   MP4（Big Buck Bunny 样例）: 00 00 00 20 66 74 79 70 69 73 6f 6d ...
 *     → 偏移 4 是 "ftyp"，品牌 "isom"
 * 其余几个头部按各自格式规范构造（PNG/JPEG/GIF/WebP 的公开发布签名）。
 */
class PluginMediaSniffTest {

    private fun bytes(vararg v: Int): ByteArray = ByteArray(v.size) { v[it].toByte() }

    /** 把 4 个 ASCII 字符铺进数组，省得手写一堆十六进制 */
    private fun ascii(s: String): IntArray = s.map { it.code }.toIntArray()

    private fun mp4(brand: String): ByteArray {
        val b = ByteArray(16)
        b[0] = 0; b[1] = 0; b[2] = 0; b[3] = 0x20
        val f = ascii("ftyp")
        for (i in f.indices) b[4 + i] = f[i].toByte()
        val br = ascii(brand.padEnd(4).take(4))
        for (i in br.indices) b[8 + i] = br[i].toByte()
        return b
    }

    // ---------- 图片四种 ----------

    @Test
    fun `recognizes png`() {
        val b = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D)
        assertEquals("png", PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `recognizes jpeg`() {
        val b = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 0x4A, 0x46, 0x49, 0x46, 0, 1)
        assertEquals("jpg", PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `recognizes gif`() {
        val b = ByteArray(13)
        val h = ascii("GIF89a")
        for (i in h.indices) b[i] = h[i].toByte()
        assertEquals("gif", PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `recognizes webp`() {
        val b = ByteArray(16)
        val riff = ascii("RIFF")
        for (i in riff.indices) b[i] = riff[i].toByte()
        val webp = ascii("WEBP")
        for (i in webp.indices) b[8 + i] = webp[i].toByte()
        assertEquals("webp", PluginMediaSniff.sniffExt(b))
    }

    // ---------- 视频三类 ----------

    @Test
    fun `recognizes mp4 with isom brand`() {
        // 实测真实文件头：00 00 00 20 66 74 79 70 69 73 6f 6d
        val b = bytes(0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D)
        assertEquals("mp4", PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `recognizes mp4 with mp42 brand`() {
        assertEquals("mp4", PluginMediaSniff.sniffExt(mp4("mp42")))
    }

    @Test
    fun `recognizes mp4 with avc1 brand`() {
        // X 的 amplify_video 走 avc1
        assertEquals("mp4", PluginMediaSniff.sniffExt(mp4("avc1")))
    }

    @Test
    fun `recognizes quicktime mov`() {
        assertEquals("mov", PluginMediaSniff.sniffExt(mp4("qt  ")))
    }

    @Test
    fun `recognizes m4v`() {
        assertEquals("m4v", PluginMediaSniff.sniffExt(mp4("M4V ")))
    }

    @Test
    fun `recognizes webm`() {
        val b = bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x86, 0x81, 0x01, 0x42, 0xF7, 0x81)
        assertEquals("webm", PluginMediaSniff.sniffExt(b))
    }

    // ---------- 音频：mp3（ID3 头） ----------

    @Test
    fun `recognizes mp3 with id3 header`() {
        // 实测真实 mp3 文件头：49 44 33 04 00 00 00 00 00 23 54 53（ID3v2.4 + "TS"）
        val b = bytes(0x49, 0x44, 0x33, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x23, 0x54, 0x53)
        assertEquals("mp3", PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `id3 is not confused with jpeg`() {
        // ID3 以 49 44 33 开头，与 JPEG 的 FF D8 FF 无重叠；防误判回归
        val b = bytes(0x49, 0x44, 0x33, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x23, 0x54, 0x53)
        assertEquals("mp3", PluginMediaSniff.sniffExt(b))
    }

    // ---------- 反面：认不出必须是 null ----------

    @Test
    fun `returns null for text`() {
        val b = ByteArray(32) { 'a'.code.toByte() }
        assertNull(PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `returns null for json error page`() {
        val b = ByteArray(32) { ' '.code.toByte() }
        val j = ascii("{\"error\":")
        for (i in j.indices) b[i] = j[i].toByte()
        assertNull(PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `returns null when shorter than signature`() {
        // 只有 8 字节：不够 WebP 的 "WEBP" 也不够 mp4 的品牌
        val b = bytes(0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70)
        assertNull(PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `length parameter gates the check`() {
        // 数组本身够长，但有效长度只有 8 → 必须按 8 判，也就是认不出
        val b = mp4("isom")
        assertNull(PluginMediaSniff.sniffExt(b, 8))
        assertEquals("mp4", PluginMediaSniff.sniffExt(b, 12))
    }

    @Test
    fun `mp4 length prefix alone is not enough`() {
        /* 【这条是防回归的关键】
         * ISO BMFF 的前 4 字节是 box 长度（00 00 00 20），不是固定签名。
         * 如果哪天有人把判定简化成「看前 4 字节是不是 0」，这段会红。
         * 这里给一个「长度像 MP4、但偏移 4 不是 ftyp」的字节串，必须认不出。 */
        val b = bytes(0x00, 0x00, 0x00, 0x20, 0x00, 0x00, 0x00, 0x00, 0x69, 0x73, 0x6F, 0x6D)
        assertNull(PluginMediaSniff.sniffExt(b))
    }

    @Test
    fun `gif is not confused with mp4`() {
        val b = ByteArray(13)
        val h = ascii("GIF87a")
        for (i in h.indices) b[i] = h[i].toByte()
        assertEquals("gif", PluginMediaSniff.sniffExt(b))
    }

    // ---------- MIME ----------

    @Test
    fun `mime covers every extension sniff can return`() {
        // [关键] sniffExt 能返回的每个值，mimeOf 都要给出非兜底答案，
        // 否则分享 Intent 的 type 会退成 application/octet-stream，
        // 系统分享面板里就看不到相册/微信这类按类型过滤的 App。
        val exts = listOf("png", "jpg", "gif", "webp", "mp4", "m4v", "mov", "webm",
            "mp3", "aac", "m4a", "wav", "ogg", "oga", "flac")
        for (e in exts) {
            val m = PluginMediaSniff.mimeOf(e)
            assertEquals("扩展名 $e 的 MIME 不该是兜底值", false, m == "application/octet-stream")
        }
    }

    @Test
    fun `mime is case insensitive`() {
        assertEquals("image/png", PluginMediaSniff.mimeOf("PNG"))
        assertEquals("video/mp4", PluginMediaSniff.mimeOf("MP4"))
    }

    @Test
    fun `video mime is not image`() {
        // 视频的 type 若写成 image/*，系统会只弹图片类 App，用户以为「分享不支持视频」
        assertEquals("video/mp4", PluginMediaSniff.mimeOf("mp4"))
        assertEquals("video/quicktime", PluginMediaSniff.mimeOf("mov"))
        assertEquals("video/webm", PluginMediaSniff.mimeOf("webm"))
    }

    @Test
    fun `gif keeps gif mime rather than collapsing to jpeg`() {
        // GIF 是动图，按 jpg 分享出去在接收端就变成静止图
        assertEquals("image/gif", PluginMediaSniff.mimeOf("gif"))
    }

    // ---------- 一致性：sniff 出来的扩展名必须能被 mimeOf 认 ----------

    @Test
    fun `roundtrip sniff then mime`() {
        val samples = listOf(
            bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 0x0D),
            bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 0x10, 0x4A, 0x46, 0x49, 0x46, 0, 1),
            mp4("isom"),
            mp4("qt  "),
            bytes(0x1A, 0x45, 0xDF, 0xA3, 0x9F, 0x42, 0x86, 0x81, 0x01, 0x42, 0xF7, 0x81)
        )
        for (b in samples) {
            val ext = PluginMediaSniff.sniffExt(b)
            assertEquals("这段字节应认得出来", true, ext != null)
            val mime = PluginMediaSniff.mimeOf(ext!!)
            assertEquals("$ext 应映射到具体 MIME", true, mime != "application/octet-stream")
        }
    }
}