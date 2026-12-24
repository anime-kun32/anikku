package eu.kanade.tachiyomi.util

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

// ANK -->
/**
 * Hands an external player one URL for a video whose audio and subtitles are separate streams.
 * Everything goes through [CastProxy], so the player needs none of the source's headers.
 */
object HlsMuxer {

    private const val PLAYLIST_TYPE = "application/vnd.apple.mpegurl"

    /**
     * Returns [video] pointing at [origin] (the local server), or null if it isn't HLS and can't be muxed.
     * With [embedSubtitles] the subtitles also go into the playlist as WebVTT. Blocking.
     */
    fun mux(
        video: Video,
        headers: Headers,
        client: OkHttpClient,
        origin: String,
        embedSubtitles: Boolean,
    ): Video? {
        val (text, finalUrl) = fetch(client, video.videoUrl, headers) ?: return null
        val isMaster = HlsText.isMaster(text)
        // Raw audio files can't be listed as HLS renditions
        val audios = video.audioTracks.map { track ->
            if (!isPlaylist(client, track.url, headers)) return null
            HlsText.Rendition(track.lang, origin + CastProxy.register(track.url, headers, "audio.m3u8"))
        }

        val subtitles = if (!embedSubtitles || video.subtitleTracks.isEmpty()) {
            emptyList()
        } else {
            val seconds = if (isMaster) {
                HlsText.firstVariant(text)
                    ?.let { finalUrl.toHttpUrl().resolve(it)?.toString() }
                    ?.let { fetch(client, it, headers) }
                    ?.let { HlsText.duration(it.first) } ?: 0.0
            } else {
                HlsText.duration(text)
            }
            video.subtitleTracks.map { track ->
                val vtt = origin + CastProxy.registerSubtitle(track.url, headers)
                val playlist = HlsText.subtitlePlaylist(vtt, seconds)
                HlsText.Rendition(track.lang, origin + CastProxy.registerContent(playlist, PLAYLIST_TYPE, "subs.m3u8"))
            }
        }

        val videoPart = if (isMaster) {
            CastProxy.rewritePlaylist(text, finalUrl, headers, origin)
        } else {
            origin + CastProxy.register(video.videoUrl, headers, "video.m3u8")
        }
        val master = HlsText.master(videoPart, isMaster, audios, subtitles, video.bitrate ?: 8_000_000)

        return video.copy(
            videoUrl = origin + CastProxy.registerContent(master, PLAYLIST_TYPE, "master.m3u8"),
            headers = Headers.headersOf(),
            // Originals (styled ASS included) for players that take subtitles as intent extras
            subtitleTracks = video.subtitleTracks.map {
                val name = it.url.substringBefore('?').substringAfterLast('/')
                val ext = name.substringAfterLast('.', "").lowercase().takeIf { e -> e in setOf("ass", "ssa", "srt", "vtt") }
                it.copy(url = origin + CastProxy.register(it.url, headers, "sub.${ext ?: "vtt"}"))
            },
            audioTracks = emptyList(),
        )
    }

    private fun isPlaylist(client: OkHttpClient, url: String, headers: Headers): Boolean =
        fetch(client, url, headers) != null

    /** The playlist at [url] and its address after redirects, or null if it isn't a playlist. */
    private fun fetch(client: OkHttpClient, url: String, headers: Headers): Pair<String, String>? {
        if (!url.startsWith("http")) return null
        return runCatching {
            client.newCall(Request.Builder().url(url).headers(headers).build()).execute().use {
                // Peek first, so a whole video file is never read into memory
                if (!it.isSuccessful || !it.peekBody(16).string().removePrefix("\uFEFF").startsWith("#EXTM3U")) {
                    null
                } else {
                    it.body.string() to it.request.url.toString()
                }
            }
        }.getOrNull()
    }
}
// ANK <--
