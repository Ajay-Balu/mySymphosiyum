package com.eddyizm.tempus.hub

import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

// ---------------------------------------------------------------- models

/** One result from the global catalog (YouTube Music through Song Drop). */
data class CatalogItem(
    val type: String = "song",
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    @SerializedName("album_id") val albumId: String? = null,
    val duration: String = "",
    val thumb: String = "",
    val music: Boolean = true,
    /** new | in_library | queued | downloading | scanning | available | failed */
    val state: String = "new",
    @SerializedName("download_id") val downloadId: Long? = null,
    @SerializedName("nd_song_id") val ndSongId: String? = null,
)

/** A Song Drop download tracked by the hub. */
data class HubDownload(
    val id: Long = 0,
    @SerializedName("video_id") val videoId: String = "",
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val thumb: String? = null,
    /** queued | downloading | scanning | available | failed */
    val status: String = "queued",
    val progress: String? = null,
    val error: String? = null,
    @SerializedName("nd_song_id") val ndSongId: String? = null,
    @SerializedName("created_at") val createdAt: Long = 0,
    @SerializedName("updated_at") val updatedAt: Long = 0,
) {
    val isActive get() = status != "available" && status != "failed"
}

/** A song in the recycle bin (deleted from the app, restorable for 30 days). */
data class TrashItem(
    val id: Long = 0,
    @SerializedName("song_id") val songId: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    @SerializedName("cover_art") val coverArt: String? = null,
    @SerializedName("rel_path") val relPath: String = "",
    @SerializedName("deleted_at") val deletedAt: Long = 0,
    @SerializedName("expires_at") val expiresAt: Long = 0,
)

data class DeleteFailure(val id: String = "", val error: String = "")

data class DeleteResult(
    val deleted: List<TrashItem> = emptyList(),
    val failed: List<DeleteFailure> = emptyList(),
)

data class SongIdsBody(@SerializedName("song_ids") val songIds: List<String>)

/** One song in a home chart (JioSaavn / YouTube Music top lists, or your own top songs). */
data class ChartItem(
    val rank: Int = 0,
    val key: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val duration: String = "",
    val thumb: String = "",
    @SerializedName("video_id") val videoId: String? = null,
    /** library | new | in_library | queued | downloading | scanning | available | failed */
    val state: String = "new",
    @SerializedName("nd_song_id") val ndSongId: String? = null,
    @SerializedName("cover_art") val coverArt: String? = null,
    @SerializedName("download_id") val downloadId: Long? = null,
    val plays: Int? = null,
) {
    /** Playable from Navidrome right now. */
    val playable get() = ndSongId != null && (state == "library" || state == "available")
    val busy get() = state == "queued" || state == "downloading" || state == "scanning"
}

data class ChartShelf(
    val id: String = "",
    val title: String = "",
    val subtitle: String = "",
    val source: String = "",
    @SerializedName("in_library") val inLibrary: Int = 0,
    val total: Int = 0,
    val items: List<ChartItem> = emptyList(),
)

data class HomeCharts(
    @SerializedName("updated_at") val updatedAt: Long = 0,
    val shelves: List<ChartShelf> = emptyList(),
)

data class ChartDownloadIn(
    val title: String,
    val artist: String,
    val album: String,
    val thumb: String,
    @SerializedName("video_id") val videoId: String?,
)

data class HubStatus(
    val version: String = "",
    val songdrop: Boolean = false,
    val navidrome: Boolean? = null,
    val features: List<String> = emptyList(),
)

data class PlaySong(
    val id: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    @SerializedName("album_id") val albumId: String?,
    @SerializedName("duration_ms") val durationMs: Long?,
    @SerializedName("cover_art") val coverArt: String?,
)

data class PlayEvent(
    val song: PlaySong,
    @SerializedName("played_ms") val playedMs: Long,
    @SerializedName("end_reason") val endReason: String,
    @SerializedName("source_type") val sourceType: String,
    @SerializedName("source_id") val sourceId: String?,
    @SerializedName("source_name") val sourceName: String?,
    @SerializedName("track_count") val trackCount: Int?,
    @SerializedName("ended_at") val endedAt: Long,
)

data class PlayBatch(val events: List<PlayEvent>)

data class LibSong(
    val id: String = "",
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    @SerializedName("album_id") val albumId: String? = null,
    val duration: Int? = null,
    @SerializedName("cover_art") val coverArt: String? = null,
    val reason: String? = null,
)

data class Suggestion(val title: String? = null, val artist: String? = null)

/** AI similar / prompt-to-playlist / recognition results: songs in Navidrome + downloadable songs. */
data class AiResult(
    val library: List<LibSong> = emptyList(),
    val catalog: List<CatalogItem> = emptyList(),
    @SerializedName("not_found") val notFound: List<Suggestion> = emptyList(),
    val model: String? = null,
    val source: String? = null,
    val name: String? = null,
    val description: String? = null,
)

data class RecognizeMatch(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val year: String? = null,
    val cover: String? = null,
    val link: String? = null,
)

data class RecognizeResult(
    val engine: String? = null,
    val tried: List<String>? = null,
    val match: RecognizeMatch? = null,
    val library: List<LibSong> = emptyList(),
    val catalog: List<CatalogItem> = emptyList(),
)

data class StatsSummary(
    val summary: List<String>? = null,
    val suggestions: List<String>? = null,
    val model: String? = null,
)

data class MetadataSuggestion(
    val current: Map<String, String>? = null,
    val suggestion: Map<String, String>? = null,
    val reason: String? = null,
    val model: String? = null,
)

data class LyricsResult(
    val synced: Boolean = false,
    val lyrics: String? = null,
    val matched: String? = null,
    val embedded: Boolean? = null,
)

data class DupSong(
    val id: String = "",
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val path: String? = null,
    val duration: Int? = null,
    val bitRate: Int? = null,
    val suffix: String? = null,
)

data class Duplicates(val scanned: Int = 0, val groups: List<List<DupSong>> = emptyList())

data class PlayRow(
    val id: Long = 0,
    @SerializedName("song_id") val songId: String = "",
    @SerializedName("ended_at") val endedAt: Long = 0,
    @SerializedName("played_ms") val playedMs: Long = 0,
    @SerializedName("duration_ms") val durationMs: Long? = null,
    val counted: Int = 0,
    val skipped: Int = 0,
    @SerializedName("end_reason") val endReason: String? = null,
    @SerializedName("source_type") val sourceType: String? = null,
    @SerializedName("source_name") val sourceName: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    @SerializedName("cover_art") val coverArt: String? = null,
)

data class SessionRow(
    val id: Long = 0,
    @SerializedName("source_type") val sourceType: String? = null,
    @SerializedName("source_id") val sourceId: String? = null,
    @SerializedName("source_name") val sourceName: String? = null,
    @SerializedName("track_count") val trackCount: Int? = null,
    @SerializedName("started_at") val startedAt: Long = 0,
    @SerializedName("ended_at") val endedAt: Long = 0,
    @SerializedName("songs_played") val songsPlayed: Int = 0,
    @SerializedName("songs_skipped") val songsSkipped: Int = 0,
    @SerializedName("listened_ms") val listenedMs: Long = 0,
    val counted: Int = 0,
    val completion: Double? = null,
)

data class TopRow(
    val id: String = "",
    val title: String? = null,
    val artist: String? = null,
    val name: String? = null,
    @SerializedName("cover_art") val coverArt: String? = null,
    val plays: Int = 0,
    @SerializedName("listened_ms") val listenedMs: Long = 0,
)

data class SongStats(
    val plays: Int = 0,
    val skips: Int = 0,
    @SerializedName("listened_ms") val listenedMs: Long = 0,
    @SerializedName("last_played") val lastPlayed: Long? = null,
)

data class SourceStats(
    val plays: Int = 0,
    val sessions: Int = 0,
    @SerializedName("listened_ms") val listenedMs: Long = 0,
    @SerializedName("songs_played") val songsPlayed: Int = 0,
    @SerializedName("last_played") val lastPlayed: Long? = null,
)

class HubException(val code: Int, message: String) : IOException(message)

// ---------------------------------------------------------------- client

object HubApi {
    private val gson = Gson()
    private val JSON = "application/json; charset=utf-8".toMediaType()
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(40, TimeUnit.SECONDS)
            .build()
    }

    /** AI calls may walk through several models; give them more time. */
    private val slowHttp: OkHttpClient by lazy {
        http.newBuilder().readTimeout(150, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
    }

    private fun url(path: String, query: Map<String, String?> = emptyMap()): okhttp3.HttpUrl {
        val base = HubConfig.url().ifEmpty { throw HubException(0, "Symphony Hub URL is not set") }
        val b = (base + path).toHttpUrlOrNull()?.newBuilder()
            ?: throw HubException(0, "Invalid Symphony Hub URL: $base")
        query.forEach { (k, v) -> if (v != null) b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun exec(req: Request.Builder, slow: Boolean = false): String {
        val r = req.header("X-Hub-Token", HubConfig.token()).build()
        (if (slow) slowHttp else http).newCall(r).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val detail = try {
                    gson.fromJson(body, Map::class.java)?.get("detail")?.toString()
                } catch (e: Exception) {
                    null
                }
                throw HubException(resp.code, detail ?: "Hub error ${resp.code}")
            }
            return body
        }
    }

    private inline fun <reified T> get(path: String, query: Map<String, String?> = emptyMap(), slow: Boolean = false): T {
        val body = exec(Request.Builder().url(url(path, query)).get(), slow)
        return gson.fromJson(body, object : TypeToken<T>() {}.type)
    }

    private inline fun <reified T> post(path: String, payload: Any?, slow: Boolean = false,
                                         query: Map<String, String?> = emptyMap()): T {
        val json = if (payload == null) "{}" else gson.toJson(payload)
        val body = exec(Request.Builder().url(url(path, query)).post(json.toRequestBody(JSON)), slow)
        return gson.fromJson(body, object : TypeToken<T>() {}.type)
    }

    private inline fun <reified T> put(path: String, payload: Any?): T {
        val body = exec(Request.Builder().url(url(path)).put(gson.toJson(payload).toRequestBody(JSON)))
        return gson.fromJson(body, object : TypeToken<T>() {}.type)
    }

    // -------------------------------------------------------------- blocking calls (use off the main thread)
    fun statusBlocking(): HubStatus = get("/api/status")

    fun searchCatalogBlocking(query: String): List<CatalogItem> =
        get("/api/catalog/search", mapOf("q" to query, "type" to "songs"))

    fun startDownloadBlocking(item: CatalogItem): HubDownload = post(
        "/api/downloads", mapOf(
            "id" to item.id, "title" to item.title, "artist" to item.artist, "album" to item.album,
            "album_id" to item.albumId, "thumb" to item.thumb, "music" to item.music,
        )
    )

    fun downloadsBlocking(activeOnly: Boolean = false, since: Long? = null): List<HubDownload> =
        get("/api/downloads", mapOf("active" to activeOnly.toString(), "since" to since?.toString()))

    fun retryDownloadBlocking(id: Long): HubDownload = post("/api/downloads/$id/retry", null)

    /** Stops a queued or running Song Drop download (anything it saved is removed again). */
    fun cancelDownloadBlocking(id: Long): HubDownload = post("/api/downloads/$id/cancel", null)

    // -------------------------------------------------------------- delete / recycle bin
    fun deleteSongsBlocking(ids: List<String>): DeleteResult = post("/api/library/delete", SongIdsBody(ids), slow = true)

    fun trashBlocking(): List<TrashItem> = get("/api/trash")

    fun restoreBlocking(trashId: Long): TrashItem = post("/api/trash/$trashId/restore", null, slow = true)

    fun purgeBlocking(trashId: Long) {
        exec(Request.Builder().url(url("/api/trash/$trashId")).delete())
    }

    // -------------------------------------------------------------- home charts
    fun homeBlocking(limit: Int = 20): HomeCharts = get("/api/home", mapOf("limit" to limit.toString()), slow = true)

    fun chartBlocking(shelfId: String): ChartShelf = get("/api/home/$shelfId", slow = true)

    /** Downloads a chart song with Song Drop (or retries a failed one). */
    fun chartDownloadBlocking(item: ChartItem): HubDownload =
        if (item.state == "failed" && item.downloadId != null) retryDownloadBlocking(item.downloadId)
        else post("/api/home/download", ChartDownloadIn(item.title, item.artist, item.album, item.thumb, item.videoId), slow = true)

    fun postPlaysBlocking(events: List<PlayEvent>) {
        exec(Request.Builder().url(url("/api/plays/batch")).post(gson.toJson(PlayBatch(events)).toRequestBody(JSON)))
    }


    // -------------------------------------------------------------- AI (on demand)
    fun similarBlocking(songIds: List<String> = emptyList(), playlistId: String? = null, albumId: String? = null,
                        count: Int = 20, includeCatalog: Boolean = true): AiResult = post(
        "/api/ai/similar", mapOf(
            "seeds" to songIds.map { mapOf("id" to it) }, "playlist_id" to playlistId, "album_id" to albumId,
            "count" to count, "include_catalog" to includeCatalog,
        ), slow = true
    )

    fun aiPlaylistBlocking(prompt: String, count: Int = 25): AiResult =
        post("/api/ai/playlist", mapOf("prompt" to prompt, "count" to count), slow = true)

    fun radioBlocking(recentIds: List<String>, excludeIds: List<String>, count: Int = 8): AiResult = post(
        "/api/ai/radio", mapOf("recent" to recentIds.map { mapOf("id" to it) }, "exclude_ids" to excludeIds, "count" to count),
        slow = true
    )

    fun aiStatsBlocking(): StatsSummary = post("/api/ai/stats", null, slow = true)

    fun aiMetadataBlocking(songId: String): MetadataSuggestion = post("/api/ai/metadata/$songId", null, slow = true)

    // -------------------------------------------------------------- files: tags + lyrics
    fun tagsBlocking(songId: String): Map<String, Any?> = get("/api/tags/$songId")

    fun putTagsBlocking(songId: String, tags: Map<String, String>): Map<String, Any?> = put("/api/tags/$songId", tags)

    fun lyricsBlocking(songId: String, save: Boolean = true): LyricsResult =
        post("/api/lyrics/$songId", null, slow = true, query = mapOf("save" to save.toString()))

    // -------------------------------------------------------------- recognition
    fun recognizeBlocking(file: java.io.File): RecognizeResult {
        val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("file", file.name, file.asRequestBody("audio/mp4".toMediaType()))
            .build()
        val json = exec(Request.Builder().url(url("/api/recognize")).post(body), slow = true)
        return gson.fromJson(json, RecognizeResult::class.java)
    }

    // -------------------------------------------------------------- playlists + library tools
    fun createPlaylistBlocking(name: String, songIds: List<String>): Map<String, Any?> =
        post("/api/playlists", mapOf("name" to name, "song_ids" to songIds))

    fun addToPlaylistBlocking(playlistId: String, songIds: List<String>): Map<String, Any?> =
        post("/api/playlists/$playlistId/songs", mapOf("song_ids" to songIds))

    fun duplicatesBlocking(): Duplicates = get("/api/library/duplicates", slow = true)

    // -------------------------------------------------------------- history + stats
    fun songHistoryBlocking(limit: Int = 100, before: Long? = null, songId: String? = null): List<PlayRow> =
        get("/api/history/songs", mapOf("limit" to limit.toString(), "before" to before?.toString(), "song_id" to songId))

    fun sessionHistoryBlocking(sourceType: String? = null, sourceId: String? = null, limit: Int = 100): List<SessionRow> =
        get("/api/history/sessions", mapOf("source_type" to sourceType, "source_id" to sourceId, "limit" to limit.toString()))

    fun songStatsBlocking(ids: List<String>): Map<String, SongStats> =
        get("/api/stats/songs", mapOf("ids" to ids.joinToString(",")))

    fun sourceStatsBlocking(sourceType: String, ids: List<String>): Map<String, SourceStats> =
        get("/api/stats/sources", mapOf("source_type" to sourceType, "ids" to ids.joinToString(",")))

    fun topBlocking(kind: String, days: Int = 90, limit: Int = 25): List<TopRow> =
        get("/api/stats/top", mapOf("kind" to kind, "days" to days.toString(), "limit" to limit.toString()))

    // -------------------------------------------------------------- suspend wrappers
    suspend fun status() = withContext(Dispatchers.IO) { statusBlocking() }
    suspend fun searchCatalog(query: String) = withContext(Dispatchers.IO) { searchCatalogBlocking(query) }
    suspend fun startDownload(item: CatalogItem) = withContext(Dispatchers.IO) { startDownloadBlocking(item) }
    suspend fun downloads(activeOnly: Boolean = false) = withContext(Dispatchers.IO) { downloadsBlocking(activeOnly) }
    suspend fun retryDownload(id: Long) = withContext(Dispatchers.IO) { retryDownloadBlocking(id) }

    fun toJson(any: Any): String = gson.toJson(any)
    fun <T> fromJson(json: String, type: java.lang.reflect.Type): T = gson.fromJson(json, type)
}
