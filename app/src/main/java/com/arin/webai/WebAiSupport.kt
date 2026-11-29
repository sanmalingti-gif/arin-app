package com.arin.webai

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** One AI website the owner added: used by the owner inside Arin, never by Arin's models. */
data class WebAiSite(val id: String, val name: String, val url: String) {
    /** Its own sign-in storage (cookies, logins), separate from every other site. */
    val profile get() = "webai-$id"
}

/** The owner's list of AI websites, kept on the phone. */
object WebAiStore {
    private fun prefs(c: Context) = c.getSharedPreferences("arin-webai", Context.MODE_PRIVATE)

    fun all(c: Context): List<WebAiSite> = runCatching {
        val a = JSONArray(prefs(c).getString("sites", "[]"))
        (0 until a.length()).map { i -> a.getJSONObject(i).let { WebAiSite(it.getString("id"), it.getString("name"), it.getString("url")) } }
    }.getOrDefault(emptyList())

    private fun save(c: Context, list: List<WebAiSite>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("url", it.url)) }
        prefs(c).edit().putString("sites", a.toString()).apply()
    }

    /** Adds or updates a site; returns a problem to show, or null when saved. */
    fun put(c: Context, old: WebAiSite?, name: String, url: String): String? {
        val u = WebAiText.normalizeUrl(url) ?: return "That isn't a web address. Example: venice.ai or https://venice.ai"
        val n = name.trim().ifBlank { WebAiText.host(u) }
        val list = all(c).toMutableList()
        if (old == null) list += WebAiSite(java.util.UUID.randomUUID().toString().take(8), n, u)
        else list.replaceAll { if (it.id == old.id) it.copy(name = n, url = u) else it }
        save(c, list)
        return null
    }

    /** Whether [site] shows its desktop version (remembered per site). */
    fun desktop(c: Context, site: WebAiSite) = prefs(c).getBoolean("desktop-${site.id}", false)
    fun setDesktop(c: Context, site: WebAiSite, on: Boolean) = prefs(c).edit().putBoolean("desktop-${site.id}", on).apply()

    /** Removes a site and (where supported) its sign-in storage. */
    fun delete(c: Context, site: WebAiSite) {
        save(c, all(c).filter { it.id != site.id })
        runCatching {
            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE))
                androidx.webkit.ProfileStore.getInstance().deleteProfile(site.profile)
        }
    }
}

/** Turns any file into text for a site that only takes text (Arin's own file reader, plus text recognition for photos). */
object FileToText {
    sealed class Result {
        data class Text(val text: String) : Result()
        data class NoText(val why: String) : Result()
    }

    suspend fun convert(c: Context, uri: Uri): Result = withContext(Dispatchers.IO) {
        val a = runCatching { com.arin.data.Attachments.read(c, uri) }.getOrElse {
            return@withContext Result.NoText(it.message ?: "It couldn't be opened.")
        }
        val text = when {
            a.textPath.isNotEmpty() -> runCatching { java.io.File(a.textPath).readText() }.getOrDefault("")
            a.text.isNotBlank() -> a.text
            a.kind == com.arin.data.Attachment.IMAGE && a.path.isNotEmpty() -> recognize(a.path)
            else -> ""
        }.trim()
        when {
            text.isNotEmpty() -> Result.Text(text)
            a.kind == com.arin.data.Attachment.IMAGE -> Result.NoText("This picture has no text in it, and this site doesn't take pictures.")
            else -> Result.NoText("\"${a.name}\" has no readable text (${a.mime.ifBlank { "this file type" }}), and this site only takes text, so it can't be sent here.")
        }
    }

    /** Text in a photo, read on the phone (offline). */
    private fun recognize(path: String): String = runCatching {
        val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return ""
        val rec = com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        val res = com.google.android.gms.tasks.Tasks.await(rec.process(com.google.mlkit.vision.common.InputImage.fromBitmap(bmp, 0)))
        rec.close()
        res.text
    }.getOrDefault("")
}
