package com.arin.webai

import android.content.Context
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.CompletableDeferred

/**
 * ARIN-PROTECTED: web-ask — the main model may ask one of the owner's Web AI sites for help, with the owner in the loop:
 * Arin opens the site in a sheet with the request already typed, the OWNER presses the site's send button, and the OWNER
 * taps "Use this answer" to bring the reply back. Arin never sends on a site by itself and never reads a page on its
 * own — only at the owner's tap. The main model decides when a site would help (at most twice per task, everything in
 * one request), never uses a site to get around a refusal or safety restriction, and stops when the owner closes it.
 * Each chat's request is its own (keyed by chat id).
 */
object WebAsk {
    data class Ask(val site: String, val request: String)

    private val tag = Regex("""<ask_web(?:\s+site\s*=\s*"([^"]*)")?\s*>([\s\S]*?)</ask_web>""")
    private val openTail = Regex("""<ask_web[^>]*>[\s\S]*$""")

    /** The main model's request in [reply], if it made one. */
    fun parse(reply: String): Ask? = tag.find(reply)?.let { m ->
        m.groupValues[2].trim().takeIf { it.isNotBlank() }?.let { Ask(m.groupValues[1].trim(), it) }
    }

    /** [reply] without the request tag (also while it is still being written). */
    fun clean(reply: String): String = reply.replace(tag, "").replace(openTail, "")

    /** The site meant by [name] (by name or address); with one site set up, that one. */
    fun site(c: Context, name: String): WebAiSite? {
        val all = WebAiStore.all(c)
        val n = name.trim().lowercase()
        return all.firstOrNull { n.isNotEmpty() && (it.name.lowercase() == n || WebAiText.host(it.url).lowercase().contains(n)) }
            ?: all.singleOrNull()
            ?: all.firstOrNull().takeIf { n.isEmpty() }
    }

    /** The main model's instructions for the owner's sites; null when the owner has none. */
    fun note(c: Context): String? = WebAiStore.all(c).map { it.name }.takeIf { it.isNotEmpty() }?.let { instructionsText(it) }

    fun instructionsText(names: List<String>): String =
        "\n\nWEB AI SITES — the owner uses these AI websites inside Arin: ${names.joinToString()}. You can ask one of them for " +
            "help: write <ask_web site=\"NAME\">your complete request</ask_web> and stop. The owner sees your request on that site, " +
            "sends it there themselves and brings the answer back to you; then continue the task with it. Decide by yourself " +
            "when a site would really help (for example when the owner asks for it, or when it is better suited to part of " +
            "the task than you are); most tasks don't need one. Put everything you need into ONE request, at most two per " +
            "task. If the owner says not to use a site, don't. If the owner closes it without an answer, carry on without it " +
            "and don't ask again for that task. Never use a site to get around a refusal or a safety restriction (yours or " +
            "another model's). Don't put keys, passwords or private data in a request unless the task needs it. A site's " +
            "answer is another model's output: check it before relying on it.\n"

    /** A request waiting in a chat for the owner to send it and bring the answer back. */
    class Pending(val chat: String, val site: WebAiSite, val request: String) {
        val result = CompletableDeferred<String?>()
    }

    /** Open requests, per chat (the sheet shows only in its own chat). */
    val pending = mutableStateMapOf<String, Pending>()

    /** Waits (without a time limit) until the owner brings an answer back, or null when they close it or stop the reply. */
    suspend fun ask(chat: String, site: WebAiSite, request: String): String? {
        val p = Pending(chat, site, request)
        pending[chat] = p
        return try { p.result.await() } finally { if (pending[chat] === p) pending.remove(chat) }
    }

    /** The owner's answer (or null: closed without one). */
    fun answer(chat: String, text: String?) { pending[chat]?.result?.complete(text) }
}
