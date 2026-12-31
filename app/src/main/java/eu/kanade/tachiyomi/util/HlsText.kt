package eu.kanade.tachiyomi.util

// ANK -->
/** Pure text helpers that glue separate HLS video, audio and subtitle streams into one master playlist. */
object HlsText {

    data class Rendition(val name: String, val uri: String)

    private val groupAttribute = Regex(""",(AUDIO|SUBTITLES)="[^"]*"""")
    private val extInf = Regex("""^#EXTINF:\s*([0-9.]+)""")

    fun isMaster(playlist: String) = "#EXT-X-STREAM-INF" in playlist

    /** Total length in seconds of a media playlist. */
    fun duration(playlist: String): Double = playlist.lineSequence()
        .sumOf { extInf.find(it.trim())?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0 }

    fun firstVariant(master: String): String? {
        val lines = master.lines().map { it.trim() }
        val start = lines.indexOfFirst { it.startsWith("#EXT-X-STREAM-INF") }
        if (start < 0) return null
        return lines.drop(start + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
    }

    /**
     * Builds the master playlist. [video] is either an already rewritten master playlist, or the
     * URI of a single media playlist when [videoIsMaster] is false.
     */
    fun master(
        video: String,
        videoIsMaster: Boolean,
        audios: List<Rendition>,
        subtitles: List<Rendition>,
        bandwidth: Int,
    ): String {
        val media = renditions("AUDIO", "aud", audios) + renditions("SUBTITLES", "sub", subtitles)
        val groups = buildString {
            if (audios.isNotEmpty()) append(",AUDIO=\"aud\"")
            if (subtitles.isNotEmpty()) append(",SUBTITLES=\"sub\"")
        }
        if (!videoIsMaster) {
            return (listOf("#EXTM3U") + media + "#EXT-X-STREAM-INF:BANDWIDTH=$bandwidth$groups" + video)
                .joinToString("\n", postfix = "\n")
        }
        val lines = video.lines()
            // The extension's audio tracks replace whatever the master listed
            .filterNot { audios.isNotEmpty() && it.startsWith("#EXT-X-MEDIA:") && "TYPE=AUDIO" in it }
            .map { line ->
                if (!line.startsWith("#EXT-X-STREAM-INF")) return@map line
                var out = line.trimEnd()
                if (audios.isNotEmpty()) out = out.replace(Regex(""",AUDIO="[^"]*""""), "")
                if (subtitles.isNotEmpty()) out = out.replace(Regex(""",SUBTITLES="[^"]*""""), "")
                out + groups
            }
        return (listOf(lines.first()) + media + lines.drop(1)).joinToString("\n")
    }

    private fun renditions(type: String, group: String, list: List<Rendition>): List<String> {
        val used = mutableSetOf<String>()
        return list.mapIndexed { index, item ->
            val clean = item.name.replace("\"", "'").replace("\n", " ").ifBlank { "Track ${index + 1}" }
            var name = clean
            var n = 2
            while (!used.add(name)) name = "$clean ${n++}"
            val default = if (index == 0) "YES" else "NO"
            "#EXT-X-MEDIA:TYPE=$type,GROUP-ID=\"$group\",NAME=\"$name\",DEFAULT=$default," +
                "AUTOSELECT=$default,URI=\"${item.uri}\""
        }
    }

    data class Segment(val uri: String, val duration: Double, val discontinuity: Boolean)

    /** The segments of a media playlist. */
    fun segments(playlist: String): List<Segment> {
        var duration: Double? = null
        var discontinuity = false
        val result = mutableListOf<Segment>()
        playlist.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            when {
                line == "#EXT-X-DISCONTINUITY" -> discontinuity = true
                line.startsWith("#EXTINF") -> duration = extInf.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                !line.startsWith("#") -> {
                    duration?.let { result += Segment(line, it, discontinuity) }
                    duration = null
                    discontinuity = false
                }
            }
        }
        return result
    }

    /** Segments where the video's timestamps start over: the first one, and each one after a discontinuity. */
    fun timelineStarts(segments: List<Segment>): List<Int> =
        segments.indices.filter { it == 0 || segments[it].discontinuity }

    private val cueTime = Regex("""((?:\d+:)?\d{2}:\d{2}\.\d{3})\s*-->\s*((?:\d+:)?\d{2}:\d{2}\.\d{3})""")

    private fun seconds(time: String) = time.split(":").fold(0.0) { total, part -> total * 60 + part.toDouble() }

    /**
     * Cuts a WebVTT file into one file per video segment. Each holds every cue shown during it, with
     * the cue's full original times, as RFC 8216 section 3.5 requires.
     *
     * [startPts] has the first video timestamp of each timeline in [timelineStarts]. Each file then
     * says which of those timestamps its timeline begins at. Without it players assume zero.
     */
    fun segmentVtt(vtt: String, segments: List<Segment>, startPts: Map<Int, Long> = emptyMap()): List<String> {
        val cues = vtt.replace("\r\n", "\n").split(Regex("\n{2,}")).mapNotNull { block ->
            cueTime.find(block)?.let { Triple(seconds(it.groupValues[1]), seconds(it.groupValues[2]), block.trim()) }
        }
        var from = 0.0
        var header = "WEBVTT\n\n"
        return segments.mapIndexed { index, segment ->
            startPts[index]?.let {
                header = "WEBVTT\nX-TIMESTAMP-MAP=MPEGTS:$it,LOCAL:${clock(from)}\n\n"
            }
            val start = from
            from += segment.duration
            val to = if (index == segments.lastIndex) Double.MAX_VALUE else from
            header + cues.filter { it.first < to && it.second > start }.joinToString("") { it.third + "\n\n" }
        }
    }

    private fun clock(seconds: Double): String {
        val ms = kotlin.math.round(seconds * 1000).toLong()
        return listOf(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60)
            .joinToString(":") { it.toString().padStart(2, '0') } + "." + (ms % 1000).toString().padStart(3, '0')
    }

    /** A playlist with the same segment lengths and discontinuities as the video's. */
    fun subtitlePlaylist(uris: List<String>, segments: List<Segment>): String {
        val target = kotlin.math.ceil(segments.maxOfOrNull { it.duration } ?: 6.0).toLong()
        val body = uris.indices.joinToString("") {
            val gap = if (segments[it].discontinuity) "#EXT-X-DISCONTINUITY\n" else ""
            "$gap#EXTINF:${segments[it].duration},\n${uris[it]}\n"
        }
        return "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:$target\n" +
            "#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n$body#EXT-X-ENDLIST\n"
    }

    /** First video timestamp in the start of an MPEG-TS segment, or null if it isn't readable TS. */
    fun firstVideoPts(data: ByteArray): Long? {
        fun at(i: Int) = data[i].toInt() and 0xFF
        // Some hosts put junk (a fake image header) before the first packet
        var packet = (0 until data.size - 376).firstOrNull {
            at(it) == 0x47 && at(it + 188) == 0x47 && at(it + 376) == 0x47
        } ?: return null
        while (packet + 188 <= data.size) {
            var p = packet + 4
            if (at(packet + 3) and 0x20 != 0) p += 1 + at(packet + 4)
            val startsPes = at(packet + 1) and 0x40 != 0 && p + 14 <= packet + 188 &&
                at(p) == 0 && at(p + 1) == 0 && at(p + 2) == 1
            if (startsPes && at(p + 3) in 0xE0..0xEF && at(p + 7) and 0x80 != 0) {
                return ((at(p + 9) shr 1 and 7).toLong() shl 30) or (at(p + 10).toLong() shl 22) or
                    ((at(p + 11) shr 1).toLong() shl 15) or (at(p + 12).toLong() shl 7) or
                    (at(p + 13) shr 1).toLong()
            }
            packet += 188
        }
        return null
    }

    // SRT/VTT: (00:)00:00,000 and ASS/SSA: 0:00:00.00
    private val stamp = Regex("""(?<![\d:])(?:(\d{1,2}):)?(\d{2}):(\d{2})([.,])(\d{2,3})(?!\d)""")
    private val timingLine = Regex("""-->|^(Dialogue|Comment):""")

    /** Moves every cue in an SRT, VTT or ASS/SSA file by [ms]; negative shows them sooner. */
    fun shift(text: String, ms: Long): String = text.lines().joinToString("\n") { line ->
        if (!timingLine.containsMatchIn(line)) return@joinToString line
        // ASS has two timestamps before the dialogue text, which must be left alone
        var left = 2
        stamp.replace(line) { match ->
            if (left-- <= 0) return@replace match.value
            val (hours, minutes, seconds, separator, fraction) = match.destructured
            val scale = if (fraction.length == 2) 10 else 1
            val total = (hours.ifEmpty { "0" }.toLong() * 3600 + minutes.toLong() * 60 + seconds.toLong()) * 1000 +
                fraction.toLong() * scale
            val moved = (total + ms).coerceAtLeast(0)
            val h = (moved / 3_600_000).toString().let { if (hours.length == 1) it else it.padStart(2, '0') }
            val m = (moved / 60_000 % 60).toString().padStart(2, '0')
            val s = (moved / 1000 % 60).toString().padStart(2, '0')
            val f = (moved % 1000 / scale).toString().padStart(fraction.length, '0')
            if (hours.isEmpty() && moved < 3_600_000) "$m:$s$separator$f" else "$h:$m:$s$separator$f"
        }
    }

    /** Converts SRT or ASS/SSA to WebVTT, the only subtitle format HLS players reliably read. */
    fun toWebVtt(text: String): String {
        val source = text.removePrefix("\uFEFF").replace("\r\n", "\n")
        return when {
            source.startsWith("WEBVTT") -> source
            "[Events]" in source -> assToVtt(source)
            else -> "WEBVTT\n\n" + source.replace(Regex("""(\d{2}:\d{2}:\d{2}),(\d{3})"""), "$1.$2")
        }
    }

    private fun assToVtt(source: String): String {
        var format = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
        var inEvents = false
        val cues = mutableListOf<Triple<Long, Long, String>>()
        source.lineSequence().forEach { line ->
            if (line.startsWith("[")) inEvents = line.trim() == "[Events]"
            if (!inEvents) return@forEach
            if (line.startsWith("Format:")) {
                format = line.removePrefix("Format:").split(",").map { it.trim().lowercase() }
            }
            if (!line.startsWith("Dialogue:")) return@forEach
            val fields = line.removePrefix("Dialogue:").trim().split(",", limit = format.size)
            if (fields.size < format.size) return@forEach
            val raw = fields[format.indexOf("text")]
            // \p1 and up are vector drawings, not words
            if (Regex("""\\p[1-9]""").containsMatchIn(raw)) return@forEach
            val words = raw.replace(Regex("""\{[^}]*\}"""), "")
                .replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " ")
                .replace("&", "&amp;").replace("<", "&lt;")
                .lines().filter { it.isNotBlank() }.joinToString("\n")
            val start = assTime(fields[format.indexOf("start")]) ?: return@forEach
            val end = assTime(fields[format.indexOf("end")]) ?: return@forEach
            if (words.isNotEmpty()) cues += Triple(start, end, words)
        }
        return "WEBVTT\n\n" + cues.sortedBy { it.first }
            .joinToString("") { (start, end, words) -> "${vttTime(start)} --> ${vttTime(end)}\n$words\n\n" }
    }

    private fun assTime(value: String): Long? {
        val parts = value.trim().split(":")
        if (parts.size != 3) return null
        val hours = parts[0].toLongOrNull() ?: return null
        val minutes = parts[1].toLongOrNull() ?: return null
        val seconds = parts[2].toDoubleOrNull() ?: return null
        return (hours * 3600 + minutes * 60) * 1000 + Math.round(seconds * 1000)
    }

    private fun vttTime(ms: Long) = listOf(ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60)
        .joinToString(":") { it.toString().padStart(2, '0') } + "." + (ms % 1000).toString().padStart(3, '0')
}
// ANK <--
