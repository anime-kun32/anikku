package eu.kanade.tachiyomi.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class HlsTextTest {

    private val six = HlsText.Segment("a.ts", 6.0, false)

    private fun vtt(vararg cues: Pair<String, String>) =
        "WEBVTT\n\n" + cues.joinToString("") { "${it.first}\n${it.second}\n\n" }

    private fun cueTexts(segment: String) =
        segment.lines().filter { it.length == 1 }

    @Test
    fun `cue spanning a boundary is in both segments with its full times`() {
        val parts = HlsText.segmentVtt(vtt("00:00:05.000 --> 00:00:07.000" to "A"), listOf(six, six))
        assertEquals(listOf(true, true), parts.map { "00:00:05.000 --> 00:00:07.000" in it })
    }

    @Test
    fun `cue starting on a boundary is only in the later segment`() {
        val parts = HlsText.segmentVtt(vtt("00:00:06.000 --> 00:00:07.000" to "A"), listOf(six, six))
        assertEquals(listOf(emptyList(), listOf("A")), parts.map(::cueTexts))
    }

    @Test
    fun `long cue covers every segment it is shown in`() {
        val parts = HlsText.segmentVtt(vtt("00:00:01.000 --> 00:00:17.000" to "A"), List(4) { six })
        assertEquals(listOf(1, 1, 1, 0), parts.map { cueTexts(it).size })
    }

    @Test
    fun `timestamp map restarts after a discontinuity`() {
        val segments = listOf(six, six, six.copy(discontinuity = true), six)
        val parts = HlsText.segmentVtt(vtt(), segments, mapOf(0 to 126000L, 2 to 900L))
        val first = "X-TIMESTAMP-MAP=MPEGTS:126000,LOCAL:00:00:00.000"
        val second = "X-TIMESTAMP-MAP=MPEGTS:900,LOCAL:00:00:12.000"
        assertEquals(listOf(first, first, second, second), parts.map { it.lines()[1] })
        assertEquals(listOf(0, 2), HlsText.timelineStarts(segments))
    }

    @Test
    fun `playlist keeps the video's durations and discontinuities`() {
        val video = "#EXTM3U\n#EXTINF:6.006,\na.ts\n#EXT-X-DISCONTINUITY\n#EXTINF:4.5,\nb.ts\n"
        val playlist = HlsText.subtitlePlaylist(listOf("1", "2"), HlsText.segments(video))
        assertEquals(true, "#EXTINF:6.006,\n1\n#EXT-X-DISCONTINUITY\n#EXTINF:4.5,\n2\n" in playlist)
    }

    @Test
    fun `playlist cues are unshifted and sidecar cues can be shifted`() {
        val source = "1\n00:00:05,000 --> 00:00:07,000\nA\n"
        val converted = HlsText.toWebVtt(source)
        assertEquals(true, "00:00:05.000 --> 00:00:07.000" in HlsText.segmentVtt(converted, listOf(six)).single())
        assertEquals(true, "00:00:04,000 --> 00:00:06,000" in HlsText.shift(source, -1000))
    }

    @Test
    fun `reads the video timestamp from a segment with a junk prefix`() {
        val data = ByteArray(7 + 188 * 3)
        repeat(3) { data[7 + 188 * it] = 0x47 }
        // PES start, video stream, PTS 126000
        val header = intArrayOf(0x40, 0, 0x10, 0, 0, 1, 0xE0, 0, 0, 0x80, 0x80, 5, 0x21, 0, 0x07, 0xD8, 0x61)
        header.forEachIndexed { i, value -> data[8 + i] = value.toByte() }
        assertEquals(126000L, HlsText.firstVideoPts(data))
    }
}
