package org.fcitx.fcitx5.android.input

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Emoji17SequenceTrieTest {

    private fun sequenceData(): List<IntArray> {
        val asset = File("src/main/assets/emoji17/emoji17-sequences-17.txt")
        assertTrue("Unicode 17 sequence asset missing: ${asset.absolutePath}", asset.isFile)
        return asset.readLines()
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { line -> line.split(Regex("\\s+")).map { it.toInt(16) }.toIntArray() }
    }

    private fun asString(codePoints: IntArray) = String(codePoints, 0, codePoints.size)

    @Test
    fun matchesEveryEmoji17SequenceAndNoOldEmoji() {
        val sequences = sequenceData()
        assertEquals("Expected the complete Unicode 17 addition set", 163, sequences.size)
        assertEquals("Sequence asset must not contain duplicates", sequences.size, sequences.map(::asString).toSet().size)

        val trie = Emoji17Fallback.SequenceTrie(sequences)
        sequences.forEachIndexed { index, codePoints ->
            val text = asString(codePoints)
            val matches = trie.findMatches(text)
            assertEquals("Sequence ${index + 1} did not yield one match", 1, matches.size)
            assertEquals(0, matches.single().first)
            assertEquals(text.length - 1, matches.single().last)
        }

        listOf("😀", "👩‍💻", "👨‍👩‍👧‍👦", "👍🏽").forEach { oldEmoji ->
            assertTrue("Legacy emoji unexpectedly matched: $oldEmoji", trie.findMatches(oldEmoji).isEmpty())
        }
    }

    @Test
    fun matchesOnlyNewSequenceInsideSurroundingText() {
        val first = asString(sequenceData().first())
        val trie = Emoji17Fallback.SequenceTrie(sequenceData())
        val text = "A${first}B"
        val match = trie.findMatches(text).single()
        assertEquals(1, match.first)
        assertEquals(1 + first.length, match.last + 1)
    }

    /**
     * 面板里实际摆出来的 Emoji 17 条目必须全部落在回退字体的覆盖范围内。
     *
     * 两者是两份独立维护的数据：`PickerData` 决定用户能点到什么，
     * `emoji17-sequences-17.txt` 决定渲染层能画出什么。任何一边漏了，
     * 用户要么点不到，要么点到了显示成方块。
     */
    @Test
    fun everyPickerEmoji17EntryIsRenderable() {
        val pickerFile = File("src/main/java/org/fcitx/fcitx5/android/input/picker/PickerData.kt")
        assertTrue("PickerData.kt missing: ${pickerFile.absolutePath}", pickerFile.isFile)
        val pickerSource = pickerFile.readText()

        // Emoji 17.0 新增且属于「无肤色基础形式」的条目（可长期摆在面板里，
        // 带肤色变体由长按浮窗按需生成，不写死在面板数据里）。
        val expected = listOf(
            "🫪",      // U+1FAEA distorted face
            "🫯",      // U+1FAEF fight cloud
            "🫈",      // U+1FAC8 hairy creature
            "🫍",      // U+1FACD orca
            "🛘",      // U+1F6D8 landslide
            "🪊",      // U+1FA8A trombone
            "🪎",      // U+1FA8E treasure chest
            "🧑‍🩰",    // U+1F9D1 U+200D U+1FA70 ballet dancer
        )

        val renderable = sequenceData().map(::asString).toSet()
        expected.forEach { emoji ->
            assertTrue("Emoji 17 picker entry not present in PickerData: $emoji", emoji in pickerSource)
            assertTrue("Emoji 17 picker entry has no fallback glyph: $emoji", emoji in renderable)
        }
    }
}
