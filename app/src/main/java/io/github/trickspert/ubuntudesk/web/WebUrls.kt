package io.github.trickspert.ubuntudesk.web

import java.net.URLEncoder

/** What the address field means (pure: unit-tested on the JVM). */
object WebUrls {
    const val START = "file:///android_asset/web/start.html"
    const val SEARCH = "https://www.google.com/search?q="

    private val schemes = listOf("http://", "https://", "file://", "about:", "data:", "javascript:", "view-source:")
    private val hostLike = Regex("^(localhost|[\\p{L}0-9-]+(\\.[\\p{L}0-9-]+)+|\\d{1,3}(\\.\\d{1,3}){3}|\\[[0-9a-fA-F:]+])(:\\d{1,5})?([/?#].*)?$")

    /** Typed text -> URL to load: a URL, a host name (https:// added) or a web search. */
    fun resolve(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return START
        val lower = t.lowercase()
        if (schemes.any { lower.startsWith(it) }) return t
        if (!t.contains(' ') && hostLike.matches(t)) {
            val local = lower.startsWith("localhost") || lower.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}.*"))
            return (if (local) "http://" else "https://") + t
        }
        return SEARCH + URLEncoder.encode(t, "UTF-8")
    }

    /** Short form for the address pill: the host without "www.", or the search terms. */
    fun display(url: String?): String {
        if (url.isNullOrEmpty() || url == START || url == "about:blank") return ""
        if (url.startsWith(SEARCH)) {
            val q = url.removePrefix(SEARCH).substringBefore('&')
            return try { java.net.URLDecoder.decode(q, "UTF-8") } catch (_: Exception) { q }
        }
        val afterScheme = url.substringAfter("://", url)
        val host = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfter('@')
        return host.removePrefix("www.").ifEmpty { url }
    }

    /** The full URL shown while editing (the start page shows an empty field). */
    fun editable(url: String?): String = if (url == null || url == START || url == "about:blank") "" else url

    fun isSecure(url: String?) = url?.startsWith("https://") == true
}
