package org.fcitx.fcitx5.android.input

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class Emoji17FallbackInstrumentedTest {

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun sequenceLines() = instrumentation.targetContext.assets
        .open("emoji17/emoji17-sequences-17.txt")
        .bufferedReader()
        .use { it.readLines().map(String::trim).filter(String::isNotEmpty) }

    private fun asString(line: String): String {
        val codePoints = line.split(Regex("\\s+")).map { it.toInt(16) }.toIntArray()
        return String(codePoints, 0, codePoints.size)
    }

    @Test
    fun testEveryEmoji17SequenceGetsFallbackWithoutChangingText() {
        val context = instrumentation.targetContext
        val lines = sequenceLines()
        assertEquals(163, lines.size)
        lines.forEachIndexed { index, line ->
            val original = asString(line)
            val rendered = Emoji17Fallback.withFallback(context, original)
            assertEquals("Underlying text changed for sequence ${index + 1}", original, rendered.toString())
            assertEquals("Fallback span missing for sequence ${index + 1}", 1, Emoji17Fallback.fallbackSpanCount(rendered))
        }
    }

    @Test
    fun testLegacyEmojiAreReturnedUnchanged() {
        val original = "😀 👩‍💻 👨‍👩‍👧‍👦 👍🏽"
        val rendered = Emoji17Fallback.withFallback(instrumentation.targetContext, original)
        assertSame(original, rendered)
        assertEquals(0, Emoji17Fallback.fallbackSpanCount(rendered))
    }

    @Test
    fun testTextViewDisplaysNewSequenceButKeepsOriginalString() {
        val context = instrumentation.targetContext
        val original = asString(sequenceLines().first())
        var rendered: CharSequence? = null
        instrumentation.runOnMainSync {
            rendered = Emoji17TextView(context).apply { text = original }.text
        }
        assertEquals(original, rendered.toString())
        assertEquals(1, Emoji17Fallback.fallbackSpanCount(rendered))
    }
}
