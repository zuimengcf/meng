/* SPDX-License-Identifier: LGPL-2.1-or-later */
package org.fcitx.fcitx5.android.data.theme

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 主题包里的 effects 新字段（pressTtl / palette / altPressShape）必须能解码，
 * 否则带新特效参数的 .meng 会整个主题解不开。
 */
class ThemeEffectDefDecodeTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun decodesPressTtlAndPalette() {
        val raw = """
        {
          "name": "MengMegumi",
          "isDark": false,
          "backgroundImage": null,
          "backgroundColor": -16777216,
          "barColor": -16777216,
          "keyboardColor": -16777216,
          "keyBackgroundColor": -16777216,
          "keyTextColor": -16777216,
          "candidateTextColor": -16777216,
          "candidateLabelColor": -16777216,
          "candidateCommentColor": -16777216,
          "altKeyBackgroundColor": -16777216,
          "altKeyTextColor": -16777216,
          "accentKeyBackgroundColor": -16777216,
          "accentKeyTextColor": -16777216,
          "keyPressHighlightColor": -16777216,
          "keyShadowColor": -16777216,
          "popupBackgroundColor": -16777216,
          "popupTextColor": -16777216,
          "spaceBarColor": -16777216,
          "dividerColor": -16777216,
          "clipboardEntryColor": -16777216,
          "genericActiveBackgroundColor": -16777216,
          "genericActiveForegroundColor": -16777216,
          "advanced": {
            "effects": {
              "megumi": {
                "mid": "#F2B8C9",
                "stroke": "#D96B8A",
                "particle": "petal",
                "pcolors": ["#F2B8C9"],
                "paths": [],
                "pressShape": "petal fullbloom",
                "altPressShape": "petal",
                "pressTtl": {"petal": 1450, "fullbloom": 730},
                "palette": {"main": "#C95E7E", "sub": "#F8D8E1", "deep": "#5E3A42"}
              }
            }
          }
        }
        """.trimIndent()

        val (theme, _) = json.decodeFromString(CustomThemeSerializer.WithMigrationStatus, raw)
        val adv = (theme as Theme.Custom).advanced!!
        val def = adv.effects.getValue("megumi")
        assertEquals("petal fullbloom", def.pressShape)
        assertEquals("petal", def.altPressShape)
        assertEquals(1450, def.pressTtl["petal"])
        assertEquals(730, def.pressTtl["fullbloom"])
        assertEquals("#C95E7E", def.palette["main"])
        // 没写 pressTtl 的形态走兜底常量
        assertEquals(900f, ThemeEffectDef.ttlOf(def.pressTtl, "ripple"))
        assertTrue(def.pressTtl.isNotEmpty())
    }
}
