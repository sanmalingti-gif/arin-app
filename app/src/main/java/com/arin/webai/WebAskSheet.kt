package com.arin.webai

import android.webkit.WebView
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * ARIN-PROTECTED: web-ask — the sheet for the main model's request to a Web AI site. The request is typed into the
 * site's chat box; the OWNER taps the site's send button (Arin never does), and the OWNER taps "Use this answer" (only
 * then is the page read). Swiping it away or "Close" brings no answer back.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebAskSheet(p: WebAsk.Pending) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var web by remember { mutableStateOf<WebView?>(null) }
    var stage by remember { mutableStateOf("Opening ${p.site.name}…") }
    var ready by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    val snippet = remember(p) { p.request.replace(Regex("\\s+"), " ").trim().let { it.takeLast(minOf(50, it.length)) } }
    val hooks = remember {
        SiteHooks(
            progress = { if (it >= 100) loaded = true },
            title = { },
            chooser = { cb, _ -> cb.onReceiveValue(null); Toast.makeText(ctx, "Attach files on the Web AI tab; here only the request goes.", Toast.LENGTH_LONG).show(); true },
            mic = { it.deny() },
            download = { w, url, ua, disp, mime, cookies -> scope.launch { download(ctx, w, url, ua, disp, mime, cookies) } },
            openWindow = { pw -> runCatching { pw.destroy() } },
            closeWindow = { },
        )
    }

    // Type the request in once the page is ready, then wait for the owner to send it and for the site to answer.
    LaunchedEffect(p, loaded) {
        val w = web ?: return@LaunchedEffect
        if (!loaded) return@LaunchedEffect
        stage = "Typing the request into ${p.site.name}'s chat box…"
        var put = false
        repeat(40) { if (!put) { put = PageJs.insertText(w, p.request) == "ok"; if (!put) delay(500) } }
        if (!put) {
            (ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                .setPrimaryClip(android.content.ClipData.newPlainText("request", p.request))
            stage = "Couldn't find the chat box (sign in first?). The request is copied: long-press the box, Paste, then send."
        } else {
            PageJs.highlightSend(w)
            stage = "Tap ${p.site.name}'s send button (outlined). Arin doesn't send it for you."
        }
        // Sent = the request has left the box. Then the answer is ready once the page stops growing for ~3 s.
        while (PageJs.boxHas(w, snippet.takeLast(30))) delay(700)
        stage = "${p.site.name} is answering…"
        var last = -1; var still = 0
        while (still < 4) { delay(800); val n = PageJs.textLength(w); if (n == last) still++ else { still = 0; last = n } }
        ready = true
        stage = "When the answer is complete, tap \"Use this answer\" (or select part of it first)."
    }

    ModalBottomSheet(onDismissRequest = { WebAsk.answer(p.chat, null) }, sheetState = state) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f).imePadding()) {
            Text("Arin's main model asks ${p.site.name}", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 16.dp))
            Text(stage, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { WebAsk.answer(p.chat, null) }) { Text("Close (no answer)") }
                androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
                Button(onClick = {
                    val w = web ?: return@Button
                    scope.launch {
                        var a = PageJs.answerAfter(w, snippet)
                        if (a.isBlank()) a = PageJs.unescape(PageJs.eval(w, "(document.body?document.body.innerText:'').slice(-4000)"))
                        if (a.isBlank()) Toast.makeText(ctx, "No answer found on the page yet. Select the answer text, then tap again.", Toast.LENGTH_LONG).show()
                        else WebAsk.answer(p.chat, a.take(20_000))
                    }
                }) { Text(if (ready) "Use this answer" else "Use this answer (now)") }
            }
            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f),
                factory = { c ->
                    WebView(c).apply {
                        setUpSite(this, p.site, WebAiStore.desktop(c, p.site), hooks)
                        loadUrl(p.site.url)
                        web = this
                    }
                },
            )
        }
    }
    DisposableEffect(p) { onDispose { web?.let { runCatching { it.stopLoading(); it.destroy() } }; web = null } }
}
