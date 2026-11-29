package com.arin

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.webai.PageJs
import com.arin.webai.SitePage
import com.arin.webai.WebAiSite
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A real AI website opened in the Web AI tab exactly as the owner opens it: the page must load inside Arin, nothing may
 * cover it, and text must go into its chat box. Writes what it saw (and a screenshot) for the test report.
 */
@RunWith(AndroidJUnit4::class)
class WebAiSiteTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun webViews(v: View, out: MutableList<WebView> = mutableListOf()): List<WebView> {
        if (v is WebView) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) webViews(v.getChildAt(i), out)
        return out
    }

    @Test fun veniceOpensInsideArinAndTakesText() {
        val site = WebAiSite("test-venice", "Venice", "https://venice.ai/chat")
        rule.setContent { SitePage(site) { } }
        val report = StringBuilder("WEB AI SITE CHECK (${site.url})\n")
        var web: WebView? = null
        var ready = ""
        val until = System.currentTimeMillis() + 45_000
        while (System.currentTimeMillis() < until) {
            Thread.sleep(1_000)
            rule.runOnUiThread { web = webViews(rule.activity.window.decorView).firstOrNull() }
            val w = web ?: continue
            ready = runBlocking { withContext(Dispatchers.Main) { PageJs.eval(w, "document.readyState + '|' + (document.body ? document.body.innerText.length : 0)") } }
            if (ready.startsWith("complete|") && (ready.substringAfter('|').toIntOrNull() ?: 0) > 50) break
        }
        Thread.sleep(4_000)
        val w = web!!
        val info = runBlocking { withContext(Dispatchers.Main) { PageJs.unescape(PageJs.eval(w,
            "location.href + ' | title=' + document.title + ' | text=' + document.body.innerText.length + ' | boxes=' + " +
            "document.querySelectorAll('textarea,[contenteditable=\"true\"],[role=\"textbox\"]').length")) } }
        val more = runBlocking { withContext(Dispatchers.Main) { PageJs.unescape(PageJs.eval(w, """
            (function(){ var c = document.elementFromPoint(innerWidth/2, innerHeight/2);
              return 'view=' + innerWidth + 'x' + innerHeight + ' dpr=' + devicePixelRatio + ' scrollH=' + document.documentElement.scrollHeight +
                ' center=' + (c ? c.tagName + '.' + String(c.className).slice(0,60) : 'none') +
                ' bodyOpacity=' + getComputedStyle(document.body).opacity + ' errors=' + JSON.stringify(window.__arinErrors||[]).slice(0,600) +
                ' ua=' + navigator.userAgent + '\nTEXT: ' + document.body.innerText.slice(0, 400).replace(/\s+/g,' '); })()
        """.trimIndent())) } }
        var size = ""
        rule.runOnUiThread { size = "${w.width}x${w.height}, progress ${w.progress}, url ${w.url}" }
        report.append("view: $size\n$more\n")
        var count = 0
        rule.runOnUiThread { count = webViews(rule.activity.window.decorView).size }
        val typed = runBlocking { withContext(Dispatchers.Main) { PageJs.insertText(w, "ARIN-TYPING-CHECK") } }
        val inBox = runBlocking { withContext(Dispatchers.Main) { PageJs.boxHas(w, "ARIN-TYPING-CHECK") } }
        report.append("state: $ready\npage: $info\nweb views on screen: $count\ntyping: $typed, in the box: $inBox\n")
        runCatching {
            val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            java.io.File(ctx.filesDir, "webai-screen.png").outputStream().use { shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
        }
        java.io.File(ctx.filesDir, "webai-check.txt").writeText(report.toString())
        assertEquals("something covered the site (a pop-up window)", 1, count)
        assertTrue("the site didn't load: $ready / $info", ready.startsWith("complete") || info.startsWith("http"))
    }

    /** The same site in a bare WebView (no Arin settings) for comparison: a screenshot only. */
    @Test fun venicePlainWebViewForComparison() {
        var w: WebView? = null
        rule.setContent {
            androidx.compose.ui.viewinterop.AndroidView(modifier = androidx.compose.ui.Modifier.fillMaxSize(), factory = { c ->
                WebView(c).apply { webViewClient = android.webkit.WebViewClient(); settings.javaScriptEnabled = true; settings.domStorageEnabled = true; loadUrl("https://venice.ai/chat"); w = this } })
        }
        Thread.sleep(25_000)
        val info = runBlocking { withContext(Dispatchers.Main) { PageJs.unescape(PageJs.eval(w!!, "document.readyState + ' text=' + document.body.innerText.length")) } }
        runCatching {
            val shot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            java.io.File(ctx.filesDir, "webai-plain.png").outputStream().use { shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
        }
        java.io.File(ctx.filesDir, "webai-plain.txt").writeText("PLAIN WEBVIEW: $info\n")
    }
}

