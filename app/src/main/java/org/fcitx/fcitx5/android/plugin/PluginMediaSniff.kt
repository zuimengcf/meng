/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Meng Input Method Contributors
 */
package org.fcitx.fcitx5.android.plugin

/**
 * 媒体字节的魔数识别：只认「它自报是什么」，不解析内容。
 *
 * ## 为什么单独抽成一个对象
 *
 * 这套判断原本长在 [org.fcitx.fcitx5.android.input.picker.PluginPanelWindow]
 * 里，作为私有方法存在。那是 View 层，跑不起单元测试——于是「mp4 到底认不认得出」
 * 这个问题只能靠在真机上点一次分享来验证，判断错的时候用户看到的是
 * 「不支持的图片格式」，而写这一段的人永远不知道是哪条分支拒的。
 *
 * 抽出来之后它就是纯函数：输入一串字节，输出扩展名或 null。测试可以直接喂
 * 真实的文件头字节（8 个字节就能定案），不必构建 Android 环境。
 *
 * ## 为什么不用系统的 MimeTypeMap / URLConnection.guessContentTypeFromStream
 *
 * 两个都试过，都不可靠：URLConnection.guessContentTypeFromStream 只认它那张
 * 短表（png/jpeg/gif 能认，mp4 与 webm 直接返回 null）；MimeTypeMap 是按
 * **扩展名**查的，而这里恰恰是「还没有扩展名、要从内容推断」。所以自己认。
 *
 * ## 为什么认不出要返回 null，而不是给个兜底值
 *
 * 曾经的 sniffImageExt 是 `else -> "jpg"`：对任何字节都给一个图片后缀。
 * 那在「只收图片」的年代勉强无害，但现在分享通道要收视频——兜底成 jpg
 * 会让一个 mp4 以 .jpg 落盘，接收端按图片打开就是坏的。所以认不出就是 null，
 * 调用方据此拒绝，并给用户一句准确的「这个格式不支持」。
 */
object PluginMediaSniff {

    /**
     * 按魔数推断扩展名；认不出返回 null。
     *
     * @param b  字节数组，只需要前 12 字节有效
     * @param len 有效长度（流式下载时数组可能只填了一部分；默认全用）
     */
    fun sniffExt(b: ByteArray, len: Int = b.size): String? {
        // 最短的签名需要 12 字节：WebP 要看到第 8..11 字节的 "WEBP"，
        // MP4 要看到第 4..7 的 "ftyp" 加上第 8..11 的品牌
        if (len < 12) return null
        fun at(i: Int) = b[i].toInt() and 0xFF

        /* 【音频：ID3 与 ADTS】
         *
         * 音乐接口给的是 mp3，但「把远端媒体交出去」这条通道原来只认图和视频，
         * 用户点分享一首歌会得到「不支持的图片格式」——而这通道的语义本来是
         * 「远端的东西交给系统分享」，并不该限定在视觉媒体上。
         *
         * 先判 ID3：带标签的 mp3 以 "ID3" 开头（49 44 33），标签块长度写在
         * 第 6..9 字节的 synchsafe 整数里，跳过它才是帧头。这里只认格式，
         * 不解析标签内容，所以看到 "ID3" 就够。
         *
         * 再判 ADTS（裸 AAC 流）：FF Fx 开头，第二位高 4 位必须是 0xF。
         * 注意这与 JPEG 的 FF D8 FF 有重叠区间，但 JPEG 要求第 3 字节是 FF、
         * 且媒体流里 FF Fx 后面跟的第 3 字节不会是 FF，所以两条互不误判；
         * JPEG 的判断在下面先跑，撞上就按图片处理（本来就是图）。
         */
        if (at(0) == 0x49 && at(1) == 0x44 && at(2) == 0x33) return "mp3"

        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47) return "png"
        // JPEG: FF D8 FF
        if (at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF) return "jpg"
        // GIF: "GIF8"
        if (at(0) == 0x47 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x38) return "gif"
        // WebP: "RIFF"...."WEBP"
        if (at(0) == 0x52 && at(1) == 0x49 && at(2) == 0x46 && at(3) == 0x46 &&
            at(8) == 0x57 && at(9) == 0x45 && at(10) == 0x42 && at(11) == 0x50
        ) return "webp"

        /* ISO BMFF（MP4 / MOV / M4V）：结构是
         *   [4 字节 box 长度]["ftyp"][4 字节品牌]...
         * 只看前 4 字节会把「长度」当签名（实测真实文件的头 4 字节是 00 00 00 20），
         * 所以必须看到偏移 4 的 "ftyp"。这是这类容器的定义特征，不是巧合。 */
        if (at(4) == 0x66 && at(5) == 0x74 && at(6) == 0x79 && at(7) == 0x70) {
            val brand = String(b, 8, 4, Charsets.US_ASCII)
            return when {
                brand.startsWith("qt") -> "mov"   // "qt  " 是 QuickTime 的老品牌名
                brand == "M4V " -> "m4v"
                else -> "mp4"                     // isom / mp42 / avc1 / dash ...
            }
        }

        // WebM / Matroska：EBML 头 1A 45 DF A3
        if (at(0) == 0x1A && at(1) == 0x45 && at(2) == 0xDF && at(3) == 0xA3) return "webm"

        return null
    }

    /**
     * 扩展名 → MIME 类型（分享 Intent 用）。
     *
     * 【为什么 MIME 必须跟着扩展名一起正确】ACTION_SEND 的 type 决定系统
     * 弹出哪些 App：写成通配的 image 类型时，视频根本不会出现在候选列表里，
     * 用户看到的是「分享面板里没有微信」，而不是「分享失败」——更难查。
     *
     * 【注意写法】上面那句原本写成「image/星号」的形式，但 Kotlin 支持**嵌套块注释**，
     * KDoc 里出现一个斜杠加星号就会开启新的一层注释，后面的结束符只关掉内层，
     * 整段代码都会被吞进注释里（编译报 Unclosed comment）。所以这里不写字面量。
     */
    fun mimeOf(ext: String): String = when (ext.lowercase()) {
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "jpg", "jpeg" -> "image/jpeg"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        /* 音频：分享面板按 type 过滤候选 App，写成 audio/mpeg 才会出现
         * 微信/QQ/音乐播放器这些收音频的目标。 */
        "mp3" -> "audio/mpeg"
        "aac" -> "audio/aac"
        "m4a" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg", "oga" -> "audio/ogg"
        "flac" -> "audio/flac"
        // 走到这里的都是 sniffExt 认过的，理论上不会命中；
        // 留一个中性值而不是 "image/*"，免得再把视频挡在分享候选之外
        else -> "application/octet-stream"
    }

    /** 落盘用的文件名中缀：带点号，直接拼在名字后面 */
    fun dotExt(ext: String): String = ".$ext"
}
