/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2021-2023 Fcitx5 for Android Contributors
 */
package org.fcitx.fcitx5.android.utils

import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement

/**
 * Add information to the decoding result
 */
class NostalgicSerializer<T, U>(
    private val serializer: KSerializer<T>,
    private val f: (JsonElement) -> U
) : KSerializer<Pair<T, U>> {
    override fun deserialize(decoder: Decoder): Pair<T, U> {
        val json = (decoder as JsonDecoder).decodeJsonElement()
        // 用外层解码器的 Json 实例（尊重调用方的 ignoreUnknownKeys 等配置）；
        // 之前写的 Json.xxx 会落回默认实例，主题包加字段就解不开。
        val j = (decoder as JsonDecoder).json
        return j.decodeFromJsonElement(serializer, json) to f(json)
    }

    override val descriptor: SerialDescriptor = serializer.descriptor

    override fun serialize(encoder: Encoder, value: Pair<T, U>) {
        serializer.serialize(encoder, value.first)
    }
}