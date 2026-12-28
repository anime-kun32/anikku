package eu.kanade.tachiyomi.data.track.anilist

import android.net.Uri
import androidx.core.net.toUri
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.anilist.dto.ALAddAnimeResult
import eu.kanade.tachiyomi.data.track.anilist.dto.ALAnimeMetadata
import eu.kanade.tachiyomi.data.track.anilist.dto.ALCurrentUserResult
import eu.kanade.tachiyomi.data.track.anilist.dto.ALIdSearchResult
import eu.kanade.tachiyomi.data.track.anilist.dto.ALOAuth
import eu.kanade.tachiyomi.data.track.anilist.dto.ALSearchResult
import eu.kanade.tachiyomi.data.track.anilist.dto.ALUserListAnimeQueryResult
import eu.kanade.tachiyomi.data.track.anilist.dto.ALUserMangaListQueryResult
import eu.kanade.tachiyomi.data.track.model.TrackMangaMetadata
import eu.kanade.tachiyomi.data.track.model.TrackSearch
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import eu.kanade.tachiyomi.network.jsonMime
import eu.kanade.tachiyomi.network.parseAs
import eu.kanade.tachiyomi.util.lang.htmlDecode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import tachiyomi.core.common.util.lang.withIOContext
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.minutes
import tachiyomi.domain.track.model.Track as DomainTrack

class AnilistApi(val client: OkHttpClient, interceptor: AnilistInterceptor, private val json: Json) {

    private val authClient = client.newBuilder()
        .addInterceptor(interceptor)
        // AniList is capped at 30 requests a minute while degraded, not the documented 90
        .rateLimit(permits = 25, period = 1.minutes)
        // The cap is per IP, so it can still be hit: wait as long as asked, then try once more
        .addInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code != 429) return@addInterceptor response
            val wait = response.header("Retry-After")?.toLongOrNull() ?: 60L
            response.close()
            Thread.sleep(wait.coerceIn(1L, 60L) * 1000)
            chain.proceed(chain.request())
        }
        .build()

    suspend fun addLibAnime(track: Track): Track {
        return withIOContext {
            val query = $$"""
            |mutation AddAnime($animeId: Int, $progress: Int, $status: MediaListStatus, $private: Boolean) {
                |SaveMediaListEntry (mediaId: $animeId, progress: $progress, status: $status, private: $private) {
                |   id
                |   status
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("animeId", track.remote_id)
                    put("progress", track.last_episode_seen.toInt())
                    put("status", track.toApiStatus())
                    put("private", track.private)
                }
            }
            with(json) {
                authClient.newCall(
                    POST(
                        API_URL,
                        body = payload.toString().toRequestBody(jsonMime),
                    ),
                )
                    .awaitSuccess()
                    .parseAs<ALAddAnimeResult>()
                    .let {
                        track.library_id = it.data.entry.id
                        track
                    }
            }
        }
    }

    suspend fun updateLibAnime(track: Track): Track {
        return withIOContext {
            val query = $$"""
            |mutation UpdateAnime(
                |$listId: Int, $progress: Int, $status: MediaListStatus, $private: Boolean,
                |$score: Int, $startedAt: FuzzyDateInput, $completedAt: FuzzyDateInput
            |) {
                |SaveMediaListEntry(
                    |id: $listId, progress: $progress, status: $status, private: $private,
                    |scoreRaw: $score, startedAt: $startedAt, completedAt: $completedAt
                |) {
                    |id
                    |status
                    |progress
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("listId", track.library_id)
                    put("progress", track.last_episode_seen.toInt())
                    put("status", track.toApiStatus())
                    put("score", track.score.toInt())
                    put("startedAt", createDate(track.started_watching_date))
                    put("completedAt", createDate(track.finished_watching_date))
                    put("private", track.private)
                }
            }
            authClient.newCall(POST(API_URL, body = payload.toString().toRequestBody(jsonMime)))
                .awaitSuccess()
            track
        }
    }

    suspend fun deleteLibAnime(track: DomainTrack) {
        withIOContext {
            val query = $$"""
            |mutation DeleteAnime($listId: Int) {
                |DeleteMediaListEntry(id: $listId) {
                    |deleted
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("listId", track.libraryId)
                }
            }
            authClient.newCall(POST(API_URL, body = payload.toString().toRequestBody(jsonMime)))
                .awaitSuccess()
        }
    }

    suspend fun search(search: String): List<TrackSearch> {
        return withIOContext {
            val query = $$"""
            |query Search($query: String) {
                |Page (perPage: 50) {
                    |media(search: $query, type: ANIME) {
                        |id
                        |studios {
                            |nodes {
                                |name
                            |}
                        |}
                        |staff {
                            |edges {
                                |role
                                |id
                                |node {
                                    |name {
                                        |full
                                        |userPreferred
                                        |native
                                    |}
                                |}
                            |}
                        |}
                        |title {
                            |userPreferred
                        |}
                        |coverImage {
                            |large
                        |}
                        |format
                        |status
                        |episodes
                        |description
                        |startDate {
                            |year
                            |month
                            |day
                        |}
                        |averageScore
                    |}
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("query", search)
                }
            }
            with(json) {
                authClient.newCall(
                    POST(
                        API_URL,
                        body = payload.toString().toRequestBody(jsonMime),
                    ),
                )
                    .awaitSuccess()
                    .parseAs<ALSearchResult>()
                    .data.page.media
                    .map { it.toALAnime().toTrackSearch() }
            }
        }
    }

    suspend fun searchById(id: String): TrackSearch {
        val remoteId = id.toIntOrNull() ?: throw IllegalArgumentException("Invalid AniList ID: $id")
        return withIOContext {
            val query = $$"""
            |query ($animeId: Int!) {
                |Media (id: $animeId, type: ANIME) {
                    |id
                    |studios { nodes { name } }
                    |staff { edges { role node { name { full userPreferred native } } } }
                    |title { userPreferred }
                    |coverImage { large }
                    |format
                    |status
                    |episodes
                    |description
                    |startDate { year month day }
                    |averageScore
                |}
            |}
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") { put("animeId", remoteId) }
            }
            with(json) {
                authClient.newCall(POST(API_URL, body = payload.toString().toRequestBody(jsonMime)))
                    .awaitSuccess()
                    .parseAs<ALIdSearchResult>()
                    .data.media.toALAnime().toTrackSearch()
            }
        }
    }

    suspend fun getStructuredRelations(mediaId: Long) = withIOContext {
        val payload = buildJsonObject {
            put(
                "query",
                "query { Media(id: $mediaId, type: ANIME) { relations { edges { relationType(version: 2) " +
                    "node { id type title { userPreferred romaji english } siteUrl coverImage { large } } } } } }",
            )
        }
        with(json) {
            client.newCall(POST(API_URL, body = payload.toString().toRequestBody(jsonMime)))
                .awaitSuccess()
                .parseAs<JsonObject>()
                .toStructuredRelations()
        }
    }

    suspend fun findLibAnime(track: Track, userid: Int): Track? {
        return withIOContext {
            val query = $$"""
            |query ($id: Int!, $anime_id: Int!) {
                |Page {
                    |mediaList(userId: $id, type: ANIME, mediaId: $anime_id) {
                        |id
                        |status
                        |scoreRaw: score(format: POINT_100)
                        |progress
                        |private
                        |startedAt {
                            |year
                            |month
                            |day
                        |}
                        |completedAt {
                            |year
                            |month
                            |day
                        |}
                        |media {
                            |id
                            |title {
                                |userPreferred
                            |}
                            |coverImage {
                                |large
                            |}
                            |format
                            |status
                            |episodes
                            |description
                            |startDate {
                                |year
                                |month
                                |day
                            |}
                            |studios {
                                |nodes {
                                    |name
                                |}
                            |}
                            |staff {
                                |edges {
                                    |role
                                    |id
                                    |node {
                                        |name {
                                            |full
                                            |userPreferred
                                            |native
                                        |}
                                    |}
                                |}
                            |}
                        |}
                    |}
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("id", userid)
                    put("anime_id", track.remote_id)
                }
            }
            with(json) {
                authClient.newCall(
                    POST(
                        API_URL,
                        body = payload.toString().toRequestBody(jsonMime),
                    ),
                )
                    .awaitSuccess()
                    .parseAs<ALUserListAnimeQueryResult>()
                    .data.page.mediaList
                    .map { it.toALUserAnime() }
                    .firstOrNull()
                    ?.toTrack()
            }
        }
    }

    suspend fun getLibAnime(track: Track, userId: Int): Track {
        return findLibAnime(track, userId) ?: throw Exception("Could not find anime")
    }

    suspend fun getPaginatedMangaList(page: Int, statusId: Long, userId: Int): List<TrackMangaMetadata> {
        return withIOContext {
            val query = """
                |query (${ '$' }id: Int!, ${ '$' }page: Int!, ${ '$' }status: MediaListStatus!) {
                |  Page(perPage: 50, page: ${ '$' }page) {
                |    mediaList(userId: ${ '$' }id, type: ANIME, status: ${ '$' }status) {
                |      media { id title { userPreferred } coverImage { large } }
                |    }
                |  }
                |}
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("id", userId)
                    put("page", page)
                    put("status", statusId.toAnilistStatus())
                }
            }
            with(json) {
                authClient.newCall(POST(API_URL, body = payload.toString().toRequestBody(jsonMime)))
                    .awaitSuccess()
                    .parseAs<ALUserMangaListQueryResult>()
                    .data.page.mediaList
                    .map { entry ->
                        TrackMangaMetadata(
                            remoteId = entry.media.id,
                            title = entry.media.title.userPreferred,
                            thumbnailUrl = entry.media.coverImage.large,
                        )
                    }
            }
        }
    }

    private fun Long.toAnilistStatus() = when (this) {
        Anilist.WATCHING -> "CURRENT"
        Anilist.COMPLETED -> "COMPLETED"
        Anilist.ON_HOLD -> "PAUSED"
        Anilist.DROPPED -> "DROPPED"
        Anilist.PLAN_TO_WATCH -> "PLANNING"
        Anilist.REWATCHING -> "REPEATING"
        else -> "CURRENT"
    }

    fun createOAuth(token: String): ALOAuth {
        return ALOAuth(token, "Bearer", System.currentTimeMillis() + 31536000000, 31536000000)
    }

    suspend fun getCurrentUser(): Pair<Int, String> {
        return withIOContext {
            val query = """
            |query User {
                |Viewer {
                    |id
                    |mediaListOptions {
                        |scoreFormat
                    |}
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
            }
            with(json) {
                authClient.newCall(
                    POST(
                        API_URL,
                        body = payload.toString().toRequestBody(jsonMime),
                    ),
                )
                    .awaitSuccess()
                    .parseAs<ALCurrentUserResult>()
                    .let {
                        val viewer = it.data.viewer
                        Pair(viewer.id, viewer.mediaListOptions.scoreFormat)
                    }
            }
        }
    }

    suspend fun getAnimeMetadata(track: DomainTrack): TrackMangaMetadata {
        return withIOContext {
            val query = $$"""
            |query ($animeid: Int!) {
                |Media (id: $animeid) {
                    |id
                    |title {
                        |userPreferred
                    |}
                    |coverImage {
                        |large
                    |}
                    |description
                    |genres
                    |status
                    |studios {
                        |nodes {
                            |name
                        |}
                    |}
                    |staff {
                        |edges {
                            |role
                            |id
                            |node {
                                |name {
                                    |full
                                    |userPreferred
                                    |native
                                |}
                            |}
                        |}
                    |}
                |}
            |}
            |
            """.trimMargin()
            val payload = buildJsonObject {
                put("query", query)
                putJsonObject("variables") {
                    put("animeid", track.remoteId)
                }
            }
            with(json) {
                authClient.newCall(
                    POST(
                        API_URL,
                        body = payload.toString().toRequestBody(jsonMime),
                    ),
                )
                    .awaitSuccess()
                    .parseAs<ALAnimeMetadata>()
                    .let { dto ->
                        val anime = dto.data.media
                        TrackMangaMetadata(
                            remoteId = anime.id,
                            title = anime.title.userPreferred,
                            thumbnailUrl = anime.coverImage.large,
                            description = anime.description?.htmlDecode()?.ifEmpty { null },
                            authors = (
                                anime.studios.nodes.map { it.name } +
                                    anime.staff.edges.mapNotNull { it.getAuthorName() }
                                )
                                .joinToString()
                                .ifEmpty { null },
                            artists = anime.staff.edges.mapNotNull { it.getArtistName() }
                                .joinToString()
                                .ifEmpty { null },
                            genres = anime.genres.filter(String::isNotBlank),
                            status = anime.status.toAnikkuStatus(),
                        )
                    }
            }
        }
    }

    private fun String?.toAnikkuStatus(): Long? = when (this) {
        "RELEASING" -> eu.kanade.tachiyomi.source.model.SManga.ONGOING.toLong()
        "FINISHED" -> eu.kanade.tachiyomi.source.model.SManga.COMPLETED.toLong()
        "HIATUS" -> eu.kanade.tachiyomi.source.model.SManga.ON_HIATUS.toLong()
        "CANCELLED" -> eu.kanade.tachiyomi.source.model.SManga.CANCELLED.toLong()
        else -> null
    }

    private fun createDate(dateValue: Long): JsonObject {
        if (dateValue == 0L) {
            return buildJsonObject {
                put("year", JsonNull)
                put("month", JsonNull)
                put("day", JsonNull)
            }
        }

        val dateTime = ZonedDateTime.ofInstant(Instant.ofEpochMilli(dateValue), ZoneId.systemDefault())
        return buildJsonObject {
            put("year", dateTime.year)
            put("month", dateTime.monthValue)
            put("day", dateTime.dayOfMonth)
        }
    }

    companion object {
        private const val CLIENT_ID = "25261"
        private const val API_URL = "https://graphql.anilist.co/"
        private const val BASE_URL = "https://anilist.co/api/v2/"
        private const val BASE_ANIME_URL = "https://anilist.co/anime/"

        fun animeUrl(mediaId: Long): String {
            return BASE_ANIME_URL + mediaId
        }

        fun authUrl(): Uri = "${BASE_URL}oauth/authorize".toUri().buildUpon()
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("response_type", "token")
            .build()
    }
}
