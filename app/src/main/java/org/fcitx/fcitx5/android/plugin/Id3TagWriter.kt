/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

import java.io.File

/**
 * 往 mp3 文件里写 ID3v2.3 标签（歌名/歌手/专辑）。
 *
 * ## 为什么自己写
 *
 * 下载回来的运营商 mp3 多数已经带 ID3v2（网易的 CDN 文件开头就是 `ID3`），
 * 但标签里往往是空歌名或英文别名——接收方在聊天里看到的就是一串乱码。
 * 依赖库（jaudiotagger 等）要给 APK 多塞 1MB 以上，而这里只需要写
 * 四个文本帧，几十行就够。
 *
 * ## 只支持 mp3
 *
 * FLAC 的元数据是另一种容器（VORBIS_COMMENT 块），不做。ext 不是 mp3 时
 * 直接返回 false，调用方照常分享。
 *
 * ## 幂等
 *
 * 写入前会先跳过文件里已有的 ID3v2 标签（按头部大小字段），再拼新的标签头。
 * 同一文件反复调用不会堆出一串标签。
 */
object Id3TagWriter {

    /** 要写入的元数据；空串字段跳过 */
    data class Meta(
        val title: String = "",
        val artist: String = "",
        val album: String = "",
    ) {
        val isEmpty: Boolean
            get() = title.isBlank() && artist.isBlank() && album.isBlank()
    }

    /**
     * 给 [file] 写入 ID3v2.3 标签。成功返回 true。
     *
     * 写失败（磁盘满、只读等）时文件保持原样，返回 false——标签是锦上添花，
     * 不能让「分享一首歌」因为写标签失败而整个失败。
     */
    fun apply(file: File, meta: Meta?): Boolean {
        if (meta == null || meta.isEmpty) return false
        if (!file.isFile || file.extension.lowercase() != "mp3") return false
        return runCatching {
            val bytes = file.readBytes()
            val audioStart = skipId3v2(bytes)
            val frames = ArrayList<ByteArray>(4)
            if (meta.title.isNotBlank()) frames.add(frame("TIT2", textBody(meta.title)))
            if (meta.artist.isNotBlank()) {
                frames.add(frame("TPE1", textBody(meta.artist)))
                // TPE2 = 专辑艺术家。多数播放器按它归组，歌手字段填上它
                // 才能在「艺术家」列表里正确归到一起。
                frames.add(frame("TPE2", textBody(meta.artist)))
            }
            if (meta.album.isNotBlank()) frames.add(frame("TALB", textBody(meta.album)))
            if (frames.isEmpty()) return@runCatching false
            var bodySize = 0
            for (f in frames) bodySize += f.size
            val out = ByteArray(10 + bodySize + (bytes.size - audioStart))
            // ── ID3v2 头：10 字节 ──
            out[0] = 'I'.code.toByte()
            out[1] = 'D'.code.toByte()
            out[2] = '3'.code.toByte()
            out[3] = 3.toByte()  // 版本 2.3（兼容性最好：2.4 的 synchsafe 帧长不少老播放器不认）
            out[4] = 0.toByte()
            out[5] = 0.toByte()  // flags：不设 unsynchronisation / extended header
            // 标签大小用 synchsafe 整数（每字节最低 7 位有效）
            out[6] = ((bodySize shr 21) and 0x7F).toByte()
            out[7] = ((bodySize shr 14) and 0x7F).toByte()
            out[8] = ((bodySize shr 7) and 0x7F).toByte()
            out[9] = (bodySize and 0x7F).toByte()
            var p = 10
            for (f in frames) {
                System.arraycopy(f, 0, out, p, f.size)
                p += f.size
            }
            System.arraycopy(bytes, audioStart, out, p, bytes.size - audioStart)

            val tmp = File(file.parentFile, file.name + ".id3tmp")
            tmp.writeBytes(out)
            if (!tmp.renameTo(file)) {
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.delete()
                    return@runCatching false
                }
            }
            true
        }.getOrDefault(false)
    }

    /** 跳过错过的 ID3v2 标签，返回音频数据起点；没有标签返回 0 */
    private fun skipId3v2(b: ByteArray): Int {
        if (b.size < 10) return 0
        if (b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) return 0
        val flags = b[5].toInt() and 0xFF
        val size = ((b[6].toInt() and 0x7F) shl 21) or
            ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or
            (b[9].toInt() and 0x7F)
        var total = 10 + size
        // 0x10 = 带 footer（v2.4），再占 10 字节
        if (flags and 0x10 != 0) total += 10
        return if (total in 0..b.size) total else b.size
    }

    /** 文本帧内容：编码字节 0x01（UTF-16 带 BOM）+ FF FE + UTF-16LE */
    private fun textBody(s: String): ByteArray {
        val text = s.toByteArray(Charsets.UTF_16LE)
        val out = ByteArray(3 + text.size)
        out[0] = 0x01.toByte()
        out[1] = 0xFF.toByte()
        out[2] = 0xFE.toByte()
        System.arraycopy(text, 0, out, 3, text.size)
        return out
    }

    /** 一个帧：4 字节 ID + 4 字节大端长度（v2.3 是普通整数）+ 2 字节 flags + 内容 */
    private fun frame(id: String, body: ByteArray): ByteArray {
        val out = ByteArray(10 + body.size)
        val idb = id.toByteArray(Charsets.US_ASCII)
        System.arraycopy(idb, 0, out, 0, 4)
        out[4] = ((body.size shr 24) and 0xFF).toByte()
        out[5] = ((body.size shr 16) and 0xFF).toByte()
        out[6] = ((body.size shr 8) and 0xFF).toByte()
        out[7] = (body.size and 0xFF).toByte()
        out[8] = 0.toByte()
        out[9] = 0.toByte()
        System.arraycopy(body, 0, out, 10, body.size)
        return out
    }
}
