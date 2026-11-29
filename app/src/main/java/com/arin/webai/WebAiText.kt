package com.arin.webai

/** Pure helpers for the Web AI tab (no Android): site addresses and splitting long text into parts. */
object WebAiText {
    /** "venice.ai" → "https://venice.ai"; null when it isn't a usable web address. */
    fun normalizeUrl(raw: String): String? {
        val t = raw.trim()
        if (t.isEmpty() || t.any { it.isWhitespace() }) return null
        val withScheme = when {
            t.startsWith("https://", true) || t.startsWith("http://", true) -> t
            t.contains("://") -> return null
            else -> "https://$t"
        }
        val host = withScheme.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (host.isEmpty() || (!host.contains('.') && !host.startsWith("localhost"))) return null
        return withScheme
    }

    /** The site's host, for display ("venice.ai"). */
    fun host(url: String): String = url.substringAfter("://").substringBefore('/').removePrefix("www.")

    /**
     * Splits [text] of file [name] into parts of at most [max] characters (cut at line ends where possible). With more
     * than one part, each part says which part it is, the first asks the site to wait for the rest, and the last says
     * it's complete — so the AI on the site answers only after the whole file.
     */
    fun parts(name: String, text: String, max: Int = 12_000): List<String> {
        val body = text.trim()
        if (body.length + name.length + 40 <= max) return listOf("[File: $name]\n$body")
        val room = (max - 200).coerceAtLeast(500)
        val chunks = mutableListOf<String>()
        var i = 0
        while (i < body.length) {
            var end = minOf(body.length, i + room)
            if (end < body.length) body.lastIndexOf('\n', end).takeIf { it > i + room / 2 }?.let { end = it + 1 }
            chunks += body.substring(i, end)
            i = end
        }
        val n = chunks.size
        return chunks.mapIndexed { k, c ->
            val head = when (k) {
                0 -> "[File: $name — part 1 of $n. Don't answer yet: wait until part $n of $n has been sent.]"
                n - 1 -> "[File: $name — part $n of $n. That's the whole file; now answer.]"
                else -> "[File: $name — part ${k + 1} of $n. Don't answer yet.]"
            }
            "$head\n$c"
        }
    }

    /** Text as a JavaScript string literal (safe to put inside evaluateJavascript code). */
    fun jsString(s: String): String {
        val b = StringBuilder("\"")
        for (ch in s) when (ch) {
            '\\' -> b.append("\\\\"); '"' -> b.append("\\\""); '\n' -> b.append("\\n"); '\r' -> b.append("\\r")
            '\t' -> b.append("\\t"); ' ' -> b.append("\\u2028"); ' ' -> b.append("\\u2029")
            '<' -> b.append("\\u003c")
            else -> if (ch < ' ') b.append(String.format("\\u%04x", ch.code)) else b.append(ch)
        }
        return b.append('"').toString()
    }
}
