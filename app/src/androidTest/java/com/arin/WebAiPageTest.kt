package com.arin

import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.webai.PageJs
import com.arin.webai.WebAiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The Web AI 📎 button inside Android's real WebView: a file reaches (1) a site's own upload field, (2) a chat box that
 * takes pasted files, and (3) a text-only site gets the text instead — and nothing is ever sent by itself.
 */
@RunWith(AndroidJUnit4::class)
class WebAiPageTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private suspend fun page(html: String): WebView = withContext(Dispatchers.Main) {
        val w = WebView(ctx).apply { settings.javaScriptEnabled = true; settings.domStorageEnabled = true }
        w.loadDataWithBaseURL("https://chat.example.test/", html, "text/html", "utf-8", null)
        repeat(100) { if (PageJs.eval(w, "document.readyState") == "complete") return@withContext w; delay(100) }
        w
    }

    private val bytes = ByteArray(5_000) { (it % 251).toByte() }

    @Test fun fileGoesToTheSitesOwnUploadField() = runBlocking(Dispatchers.Main) {
        val w = page("""<html><body><textarea></textarea>
            <input type="file" style="display:none" onchange="window.got=this.files[0].name+':'+this.files[0].size+':'+this.files[0].type">
            </body></html>""")
        assertEquals("input", PageJs.giveFile(w, bytes, "report.pdf", "application/pdf"))
        assertEquals("report.pdf:5000:application/pdf", PageJs.eval(w, "String(window.got)"))
        w.destroy()
    }

    @Test fun filePastedIntoAChatBoxThatTakesFiles() = runBlocking(Dispatchers.Main) {
        val w = page("""<html><body><div id="box" contenteditable="true" style="width:300px;height:80px"></div>
            <script>document.getElementById('box').addEventListener('paste', function(e){
              var f = e.clipboardData && e.clipboardData.files[0]; if (f) { e.preventDefault(); window.got = f.name + ':' + f.size; } });</script>
            </body></html>""")
        assertEquals("pasted", PageJs.giveFile(w, bytes, "photo.png", "image/png"))
        assertEquals("photo.png:5000", PageJs.eval(w, "String(window.got)"))
        w.destroy()
    }

    @Test fun textOnlySiteGetsTheTextAndNothingIsSent() = runBlocking(Dispatchers.Main) {
        val w = page("""<html><body><form onsubmit="window.sent=1;return false"><textarea id="t" style="width:300px;height:80px"></textarea>
            <button>Send</button></form></body></html>""")
        assertEquals("ignored", PageJs.giveFile(w, bytes, "app.zip", "application/zip"))
        val part = WebAiText.parts("notes.txt", "line one\nline \"two\" </script>")[0]
        assertEquals("ok", PageJs.insertText(w, part))
        val v = PageJs.eval(w, "document.getElementById('t').value")
        assertTrue(v, v.contains("[File: notes.txt]") && v.contains("line one") && v.contains("/script>"))
        assertEquals("nothing was sent by itself", "undefined", PageJs.eval(w, "String(window.sent)"))
        w.destroy()
    }
}
