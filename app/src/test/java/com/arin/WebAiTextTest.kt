package com.arin

import com.arin.webai.WebAiText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebAiTextTest {
    @Test fun addresses() {
        assertEquals("https://venice.ai", WebAiText.normalizeUrl(" venice.ai "))
        assertEquals("https://chat.example.com/x?y=1", WebAiText.normalizeUrl("https://chat.example.com/x?y=1"))
        assertEquals("http://localhost:3000", WebAiText.normalizeUrl("http://localhost:3000"))
        assertNull(WebAiText.normalizeUrl("not a site"))
        assertNull(WebAiText.normalizeUrl("javascript:alert(1)"))
        assertNull(WebAiText.normalizeUrl("ftp://x.com"))
        assertNull(WebAiText.normalizeUrl("hello"))
        assertEquals("venice.ai", WebAiText.host("https://www.venice.ai/chat"))
    }

    @Test fun shortTextIsOnePart() {
        val p = WebAiText.parts("notes.txt", "hello world")
        assertEquals(1, p.size)
        assertTrue(p[0].startsWith("[File: notes.txt]") && p[0].endsWith("hello world"))
    }

    @Test fun longTextSplitsWithClearPartLabelsAndLosesNothing() {
        val lines = (1..3000).joinToString("\n") { "line $it of the file" }
        val p = WebAiText.parts("big.txt", lines, max = 12_000)
        assertTrue(p.size > 1)
        p.forEach { assertTrue("part too long: ${it.length}", it.length <= 12_000) }
        assertTrue(p.first().contains("part 1 of ${p.size}") && p.first().contains("Don't answer yet"))
        assertTrue(p.last().contains("part ${p.size} of ${p.size}") && p.last().contains("now answer"))
        val rebuilt = p.joinToString("") { it.substringAfter("]\n") }
        assertEquals(lines, rebuilt)
    }

    @Test fun jsStringIsSafe() {
        val s = "a\"b\\c\nd</script><x> "
        val js = WebAiText.jsString(s)
        assertTrue(js.startsWith("\"") && js.endsWith("\""))
        assertTrue(!js.contains("</script>") && !js.contains("\n") && !js.contains(" "))
    }
}
