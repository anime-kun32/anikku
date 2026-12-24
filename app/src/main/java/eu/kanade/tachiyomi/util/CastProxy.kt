package eu.kanade.tachiyomi.util

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.Collections
import java.util.UUID

// ANK -->
/**
 * Lets a Cast device play streams it can't fetch itself: ones that need the source's request headers,
 * and ones served by an extension's HTTP server on this device's localhost (Animiru 22ebf4cca1, adapted).
 *
 * Only URLs registered here are fetched, under a random token, so the server is no open proxy to the
 * network. An HLS playlist registers the URLs it lists (variants, segments, keys, maps and media) the
 * same way, with the playlist's headers.
 */
object CastProxy {

    data class Target(
        val url: String,
        val headers: Headers,
        /** A generated body and its type, served as is. */
        val content: Pair<String, String>? = null,
        val toWebVtt: Boolean = false,
    )

    private const val MAX_TARGETS = 20_000
    const val PATH = "/proxy/"

    private val targets: MutableMap<String, Target> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Target>(256, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Target>) = size > MAX_TARGETS
        },
    )

    /** Registers [url] and returns the path the Cast device asks for. */
    fun register(url: String, headers: Headers = Headers.headersOf(), fileName: String? = null): String =
        add(Target(url, headers), fileName)

    fun registerContent(body: String, contentType: String, fileName: String): String =
        add(Target("", Headers.headersOf(), content = body to contentType), fileName)

    fun registerSubtitle(url: String, headers: Headers): String =
        add(Target(url, headers, toWebVtt = true), "sub.vtt")

    // The file name is only for players that pick a demuxer by extension
    private fun add(target: Target, fileName: String?): String {
        val token = UUID.randomUUID().toString().replace("-", "")
        targets[token] = target
        return PATH + token + fileName?.let { "/$it" }.orEmpty()
    }

    fun target(path: String): Target? = targets[path.removePrefix(PATH).substringBefore('/')]

    fun clear() = targets.clear()

    fun isPlaylist(url: String, contentType: String?): Boolean {
        val type = contentType.orEmpty().lowercase()
        return "mpegurl" in type || url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
    }

    private val uriAttribute = Regex("""URI="([^"]+)"""")

    /** Points every URL in an HLS [playlist] at the proxy, resolved against [baseUrl]. */
    fun rewritePlaylist(playlist: String, baseUrl: String, headers: Headers, origin: String = ""): String {
        val base = baseUrl.toHttpUrlOrNull()
        // Set by the tag before a URI line: a variant playlist or a segment
        var variantNext = false
        fun proxied(reference: String, fileName: String): String {
            val absolute = base?.resolve(reference)?.toString() ?: reference
            return origin + register(absolute, headers, fileName.takeIf { origin.isNotEmpty() })
        }
        fun segmentName(reference: String): String {
            val ext = reference.substringBefore('?').substringAfterLast('.', "").lowercase()
            return "seg." + (ext.takeIf { it in setOf("ts", "m4s", "mp4", "aac", "m4a", "vtt") } ?: "ts")
        }
        return playlist.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    if (trimmed.startsWith("#EXT-X-STREAM-INF")) variantNext = true
                    val name = when {
                        trimmed.startsWith("#EXT-X-KEY") -> "key.key"
                        trimmed.startsWith("#EXT-X-MAP") -> "init.mp4"
                        else -> "index.m3u8"
                    }
                    uriAttribute.replace(line) { "URI=\"${proxied(it.groupValues[1], name)}\"" }
                }
                else -> proxied(trimmed, if (variantNext) "index.m3u8" else segmentName(trimmed))
                    .also { variantNext = false }
            }
        }
    }

    /** Answers a Cast device's request for a registered target, passing its range through. */
    fun serve(session: IHTTPSession, client: OkHttpClient): Response {
        val target = target(session.uri)
            ?: return NanoHTTPD.newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Unknown stream")
        target.content?.let { (body, type) ->
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, type, body)
        }
        val request = Request.Builder()
            .url(target.url)
            .headers(target.headers)
            .apply {
                // ANK: VLC asks for ranges, but playlists and subtitles get rewritten so they must be whole
                val rewritten = target.toWebVtt || session.uri.endsWith(".m3u8")
                if (!rewritten) session.headers["range"]?.let { header("Range", it) }
            }
            .build()
        val upstream = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            return NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST, "text/plain", e.message.orEmpty())
        }
        val status = Response.Status.lookup(upstream.code) ?: Response.Status.INTERNAL_ERROR
        val contentType = upstream.header("Content-Type")
        if (upstream.isSuccessful && target.toWebVtt) {
            val text = upstream.use { it.body.string() }
            return NanoHTTPD.newFixedLengthResponse(status, "text/vtt; charset=utf-8", HlsText.toWebVtt(text))
        }
        val looksLikePlaylist = upstream.isSuccessful &&
            (isPlaylist(target.url, contentType) || upstream.peekBody(7).string() == "#EXTM3U")
        if (looksLikePlaylist) {
            val text = upstream.use { it.body.string() }
            val finalUrl = upstream.request.url.toString()
            return NanoHTTPD.newFixedLengthResponse(
                Response.Status.OK,
                "application/vnd.apple.mpegurl",
                rewritePlaylist(
                    text,
                    finalUrl,
                    target.headers,
                    session.headers["host"]?.let { "http://$it" }.orEmpty(),
                ),
            )
        }
        val body = upstream.body
        val length = body.contentLength()
        val mime = contentType ?: "application/octet-stream"
        val response = if (length >= 0) {
            NanoHTTPD.newFixedLengthResponse(status, mime, body.byteStream(), length)
        } else {
            NanoHTTPD.newChunkedResponse(status, mime, body.byteStream())
        }
        listOf("Content-Range", "Accept-Ranges").forEach { name ->
            upstream.header(name)?.let { response.addHeader(name, it) }
        }
        response.addHeader("Access-Control-Allow-Origin", "*")
        return response
    }
}
// ANK <--
