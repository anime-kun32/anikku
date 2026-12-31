package eu.kanade.tachiyomi.util

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException

// ANK -->
/**
 * Gives an external player a local URL for a stream. Everything goes through [CastProxy], so the player
 * needs none of the source's headers, and separate HLS audio and subtitles are joined into one playlist.
 */
object HlsMuxer {
    private const val MAX_TIMELINES = 30
    private const val PTS_SEARCH_BYTES = 256 * 1024L
    private const val PLAYLIST_TYPE = "application/vnd.apple.mpegurl"

    /**
     * Returns [video] pointing at [origin] (the local server), and throws with the reason if it can't.
     * With [embedSubtitles] the subtitles also go into the playlist as WebVTT. Blocking.
     */
    fun mux(
        video: Video,
        headers: Headers,
        client: OkHttpClient,
        origin: String,
        embedSubtitles: Boolean,
        onStep: (String) -> Unit = {},
        onWarning: (String) -> Unit = {},
        subtitleDelayMs: Long = 0,
    ): Video {
        onStep("Loading video playlist")
        val (playlist, finalUrl) = fetch(client, video.videoUrl, headers, "Video")

        // Fetched once, for both the sidecar files and the playlist
        val sources = video.subtitleTracks.map { track ->
            try {
                val text = download(client, track.url, headers)
                // Only streams that bring their own audio have needed this
                val delay = if (video.audioTracks.isEmpty()) 0 else subtitleDelayMs
                track to if (delay == 0L) text else HlsText.shift(text, delay)
            } catch (e: IOException) {
                onWarning("Subtitle ${track.lang} failed: ${e.message}")
                track to null
            }
        }
        // Originals (styled ASS included) for players that take subtitles as intent extras
        val subtitleExtras = sources.map { (track, text) ->
            val ext = track.url.substringBefore('?').substringAfterLast('.').lowercase()
                .takeIf { it in setOf("ass", "ssa", "srt", "vtt") } ?: "vtt"
            val local = if (text != null) {
                CastProxy.registerContent(text, "text/plain; charset=utf-8", "sub.$ext")
            } else {
                CastProxy.register(track.url, headers, "sub.$ext")
            }
            track.copy(url = origin + local)
        }
        fun proxied(url: String) = video.copy(
            videoUrl = url,
            headers = Headers.headersOf(),
            subtitleTracks = subtitleExtras,
            audioTracks = emptyList(),
        )

        // Not HLS (mp4, mkv...): proxy the file itself
        if (playlist == null) {
            if (video.audioTracks.isNotEmpty()) onWarning("Video isn't HLS, so external audio was left out")
            val ext = finalUrl.substringBefore('?').substringAfterLast('.').lowercase()
                .takeIf { it in setOf("mp4", "mkv", "webm") } ?: "mp4"
            return proxied(origin + CastProxy.register(video.videoUrl, headers, "video.$ext"))
        }
        val text: String = playlist
        val isMaster = HlsText.isMaster(text)
        // Raw audio files can't be listed as HLS renditions. A broken track is dropped on its own
        val audios = video.audioTracks.mapIndexedNotNull { index, track ->
            onStep("Checking audio ${index + 1} of ${video.audioTracks.size}")
            val failure = try {
                if (fetch(client, track.url, headers, "Audio").first == null) "not an HLS playlist" else null
            } catch (e: InterruptedIOException) {
                // Slow isn't broken: keep the track, the player asks for it again anyway
                onWarning("Audio '${track.lang}' is slow to answer, added it unchecked")
                null
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (failure != null) {
                onWarning("Audio '${track.lang}' left out: $failure")
                null
            } else {
                HlsText.Rendition(track.lang, origin + CastProxy.register(track.url, headers, "audio.m3u8"))
            }
        }

        val subtitles = if (!embedSubtitles || video.subtitleTracks.isEmpty()) {
            emptyList()
        } else {
            onStep("Preparing subtitles")
            // Only needed for timing, so a failure here isn't worth losing anything over
            val media = runCatching {
                if (isMaster) {
                    val variant = HlsText.firstVariant(text)?.let { finalUrl.toHttpUrl().resolve(it) }
                    variant?.let { fetch(client, it.toString(), headers, "Video variant") }
                } else {
                    text to finalUrl
                }
            }.getOrNull()
            val playlistText = media?.first.orEmpty()
            val segments = HlsText.segments(playlistText)
                .ifEmpty { listOf(HlsText.Segment("", 36000.0, false)) }
            val startPts = media?.let { startPts(client, playlistText, it.second, segments, headers) }.orEmpty()
            sources.mapNotNull { (track, source) ->
                if (source == null) return@mapNotNull null
                val uris = HlsText.segmentVtt(HlsText.toWebVtt(source), segments, startPts).map {
                    origin + CastProxy.registerContent(it, "text/vtt; charset=utf-8", "sub.vtt")
                }
                val playlist = HlsText.subtitlePlaylist(uris, segments)
                HlsText.Rendition(track.lang, origin + CastProxy.registerContent(playlist, PLAYLIST_TYPE, "subs.m3u8"))
            }
        }

        // Nothing to join: the playlist only needs proxying
        if (audios.isEmpty() && subtitles.isEmpty()) {
            return proxied(origin + CastProxy.register(video.videoUrl, headers, "video.m3u8"))
        }

        onStep("Building playlist")
        val videoPart = if (isMaster) {
            CastProxy.rewritePlaylist(text, finalUrl, headers, origin)
        } else {
            origin + CastProxy.register(video.videoUrl, headers, "video.m3u8")
        }
        val master = HlsText.master(videoPart, isMaster, audios, subtitles, video.bitrate ?: 8_000_000)
        return proxied(origin + CastProxy.registerContent(master, PLAYLIST_TYPE, "master.m3u8"))
    }

    private fun download(client: OkHttpClient, url: String, headers: Headers): String =
        client.newCall(Request.Builder().url(url).headers(headers).build()).execute().use {
            if (!it.isSuccessful) throw IOException("HTTP ${it.code}")
            it.body.string()
        }

    /**
     * The first video timestamp of each timeline, by segment index. Empty if any can't be read (fMP4,
     * encrypted segments), as mapping only some of them would put the rest out of step.
     */
    private fun startPts(
        client: OkHttpClient,
        playlist: String,
        url: String,
        segments: List<HlsText.Segment>,
        headers: Headers,
    ): Map<Int, Long> {
        val starts = HlsText.timelineStarts(segments)
        val encrypted = playlist.lineSequence().any { it.startsWith("#EXT-X-KEY") && "METHOD=NONE" !in it }
        val sliced = "#EXT-X-BYTERANGE" in playlist && starts.size > 1
        if (encrypted || sliced || "#EXT-X-MAP" in playlist || starts.size > MAX_TIMELINES) return emptyMap()
        val found = starts.mapNotNull { index ->
            runCatching {
                val segment = checkNotNull(url.toHttpUrl().resolve(segments[index].uri))
                client.newCall(Request.Builder().url(segment).headers(headers).build()).execute().use {
                    check(it.isSuccessful)
                    HlsText.firstVideoPts(it.peekBody(PTS_SEARCH_BYTES).bytes())
                }
            }.getOrNull()?.let { index to it }
        }
        return if (found.size == starts.size) found.toMap() else emptyMap()
    }

    /** The playlist text (null if [url] is something else) and the address after redirects. */
    private fun fetch(client: OkHttpClient, url: String, headers: Headers, what: String): Pair<String?, String> {
        require(url.startsWith("http")) { "$what isn't a web stream" }
        val request = Request.Builder().url(url).headers(headers).build()
        fun attempt() = client.newCall(request).execute().use {
            check(it.isSuccessful) { "$what failed with HTTP ${it.code}" }
            // Peek first, so a whole video file is never read into memory
            val start = it.peekBody(64).string().removePrefix("\uFEFF").trimStart()
            val text = if (start.startsWith("#EXTM3U")) it.body.string().removePrefix("\uFEFF").trimStart() else null
            text to it.request.url.toString()
        }
        // Source proxies are often slow on the first hit and quick on the next
        return try {
            attempt()
        } catch (e: InterruptedIOException) {
            try {
                attempt()
            } catch (again: InterruptedIOException) {
                throw InterruptedIOException("$what timed out twice").apply { initCause(again) }
            }
        }
    }
}
// ANK <--
