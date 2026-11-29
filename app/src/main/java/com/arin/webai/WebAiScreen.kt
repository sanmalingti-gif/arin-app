package com.arin.webai

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ARIN-PROTECTED: web-ai — the Web AI tab: AI websites the owner added, used by the owner inside Arin like a browser.
 * Arin's models never read, drive or send anything on these pages, and nothing from them enters chats, memory or
 * builds (or the other way round). Each site keeps its own sign-in storage. The 📎 button only puts a file or text into
 * the site's own upload or chat box at the owner's tap — the owner always presses the site's send button.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WebAiScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var sites by remember { mutableStateOf(WebAiStore.all(ctx)) }
    var open by remember { mutableStateOf<WebAiSite?>(null) }
    var editing by remember { mutableStateOf<WebAiSite?>(null) }
    var adding by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<WebAiSite?>(null) }

    open?.let { s -> SitePage(s, onClose = { open = null }); return }

    Scaffold(topBar = {
        TopAppBar(
            title = { Text("Web AI") },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            actions = { IconButton(onClick = { adding = true }) { Icon(Icons.Filled.Add, contentDescription = "Add website") } },
        )
    }) { pad ->
        Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = 16.dp)) {
            Text(
                "AI websites you use yourself, inside Arin. Each keeps its own sign-in. Arin's models never see or use these pages.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            if (sites.isEmpty()) {
                Spacer(Modifier.padding(top = 24.dp))
                Text("No websites yet.", style = MaterialTheme.typography.titleMedium)
                Text("Tap ＋ and add one, for example: Venice — venice.ai", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                Button(onClick = { adding = true }, modifier = Modifier.padding(top = 16.dp)) { Text("＋ Add website") }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(sites, key = { it.id }) { s ->
                    Card(Modifier.fillMaxWidth().clickable { open = s }) {
                        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(s.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(WebAiText.host(s.url), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { editing = s }) { Icon(Icons.Filled.Edit, contentDescription = "Edit") }
                            IconButton(onClick = { deleting = s }) { Icon(Icons.Filled.Delete, contentDescription = "Delete") }
                        }
                    }
                }
            }
        }
    }

    if (adding || editing != null) SiteForm(editing, onDone = { adding = false; editing = null; sites = WebAiStore.all(ctx) })
    deleting?.let { s ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${s.name}?") },
            text = { Text("It's removed from the list, and its sign-in on this phone is deleted.") },
            confirmButton = { TextButton(onClick = { WebAiStore.delete(ctx, s); sites = WebAiStore.all(ctx); deleting = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun SiteForm(old: WebAiSite?, onDone: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var url by remember { mutableStateOf(old?.url.orEmpty()) }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(if (old == null) "Add website" else "Edit website") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, placeholder = { Text("e.g. Venice") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(url, { url = it.trim() }, label = { Text("Web address") }, placeholder = { Text("e.g. venice.ai") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { problem = WebAiStore.put(ctx, old, name, url); if (problem == null) onDone() }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } },
    )
}

/** The text still to insert for a big file, part by part. */
private class PendingParts(val name: String, val parts: List<String>) { var next = 1 }

@SuppressLint("SetJavaScriptEnabled")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SitePage(site: WebAiSite, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var web by remember { mutableStateOf<WebView?>(null) }
    var progress by remember { mutableIntStateOf(0) }
    var title by remember { mutableStateOf(site.name) }
    var chooser by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var micAsk by remember { mutableStateOf<PermissionRequest?>(null) }
    var attachAsk by remember { mutableStateOf<Uri?>(null) }
    var saveImage by remember { mutableStateOf<String?>(null) }
    var toAttach by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var parts by remember { mutableStateOf<PendingParts?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var desktop by remember { mutableStateOf(WebAiStore.desktop(ctx, site)) }
    var popup by remember { mutableStateOf<WebView?>(null) }
    var popupTitle by remember { mutableStateOf("") }
    fun toast(s: String) = Toast.makeText(ctx, s, Toast.LENGTH_LONG).show()
    fun closePopup() { popup?.let { runCatching { it.stopLoading(); it.destroy() } }; popup = null; popupTitle = "" }
    // The site's own upload button: the phone's file picker.
    val siteChooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val data = r.data
        val uris = if (r.resultCode != Activity.RESULT_OK || data == null) null else {
            data.clipData?.let { clip -> Array(clip.itemCount) { clip.getItemAt(it).uri } }
                ?: data.data?.let { arrayOf(it) }
        }
        chooser?.onReceiveValue(uris); chooser = null
    }
    val hooks = remember {
        SiteHooks(
            progress = { progress = it },
            title = { if (popup == null) title = it else popupTitle = it },
            chooser = { cb, params ->
                chooser?.onReceiveValue(null); chooser = cb
                runCatching {
                    val i = params.createIntent().apply { if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true) }
                    siteChooser.launch(i); true
                }.getOrElse { chooser = null; false }
            },
            mic = { micAsk = it },
            download = { w, url, ua, disp, mime, cookies -> scope.launch { download(ctx, w, url, ua, disp, mime, cookies) } },
            openWindow = { pw ->
                closePopup(); popup = pw
                // A window that never goes anywhere would only hide the site: closed again.
                scope.launch { kotlinx.coroutines.delay(6_000); if (popup === pw && (pw.url.isNullOrBlank() || pw.url == "about:blank")) closePopup() }
            },
            closeWindow = { closePopup() },
            imageLongPress = { saveImage = it },
        )
    }

    // Arin's 📎: any file, one or several; each goes into the chat box by itself (as a file, else as its text).
    val attachPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) toAttach = uris
    }
    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        micAsk?.let { if (ok) it.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) else it.deny() }; micAsk = null
    }

    BackHandler {
        val p = popup; val w = web
        when {
            p != null -> if (p.canGoBack()) p.goBack() else closePopup()
            w != null && w.canGoBack() -> w.goBack()
            else -> onClose()
        }
    }

    suspend fun insertParts(p: PendingParts, index: Int) {
        val w = web ?: return
        val r = PageJs.insertText(w, p.parts[index])
        if (r == "ok") {
            p.next = index + 1
            parts = if (p.next < p.parts.size) p else null
            toast(if (p.parts.size == 1) "Inserted into the chat box — check it and tap the site's send button."
                  else "Part ${index + 1} of ${p.parts.size} inserted — send it, then tap \"Insert part ${index + 2}\".".takeIf { index + 1 < p.parts.size }
                      ?: "Last part inserted — send it.")
        } else {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText(p.name, p.parts[index]))
            p.next = index + 1
            parts = if (p.next < p.parts.size) p else null
            toast("Copied${if (p.parts.size > 1) " part ${index + 1} of ${p.parts.size}" else ""} — long-press the site's message box and tap Paste.")
        }
    }

    suspend fun asText(uri: Uri) {
        busy = "Reading the file…"
        val name = runCatching { ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "file"
        when (val r = FileToText.convert(ctx, uri)) {
            is FileToText.Result.Text -> { busy = null; insertParts(PendingParts(name, WebAiText.parts(name, r.text)), 0) }
            is FileToText.Result.NoText -> { busy = null; toast(r.why) }
        }
    }

    suspend fun asFile(uri: Uri) {
        val w = web ?: return
        busy = "Giving the file to the site…"
        val cr = ctx.contentResolver
        val name = runCatching { cr.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "file"
        val mime = cr.getType(uri).orEmpty()
        val bytes = withContext(Dispatchers.IO) { runCatching { cr.openInputStream(uri)?.use { s ->
            val b = s.readBytes(); if (b.size > 30 * 1024 * 1024) null else b } }.getOrNull() }
        if (bytes == null) { busy = null; toast("That file is too big to hand to a web page (over 30 MB). Trying it as text instead."); asText(uri); return }
        val before = PageJs.previewCount(w)
        val r = PageJs.giveFile(w, bytes, name, mime)
        if (r == "input" || r == "pasted" || r == "dropped") {
            // Check it really shows in the chat box (the file's name or a preview), for up to 4 s.
            busy = "Checking the chat box…"
            var shown = false
            repeat(8) { if (!shown) { kotlinx.coroutines.delay(500); shown = PageJs.fileShown(w, name.take(14), before) } }
            busy = null
            if (shown) toast("\"$name\" is in the chat box — check it and tap the site's send button.")
            else attachAsk = uri   // didn't see it: ask whether to put its text in instead
        } else {
            busy = null
            toast(if (r == "mismatch") "${site.name} doesn't take this file type, so its text goes in instead." else "${site.name} has no file upload here, so the file's text goes in instead.")
            asText(uri)
        }
    }

    androidx.compose.runtime.LaunchedEffect(toAttach) {
        val list = toAttach; if (list.isEmpty()) return@LaunchedEffect
        for (u in list) { asFile(u); while (attachAsk != null) kotlinx.coroutines.delay(200) }
        toAttach = emptyList()
    }

    Scaffold(topBar = {
        Column {
            TopAppBar(
                title = { Text(title.ifBlank { site.name }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back to the list") } },
                actions = {
                    IconButton(onClick = { attachPicker.launch(arrayOf("*/*")) }) { Text("📎") }
                    IconButton(onClick = { web?.reload() }) { Icon(Icons.Filled.Refresh, contentDescription = "Reload") }
                    // Desktop or mobile version of the site (remembered for this site).
                    TextButton(onClick = {
                        desktop = !desktop; WebAiStore.setDesktop(ctx, site, desktop)
                        web?.let { applyView(it, desktop); it.reload() }
                    }) { Text(if (desktop) "Mobile" else "Desktop") }
                },
            )
            if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
            parts?.let { p ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("\"${p.name}\": ${p.next} of ${p.parts.size} parts inserted", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    TextButton(onClick = { scope.launch { insertParts(p, p.next) } }) { Text("Insert part ${p.next + 1}") }
                    TextButton(onClick = { parts = null }) { Text("Cancel") }
                }
            }
            busy?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        }
    }) { pad ->
        androidx.compose.foundation.layout.Box(Modifier.padding(pad).fillMaxSize().imePadding()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { c ->
                    WebView(c).apply {
                        setUpSite(this, site, desktop, hooks)
                        loadUrl(site.url)
                        web = this
                    }
                },
            )
            // A window the site opened (sign-in pop-up, "open in new window"): shown here inside Arin, not in Chrome.
            popup?.let { pw ->
                Column(Modifier.fillMaxSize()) {
                    androidx.compose.material3.Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { closePopup() }) { Text("✕") }
                            Text(popupTitle.ifBlank { "Window opened by ${site.name}" }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        }
                    }
                    AndroidView(modifier = Modifier.weight(1f).fillMaxWidth(), factory = { pw }, update = { })
                }
            }
        }
    }

    DisposableEffect(site.id) { onDispose { closePopup(); web?.let { runCatching { it.stopLoading(); it.destroy() } }; web = null } }

    micAsk?.let { req ->
        AlertDialog(
            onDismissRequest = { req.deny(); micAsk = null },
            title = { Text("Microphone") },
            text = { Text("Allow ${site.name} to use the microphone while this page is open?") },
            confirmButton = { TextButton(onClick = {
                if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)); micAsk = null
                } else micPermission.launch(android.Manifest.permission.RECORD_AUDIO)
            }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { req.deny(); micAsk = null }) { Text("Don't allow") } },
        )
    }

    attachAsk?.let { uri ->
        AlertDialog(
            onDismissRequest = { attachAsk = null },
            title = { Text("Is the file in the chat box?") },
            text = { Text("Arin gave the file to ${site.name}, but couldn't see it appear in the chat box.\n\nIf you see it there, tap \"It's there\". If not, Arin can put the file's text into the chat box instead.\n\nNothing is sent until you tap the site's send button.") },
            confirmButton = { TextButton(onClick = { attachAsk = null; scope.launch { asText(uri) } }) { Text("Put its text in") } },
            dismissButton = { TextButton(onClick = { attachAsk = null }) { Text("It's there") } },
        )
    }

    saveImage?.let { url ->
        AlertDialog(
            onDismissRequest = { saveImage = null },
            title = { Text("Save this picture?") },
            text = { Text("Saves it to your phone's Download/Arin folder.") },
            confirmButton = { TextButton(onClick = {
                saveImage = null
                web?.let { w -> scope.launch { download(ctx, w, url, w.settings.userAgentString, null, null, siteCookies(w)) } }
            }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { saveImage = null }) { Text("Cancel") } },
        )
    }
}

/** What a site page reports back to its screen. */
internal class SiteHooks(
    val progress: (Int) -> Unit,
    val title: (String) -> Unit,
    val chooser: (ValueCallback<Array<Uri>>, WebChromeClient.FileChooserParams) -> Boolean,
    val mic: (PermissionRequest) -> Unit,
    val download: (WebView, String, String?, String?, String?, CookieManager) -> Unit,
    val openWindow: (WebView) -> Unit,
    val closeWindow: () -> Unit,
    val imageLongPress: (String) -> Unit = {},
)

/** The cookie store this page uses (its site's own when Android supports separate sign-ins). */
internal fun siteCookies(w: WebView): CookieManager = runCatching {
    if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) androidx.webkit.WebViewCompat.getProfile(w).cookieManager else null
}.getOrNull() ?: CookieManager.getInstance()

/** A desktop browser's identity with this phone's own Chrome version (for "Desktop" view). */
private fun desktopAgent(w: WebView): String {
    val ver = Regex("""Chrome/([\d.]+)""").find(android.webkit.WebSettings.getDefaultUserAgent(w.context))?.groupValues?.get(1) ?: "130.0.0.0"
    return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$ver Safari/537.36"
}

/** Desktop or mobile version of the site. */
private fun applyView(w: WebView, desktop: Boolean) {
    w.settings.userAgentString = if (desktop) desktopAgent(w) else null
    w.settings.useWideViewPort = true
    w.settings.loadWithOverviewMode = true
}

/**
 * Sets up a site's page (or a window it opened): its own sign-in storage, everything web stays inside Arin — links
 * that try to open "in the browser" load here — and only non-web things (email, phone, app stores) go to their apps.
 */
@SuppressLint("SetJavaScriptEnabled")
internal fun setUpSite(w: WebView, site: WebAiSite, desktop: Boolean, hooks: SiteHooks, isPopup: Boolean = false) {
    val c = w.context
    // Each site's own sign-in storage (on Android versions that support it); set before anything loads.
    val separate = runCatching {
        androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE).also { ok ->
            if (ok) {
                androidx.webkit.ProfileStore.getInstance().getOrCreateProfile(site.profile)
                androidx.webkit.WebViewCompat.setProfile(w, site.profile)
            }
        }
    }.getOrDefault(false)
    val cookies = if (separate) runCatching { androidx.webkit.WebViewCompat.getProfile(w).cookieManager }.getOrNull() ?: CookieManager.getInstance()
                  else CookieManager.getInstance()
    cookies.setAcceptCookie(true)
    cookies.setAcceptThirdPartyCookies(w, true)
    w.settings.javaScriptEnabled = true
    w.settings.domStorageEnabled = true
    w.settings.builtInZoomControls = true
    w.settings.displayZoomControls = false
    w.settings.setSupportMultipleWindows(true)
    // Pop-ups only when the owner taps something (a sign-in button, say); a page can't open windows by itself.
    w.settings.javaScriptCanOpenWindowsAutomatically = false
    w.settings.allowFileAccess = false
    w.settings.allowContentAccess = false
    w.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
    applyView(w, desktop)
    w.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val u = request.url
            // Google's sign-in always sees Arin's real in-app browser identity (Desktop view isn't a way around Google's rules).
            if (u.host?.endsWith("accounts.google.com") == true && view.settings.userAgentString != android.webkit.WebSettings.getDefaultUserAgent(c)) {
                view.settings.userAgentString = null; view.loadUrl(u.toString()); return true
            }
            if (u.scheme == "http" || u.scheme == "https") return false
            if (u.scheme == "intent") {
                // "Open in the browser" links: the web address inside them loads here, in Arin.
                val i = runCatching { Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) }.getOrNull()
                val web = i?.data?.takeIf { it.scheme == "http" || it.scheme == "https" }?.toString()
                    ?: i?.getStringExtra("browser_fallback_url")?.takeIf { it.startsWith("http") }
                if (web != null) { view.loadUrl(web); return true }
            }
            // Not a web page (email, phone, app store…): its own app.
            runCatching {
                val i = if (u.scheme == "intent") Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME) else Intent(Intent.ACTION_VIEW, u)
                i.addCategory(Intent.CATEGORY_BROWSABLE); i.component = null; i.selector = null
                c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            return true
        }
        override fun onPageFinished(view: WebView, url: String) { cookies.flush(); view.evaluateJavascript(PageJs.DOWNLOAD_HOOK, null) }
    }
    w.webChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) { hooks.progress(newProgress) }
        override fun onReceivedTitle(view: WebView, t: String?) { if (!t.isNullOrBlank()) hooks.title(t) }
        override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams) = hooks.chooser(cb, params)
        override fun onPermissionRequest(request: PermissionRequest) {
            // Only the microphone, and only after the owner says yes. Nothing else.
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE in request.resources) hooks.mic(request) else request.deny()
        }
        // A pop-up or new window (sign-in, "open in new window"): a window inside Arin with the same sign-in storage.
        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message): Boolean {
            // A window the page opens by itself (ads, trackers, hidden helpers) would cover the site: refused.
            if (!isUserGesture) return false
            val pw = WebView(view.context)
            setUpSite(pw, site, desktop, hooks, isPopup = true)
            (resultMsg.obj as? WebView.WebViewTransport)?.webView = pw
            resultMsg.sendToTarget()
            hooks.openWindow(pw)
            return true
        }
        override fun onCloseWindow(window: WebView) { if (isPopup) hooks.closeWindow() }
    }
    w.setDownloadListener { url, ua, disposition, mimeType, _ -> hooks.download(w, url, ua, disposition, mimeType, cookies) }
    // Download links the site makes on the page stay saveable (also before the page has finished loading).
    runCatching {
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT))
            androidx.webkit.WebViewCompat.addDocumentStartJavaScript(w, PageJs.DOWNLOAD_HOOK, setOf("*"))
    }
    // Long-press a picture on the page (one the AI made, say) to save it to the phone.
    w.setOnLongClickListener {
        val h = w.hitTestResult
        val url = h.extra
        if ((h.type == WebView.HitTestResult.IMAGE_TYPE || h.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) && !url.isNullOrBlank()) {
            hooks.imageLongPress(url); true
        } else false
    }
}

/** Saves a file the site offers into Download/Arin. */
internal suspend fun download(c: Context, w: WebView, url: String, ua: String?, disposition: String?, mime: String?, cookies: CookieManager) {
    val given = if (url.startsWith("blob:") || url.startsWith("data:")) runCatching { PageJs.downloadName(w, url) }.getOrDefault("") else ""
    val name = given.replace(Regex("""[\\/:*?"<>|]"""), "_").takeIf { it.isNotBlank() } ?: URLUtil.guessFileName(url, disposition, mime)
    fun done(ok: Boolean) = Toast.makeText(c, if (ok) "Saved to Download/Arin: $name" else "This download couldn't be saved.", Toast.LENGTH_LONG).show()
    when {
        url.startsWith("http://") || url.startsWith("https://") -> runCatching {
            val req = android.app.DownloadManager.Request(Uri.parse(url))
                .setMimeType(mime)
                .addRequestHeader("Cookie", cookies.getCookie(url).orEmpty())
                .addRequestHeader("User-Agent", ua.orEmpty())
                .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(android.os.Environment.DIRECTORY_DOWNLOADS, "Arin/$name")
            (c.getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager).enqueue(req)
            Toast.makeText(c, "Downloading $name to Download/Arin…", Toast.LENGTH_SHORT).show()
        }.onFailure { done(false) }
        url.startsWith("data:") -> done(saveBytes(c, name, mime, runCatching {
            val meta = url.substringBefore(','); val data = url.substringAfter(',')
            if (meta.endsWith(";base64")) android.util.Base64.decode(data, android.util.Base64.DEFAULT) else Uri.decode(data).toByteArray()
        }.getOrNull()))
        url.startsWith("blob:") -> done(saveBytes(c, name, mime, PageJs.blobBytes(w, url)))
        else -> done(false)
    }
}

private suspend fun saveBytes(c: Context, name: String, mime: String?, bytes: ByteArray?): Boolean = withContext(Dispatchers.IO) {
    if (bytes == null) return@withContext false
    runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Downloads.MIME_TYPE, mime ?: "application/octet-stream")
                put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/Arin")
            }
            val dest = c.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
            c.contentResolver.openOutputStream(dest)?.use { it.write(bytes) }
            true
        } else {
            val dir = java.io.File(c.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), "Arin").apply { mkdirs() }
            java.io.File(dir, name).writeBytes(bytes); true
        }
    }.getOrDefault(false)
}
