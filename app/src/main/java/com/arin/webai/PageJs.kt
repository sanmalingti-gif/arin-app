package com.arin.webai

import android.webkit.WebView
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * What the 📎 button does inside a site's page, at the owner's tap. It never sends anything: it only puts a file or
 * text where the site's own upload or chat box would, and the owner presses the site's send button.
 */
object PageJs {
    /** Finds the chat box: the focused editable element, else the last visible text area / editable box / text input. */
    private const val TARGET = """
        function __arinTarget(){
          var a = document.activeElement;
          function ok(e){ if(!e) return false; var r=e.getBoundingClientRect(); return r.width>0 && r.height>0 && !e.disabled && !e.readOnly; }
          if (a && (a.isContentEditable || a.tagName==='TEXTAREA' || (a.tagName==='INPUT' && /^(text|search)?$/i.test(a.type||''))) && ok(a)) return a;
          var all = Array.from(document.querySelectorAll('textarea,[contenteditable=""],[contenteditable="true"],[role="textbox"],input[type="text"],input:not([type])')).filter(ok);
          return all.length ? all[all.length-1] : null;
        }
    """

    suspend fun eval(w: WebView, js: String): String = suspendCancellableCoroutine { c ->
        w.evaluateJavascript(js) { r -> if (c.isActive) c.resume(r?.trim('"') ?: "") }
    }

    /**
     * Gives the file to the page: (1) the site's own upload field, else (2) pasted — or dropped — into the chat box.
     * Returns "input", "pasted", "dropped", or "ignored"/"nobox"/"error:…" when the site took no file.
     */
    suspend fun giveFile(w: WebView, bytes: ByteArray, name: String, mime: String): String {
        eval(w, "window.__arinFile=[];'ok'")
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        var i = 0
        while (i < b64.length) {
            val end = minOf(b64.length, i + 400_000)
            eval(w, "window.__arinFile.push('${b64.substring(i, end)}');'ok'")
            i = end
        }
        return eval(w, TARGET + """
            (function(){ try {
              var bin = atob(window.__arinFile.join('')); window.__arinFile = null;
              var u = new Uint8Array(bin.length); for (var i=0;i<bin.length;i++) u[i]=bin.charCodeAt(i);
              var f = new File([u], ${WebAiText.jsString(name)}, {type: ${WebAiText.jsString(mime.ifBlank { "application/octet-stream" })}});
              function dt(){ var d = new DataTransfer(); d.items.add(f); return d; }
              function takes(x){ var a=(x.getAttribute('accept')||'').toLowerCase().split(',').map(function(t){return t.trim();}).filter(String);
                if (!a.length) return true; var n=f.name.toLowerCase(), m=(f.type||'').toLowerCase();
                return a.some(function(t){ return t==='*/*' || t===m || (t.endsWith('/*') && m.indexOf(t.slice(0,-1))===0) || (t[0]==='.' && n.endsWith(t)); }); }
              var inputs = Array.from(document.querySelectorAll('input[type=file]')).filter(function(x){ return !x.disabled; });
              var good = inputs.filter(takes);
              if (good.length) {
                var inp = good[good.length-1]; inp.files = dt().files;
                inp.dispatchEvent(new Event('input',{bubbles:true})); inp.dispatchEvent(new Event('change',{bubbles:true}));
                return 'input';
              }
              var box = __arinTarget(); if (!box) return inputs.length ? 'mismatch' : 'nobox';
              box.focus();
              var p = new ClipboardEvent('paste', {clipboardData: dt(), bubbles:true, cancelable:true});
              box.dispatchEvent(p); if (p.defaultPrevented) return 'pasted';
              var d = dt();
              ['dragenter','dragover'].forEach(function(t){ box.dispatchEvent(new DragEvent(t,{dataTransfer:d,bubbles:true,cancelable:true})); });
              var dr = new DragEvent('drop',{dataTransfer:d,bubbles:true,cancelable:true}); box.dispatchEvent(dr);
              return dr.defaultPrevented ? 'dropped' : (inputs.length ? 'mismatch' : 'ignored');
            } catch(e) { return 'error:' + e.message; } })()
        """.trimIndent())
    }

    /** Puts [text] into the chat box (after what's already typed). "ok", or "nobox" when there's no box to type in. */
    suspend fun insertText(w: WebView, text: String): String = eval(w, TARGET + """
        (function(t){ try {
          var el = __arinTarget(); if (!el) return 'nobox'; el.focus();
          if (el.isContentEditable || el.getAttribute('role')==='textbox') {
            if (!document.execCommand('insertText', false, t)) { el.textContent += t; el.dispatchEvent(new InputEvent('input',{bubbles:true})); }
            return 'ok';
          }
          var proto = el.tagName==='TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
          var set = Object.getOwnPropertyDescriptor(proto,'value').set;
          set.call(el, (el.value ? el.value + '\n' : '') + t);
          el.dispatchEvent(new Event('input',{bubbles:true})); el.dispatchEvent(new Event('change',{bubbles:true}));
          return 'ok';
        } catch(e) { return 'error:' + e.message; } })(${WebAiText.jsString(text)})
    """.trimIndent())


    /**
     * Runs at the start of every page: a site's "download" link (a picture or file it made) stays readable long enough for
     * Arin to save it, and its file name is remembered. Nothing is sent anywhere.
     */
    const val DOWNLOAD_HOOK = """
        (function(){ if (window.__arinHook) return; window.__arinHook = true; window.__arinNames = {};
          window.__arinErrors = []; window.addEventListener('error', function(e){ if (window.__arinErrors.length < 10) window.__arinErrors.push(String(e.message||e.type)); }, true);
          var rv = URL.revokeObjectURL.bind(URL);
          URL.revokeObjectURL = function(u){ setTimeout(function(){ rv(u); }, 120000); };
          document.addEventListener('click', function(e){
            var a = e.target && e.target.closest ? e.target.closest('a[download]') : null;
            if (a && a.href) window.__arinNames[a.href] = a.getAttribute('download') || '';
          }, true);
        })();
    """

    /** The file name the site gave a download link, if any. */
    suspend fun downloadName(w: WebView, url: String): String =
        unescape(eval(w, "(window.__arinNames||{})[${WebAiText.jsString(url)}]||''"))

    /** Whether [name] (or a new preview picture) now shows on the page: the site took the file. */
    suspend fun fileShown(w: WebView, name: String, imgsBefore: Int): Boolean = eval(w, """
        (function(n){ var t = document.body ? document.body.innerText : '';
          var imgs = document.querySelectorAll('img[src^="blob:"],img[src^="data:"]').length;
          return (t.indexOf(n) >= 0 || imgs > $imgsBefore) ? 'yes' : 'no'; })(${WebAiText.jsString(name)})
    """.trimIndent()) == "yes"

    suspend fun previewCount(w: WebView): Int =
        eval(w, "String(document.querySelectorAll('img[src^=\"blob:\"],img[src^=\"data:\"]').length)").toIntOrNull() ?: 0

    /** Outlines the site's send button so the owner finds it at once. "ok" or "none". */
    suspend fun highlightSend(w: WebView): String = eval(w, TARGET + """
        (function(){ try {
          var c = Array.from(document.querySelectorAll('button,[role=button]')).filter(function(b){
            var t = ((b.getAttribute('aria-label')||'') + ' ' + (b.getAttribute('title')||'') + ' ' + (b.getAttribute('data-testid')||'') + ' ' + (b.type||'') + ' ' + (b.innerText||'')).toLowerCase();
            var r = b.getBoundingClientRect(); return r.width > 0 && r.height > 0 && /send|submit|ask|arrow-up|go/.test(t);
          });
          var b = c[c.length-1]; if (!b) return 'none';
          b.style.outline = '3px solid #8b5cf6'; b.style.outlineOffset = '2px'; b.scrollIntoView({block:'nearest'}); return 'ok';
        } catch(e) { return 'none'; } })()
    """.trimIndent())

    /** Whether the chat box still holds [snippet] (gone = the owner sent it). */
    suspend fun boxHas(w: WebView, snippet: String): Boolean = eval(w, TARGET + """
        (function(s){ var el = __arinTarget(); if (!el) return 'no';
          var v = (el.isContentEditable || el.getAttribute('role')==='textbox') ? el.innerText : el.value;
          return String(v||'').replace(/\s+/g,' ').indexOf(s) >= 0 ? 'yes' : 'no'; })(${WebAiText.jsString(snippet)})
    """.trimIndent()) == "yes"

    /** How much text the page shows (it grows while the site writes its answer). */
    suspend fun textLength(w: WebView): Int = eval(w, "String(document.body ? document.body.innerText.length : 0)").toIntOrNull() ?: 0

    /**
     * The site's answer, read at the owner's tap: the text they selected, else everything after the last place the request
     * appears on the page (the reply below it). At most 20 000 characters.
     */
    suspend fun answerAfter(w: WebView, snippet: String): String {
        val raw = eval(w, """
            (function(s){ try {
              var sel = String(window.getSelection ? window.getSelection() : '').trim(); if (sel.length > 20) return sel.slice(0, 20000);
              var t = document.body.innerText.replace(/[ \t]+/g,' '); var flat = t.replace(/\s+/g,' ');
              var i = flat.lastIndexOf(s); if (i < 0) return '';
              return flat.slice(i + s.length).trim().slice(0, 20000);
            } catch(e) { return ''; } })(${WebAiText.jsString(snippet)})
        """.trimIndent())
        return unescape(raw)
    }

    /** evaluateJavascript returns a JSON string; this turns its escapes back into text. */
    fun unescape(s: String): String = runCatching { org.json.JSONArray("[\"$s\"]").getString(0) }.getOrDefault(s)

    /** Reads a blob: download from the page (a picture the site made, say) as bytes; null if it can't. */
    suspend fun blobBytes(w: WebView, url: String): ByteArray? {
        eval(w, """
            (function(){ window.__arinBlob={s:'loading'};
              fetch(${WebAiText.jsString(url)}).then(function(r){return r.blob();}).then(function(b){
                var fr=new FileReader(); fr.onload=function(){ window.__arinBlob={s:'done', d:String(fr.result).split(',')[1]||''}; };
                fr.onerror=function(){ window.__arinBlob={s:'fail'}; }; fr.readAsDataURL(b);
              }).catch(function(){ window.__arinBlob={s:'fail'}; }); return 'ok'; })()
        """.trimIndent())
        repeat(150) {
            when (eval(w, "(window.__arinBlob||{}).s||''")) {
                "done" -> {
                    val len = eval(w, "String(window.__arinBlob.d.length)").toIntOrNull() ?: return null
                    val sb = StringBuilder(len)
                    var i = 0
                    while (i < len) { sb.append(eval(w, "window.__arinBlob.d.substr($i, 500000)")); i += 500_000 }
                    eval(w, "window.__arinBlob=null;'ok'")
                    return runCatching { android.util.Base64.decode(sb.toString(), android.util.Base64.DEFAULT) }.getOrNull()
                }
                "fail" -> return null
            }
            delay(200)
        }
        return null
    }
}
