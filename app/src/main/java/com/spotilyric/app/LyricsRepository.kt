package com.spotilyric.app

import android.content.Context
import android.net.ConnectivityManager
import android.text.Html
import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

data class LyricLine(
    val startTimeMs: Long,
    val endTimeMs: Long,
    val text: String,
)

sealed interface LyricsResult {
    data class Synced(val lines: List<LyricLine>, val hasTiming: Boolean = true) : LyricsResult
    data object Instrumental : LyricsResult
    data object NotFound : LyricsResult
    data class Failed(val message: String) : LyricsResult
}

private data class LyricsRecord(
    val trackName: String? = null,
    val artistName: String? = null,
    val albumName: String? = null,
    val duration: Double = 0.0,
    val instrumental: Boolean = false,
    val plainLyrics: String? = null,
    val syncedLyrics: String? = null,
)

private data class LyricsOvhResponse(val lyrics: String? = null)

private data class CachedLyrics(
    val instrumental: Boolean = false,
    val lines: List<LyricLine> = emptyList(),
    val hasTiming: Boolean? = null,
    val checkedVibe: Boolean = false,
    val checkedGenie: Boolean = false,
) {
    fun result(): LyricsResult? = when {
        instrumental -> LyricsResult.Instrumental
        lines.isNotEmpty() -> LyricsResult.Synced(lines, hasTiming != false)
        else -> null
    }
}

private data class ProviderLookup(
    val result: LyricsResult? = null,
    val reachedServer: Boolean = false,
)

private data class VibeEnvelope(val response: VibeResponse? = null)
private data class VibeResponse(val result: VibeResult? = null)
private data class VibeResult(val tracks: List<VibeTrack>? = null, val lyric: VibeLyric? = null)
private data class VibeTrack(
    val trackId: Long = 0,
    val trackTitle: String? = null,
    val artists: List<VibeArtist>? = null,
    val album: VibeAlbum? = null,
    val playTime: String? = null,
    val isAdult: Boolean = false,
    val hasLyric: Boolean = false,
    val hasSyncLyric: Boolean = false,
)
private data class VibeArtist(val artistName: String? = null)
private data class VibeAlbum(val albumTitle: String? = null)
private data class VibeLyric(val normalLyric: VibePlain? = null, val syncLyric: VibeTimed? = null)
private data class VibePlain(val text: String? = null)
private data class VibeTimed(
    val startTimeIndex: List<Double>? = null,
    val contents: List<VibeText>? = null,
)
private data class VibeText(val languageType: String? = null, val text: List<String?>? = null)

private data class GenieEnvelope(val searchResult: GenieSearchResult? = null)
private data class GenieSearchResult(val result: GenieResult? = null)
private data class GenieResult(val songs: GenieSongs? = null)
private data class GenieSongs(val items: List<GenieTrack>? = null)
private data class GenieName(val original: String? = null)
private data class GenieDuration(val time: Double = 0.0)
private data class GenieAvailability(@SerializedName("lyrics_service_yn") val lyrics: String? = null)
private data class GenieTrack(
    @SerializedName("song_id") val id: Long = 0,
    @SerializedName("song_name") val title: GenieName? = null,
    @SerializedName("artist_name") val artist: GenieName? = null,
    @SerializedName("album_name") val album: GenieName? = null,
    @SerializedName("service_available") val availability: GenieAvailability? = null,
    val duration: GenieDuration? = null,
    val lyrics: String? = null,
)

private fun Char.isHangul() = this in '\uAC00'..'\uD7A3' || this in '\u1100'..'\u11FF'

private fun LyricsResult?.hasHangul() = this is LyricsResult.Synced && lines.any { line ->
    line.text.any(Char::isHangul)
}

private fun LyricsResult?.hasSyncedHangul() =
    this is LyricsResult.Synced && hasTiming && hasHangul()

object LyricsRepository {
    private const val MAX_CACHE_ENTRIES = 2_500
    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()
    private val gson = Gson()
    private val fetchMutex = Mutex()
    private val koreanClient = client.newBuilder().callTimeout(4, TimeUnit.SECONDS).build()
    private val vibeBase = "https://apis.naver.com/vibeWeb/musicapiweb/".toHttpUrl()
    private var connectivity: ConnectivityManager? = null

    @Volatile
    private var cacheDirectory: File? = null

    fun initialize(context: Context) {
        if (cacheDirectory != null) return
        synchronized(this) {
            if (cacheDirectory == null) {
                connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
                cacheDirectory = File(context.applicationContext.filesDir, "lyrics_cache")
                    .apply { mkdirs() }
            }
        }
    }

    suspend fun fetchSyncedLyrics(
        trackName: String,
        artistName: String,
        albumName: String,
        durationMs: Long,
    ): LyricsResult = withContext(Dispatchers.IO) {
        if (trackName.isBlank()) return@withContext LyricsResult.NotFound
        val cacheKey = cacheKey(trackName, artistName, albumName, durationMs)

        return@withContext fetchMutex.withLock {
            val cached = readCache(cacheKey)
            val previous = cached?.result()
            if (previous != null && (cached?.checkedGenie == true || connectivity?.activeNetwork == null ||
                    previous.hasSyncedHangul())) return@withLock previous

            val koreanMetadata = "$trackName $artistName $albumName".any(Char::isHangul)
            val earlyVibe = if (koreanMetadata && cached?.checkedVibe != true) {
                lookupVibe(trackName, artistName, albumName, durationMs)
            } else null
            if (earlyVibe?.result.hasSyncedHangul()) {
                val result = requireNotNull(earlyVibe?.result)
                writeCache(cacheKey, result, checkedVibe = true, checkedGenie = true)
                return@withLock result
            }
            val lrclib = if (previous == null) lookupLrclib(trackName, artistName, albumName, durationMs)
                else ProviderLookup(previous, reachedServer = true)
            val first = lrclib.result
            if (first.hasSyncedHangul()) {
                val result = requireNotNull(first)
                writeCache(cacheKey, result, checkedVibe = true, checkedGenie = true)
                return@withLock result
            }
            val vibe = earlyVibe ?: if (cached?.checkedVibe == true) {
                ProviderLookup(reachedServer = true)
            } else {
                lookupVibe(trackName, artistName, albumName, durationMs)
            }
            val genie = if (vibe.result.hasSyncedHangul()) {
                ProviderLookup(reachedServer = true)
            } else {
                lookupGenie(trackName, artistName, albumName, durationMs)
            }
            val candidates = listOfNotNull(first, vibe.result, genie.result)
            val best = candidates.filterIsInstance<LyricsResult.Synced>()
                .maxByOrNull { (if (it.hasHangul()) 2 else 0) + (if (it.hasTiming) 1 else 0) }
                ?: candidates.firstOrNull()
            if (best != null) {
                writeCache(cacheKey, best, checkedVibe = vibe.reachedServer, checkedGenie = genie.reachedServer)
                return@withLock best
            }

            val lyricsOvh = lookupLyricsOvh(trackName, artistName, durationMs)
            lyricsOvh.result?.let { result ->
                writeCache(cacheKey, result, checkedVibe = vibe.reachedServer, checkedGenie = genie.reachedServer)
                return@withLock result
            }

            if (!lrclib.reachedServer && !vibe.reachedServer && !genie.reachedServer && !lyricsOvh.reachedServer) {
                LyricsResult.Failed("네트워크 연결을 확인해 주세요.")
            } else {
                LyricsResult.NotFound
            }
        }
    }

    private fun lookupLrclib(
        trackName: String,
        artistName: String,
        albumName: String,
        durationMs: Long,
    ): ProviderLookup {
        var reachedServer = false
        val records = mutableListOf<LyricsRecord>()
        val cleanedTitle = cleanTitle(trackName)
        val primaryArtist = primaryArtist(artistName)

        fun exact(title: String, artist: String, album: String) {
            try {
                val record = fetchExact(title, artist, album, durationMs)
                reachedServer = true
                if (record != null) records += record
            } catch (_: IOException) {
                // 다음 검색 방식과 다음 공급자로 계속 진행한다.
            } catch (_: JsonParseException) {
                // 응답 형식이 깨져도 다른 조회 방식은 사용할 수 있다.
            }
        }

        exact(trackName, artistName, albumName)
        records.firstOrNull()?.toResult(durationMs)?.let { result ->
            if (result is LyricsResult.Synced && !records.first().syncedLyrics.isNullOrBlank()) {
                return ProviderLookup(result, reachedServer = true)
            }
        }
        if (cleanedTitle != trackName || primaryArtist != artistName) {
            exact(cleanedTitle, primaryArtist, "")
        }

        fun search(block: () -> List<LyricsRecord>) {
            try {
                records += block()
                reachedServer = true
            } catch (_: IOException) {
                // 다른 검색 변형을 시도한다.
            } catch (_: JsonParseException) {
                // 형식이 잘못된 검색 응답을 건너뛴다.
            }
        }

        search { searchStructured(cleanedTitle, primaryArtist, albumName) }
        search { searchKeywords(listOf(cleanedTitle, primaryArtist).filter { it.isNotBlank() }.joinToString(" ")) }

        val best = records
            .distinctBy { listOf(it.trackName, it.artistName, it.duration, it.syncedLyrics).joinToString("|") }
            .filter { record ->
                val hasText = record.instrumental || !record.syncedLyrics.isNullOrBlank() || !record.plainLyrics.isNullOrBlank()
                val sameTrack = namesMatch(cleanTitle(record.trackName.orEmpty()), cleanedTitle)
                val sameArtist = primaryArtist.isBlank() || namesMatch(record.artistName.orEmpty(), primaryArtist)
                val lengthMatches = durationMs <= 0L || record.duration <= 0 || abs(record.duration * 1000 - durationMs) <= 8_000
                hasText && sameTrack && sameArtist && lengthMatches
            }
            .minByOrNull { record ->
                record.matchScore(cleanedTitle, primaryArtist, durationMs) +
                    if (record.syncedLyrics.isNullOrBlank()) 6.0 else 0.0
            }
            ?.takeIf { it.matchScore(cleanedTitle, primaryArtist, durationMs) <= 32.0 }

        return ProviderLookup(
            result = best?.toResult(durationMs)?.takeUnless { it is LyricsResult.NotFound },
            reachedServer = reachedServer,
        )
    }

    private fun lookupVibe(title: String, artist: String, album: String, durationMs: Long): ProviderLookup {
        if (artist.isBlank()) return ProviderLookup()
        val song = cleanTitle(title).ifBlank { title }
        val performer = primaryArtist(artist).ifBlank { artist }
        var reachedServer = false
        val tried = mutableSetOf<Long>()
        for (query in listOf("$song $performer", song).distinct()) {
            val search = vibeBase.newBuilder().addPathSegments("v4/search/track")
                .addQueryParameter("query", query)
                .addQueryParameter("start", "1")
                .addQueryParameter("display", "12")
                .build()
            val response = try {
                execute(search.toString(), koreanClient)
            } catch (_: IOException) {
                return ProviderLookup(reachedServer = reachedServer)
            }
            if (!response.isSuccessful) return ProviderLookup(reachedServer = reachedServer)
            val tracks = parseVibe(response)?.tracks ?: continue
            reachedServer = true
            val candidates = tracks.mapNotNull { track ->
                if (track.isAdult || track.trackId <= 0 || (!track.hasLyric && !track.hasSyncLyric)) {
                    return@mapNotNull null
                }
                val catalogTitle = cleanTitle(track.trackTitle.orEmpty())
                if (!namesMatch(song, catalogTitle)) return@mapNotNull null
                val length = durationMillis(track.playTime)
                val delta = if (durationMs > 0 && length > 0) abs(length - durationMs) else null
                if (delta != null && delta > 6_000) return@mapNotNull null
                val sameArtist = track.artists.orEmpty().any { namesMatch(performer, it.artistName.orEmpty()) }
                val sameAlbum = namesMatch(album, track.album?.albumTitle.orEmpty())
                if (!sameArtist && !(sameAlbum && delta != null && delta <= 2_000)) return@mapNotNull null
                val score = (if (sameArtist) 8 else 0) + (if (sameAlbum) 4 else 0) +
                    (if (track.hasSyncLyric) 2 else 0) - (delta ?: 0).toInt() / 1000
                track to score
            }.sortedByDescending { it.second }

            for ((track, _) in candidates.take(2)) {
                if (!tried.add(track.trackId)) continue
                val url = vibeBase.newBuilder().addPathSegments("vibe/v4/lyric")
                    .addPathSegment(track.trackId.toString()).build()
                val lyricResponse = try {
                    execute(url.toString(), koreanClient)
                } catch (_: IOException) {
                    return ProviderLookup()
                }
                if (lyricResponse.code == 429 || lyricResponse.code >= 500) return ProviderLookup()
                if (!lyricResponse.isSuccessful) continue
                val lyric = parseVibe(lyricResponse)?.lyric ?: continue
                val totalMs = durationMs.takeIf { it > 0 } ?: durationMillis(track.playTime)
                val timing = lyric.syncLyric
                val original = timing?.contents.orEmpty().firstOrNull { !it.languageType.equals("ko", true) }
                    ?: timing?.contents?.firstOrNull()
                val lines = vibeTimedLines(timing?.startTimeIndex.orEmpty(), original?.text.orEmpty(), totalMs)
                if (lines.isNotEmpty()) return ProviderLookup(LyricsResult.Synced(lines), reachedServer = true)
                val plain = lyric.normalLyric?.text.orEmpty()
                val decoded = if ('<' in plain || '&' in plain) {
                    Html.fromHtml(plain.replace("\n", "<br>"), Html.FROM_HTML_MODE_LEGACY).toString()
                } else plain
                val plainLines = PlainLyricsParser.parse(decoded, totalMs)
                if (plainLines.isNotEmpty()) {
                    return ProviderLookup(LyricsResult.Synced(plainLines, hasTiming = false), reachedServer = true)
                }
            }
            if (candidates.isNotEmpty()) break
        }
        return ProviderLookup(reachedServer = reachedServer)
    }

    private fun parseVibe(response: SimpleResponse): VibeResult? = try {
        gson.fromJson(response.body, VibeEnvelope::class.java)?.response?.result
    } catch (_: JsonParseException) {
        null
    }

    private fun lookupGenie(title: String, artist: String, album: String, durationMs: Long): ProviderLookup {
        if (artist.isBlank()) return ProviderLookup()
        val song = cleanTitle(title).ifBlank { title }
        val performer = primaryArtist(artist).ifBlank { artist }
        var answered = false
        var plain: LyricsResult.Synced? = null
        val visited = mutableSetOf<Long>()
        for (query in listOf("$song $performer", song).distinct()) {
            val url = "https://app.genie.co.kr/search/category/songs.json".toHttpUrl().newBuilder()
                .addQueryParameter("query", query)
                .addQueryParameter("pg", "1")
                .addQueryParameter("pgsize", "16")
                .build()
            val tracks = try {
                val response = execute(url.toString(), koreanClient)
                if (!response.isSuccessful) break
                val result = gson.fromJson(response.body, GenieEnvelope::class.java)?.searchResult?.result ?: break
                result.songs?.items.orEmpty()
            } catch (_: IOException) {
                break
            } catch (_: JsonParseException) {
                break
            }
            answered = true
            val candidates = tracks.mapNotNull { track ->
                if (track.id <= 0 || !namesMatch(song, cleanTitle(track.title?.original.orEmpty()))) {
                    return@mapNotNull null
                }
                val sameArtist = namesMatch(performer, track.artist?.original.orEmpty())
                val sameAlbum = namesMatch(album, track.album?.original.orEmpty())
                val seconds = track.duration?.time?.takeIf { it.isFinite() && it > 0 }
                val delta = seconds?.takeIf { durationMs > 0 }?.let { abs(it * 1_000 - durationMs) }
                if (delta != null && delta > 6_000) return@mapNotNull null
                if (!sameArtist && !(sameAlbum && delta != null && delta <= 2_000)) return@mapNotNull null
                if (track.availability?.lyrics != "Y" && track.lyrics.isNullOrBlank()) return@mapNotNull null
                val score = (if (sameArtist) 8 else 0) + (if (sameAlbum) 4 else 0) - (delta ?: 0.0) / 1_000
                track to score
            }.sortedByDescending { it.second }
            for ((track, _) in candidates.take(2)) {
                if (!visited.add(track.id)) continue
                val timedUrl = "https://dn.genie.co.kr/app/purchase/get_msl.asp".toHttpUrl().newBuilder()
                    .addQueryParameter("songid", track.id.toString())
                    .addQueryParameter("callback", "GenieCallback")
                    .build()
                val timed = try {
                    val response = execute(timedUrl.toString(), koreanClient)
                    if (response.isSuccessful) parseGenieTiming(response.body, durationMs) else emptyList()
                } catch (_: IOException) {
                    emptyList()
                }
                if (timed.isNotEmpty()) return ProviderLookup(LyricsResult.Synced(timed), reachedServer = true)
                if (plain == null) {
                    val content = track.lyrics.orEmpty()
                    val decoded = if ('<' in content || '&' in content) {
                        Html.fromHtml(content.replace("\n", "<br>"), Html.FROM_HTML_MODE_LEGACY).toString()
                    } else content
                    val lines = PlainLyricsParser.parse(decoded, durationMs)
                    if (lines.isNotEmpty()) plain = LyricsResult.Synced(lines, hasTiming = false)
                }
            }
            if (plain != null) break
        }
        return ProviderLookup(plain, reachedServer = answered)
    }

    private fun durationMillis(time: String?): Long {
        val values = time?.split(':') ?: return 0
        if (values.size != 2) return 0
        val minutes = values[0].toLongOrNull() ?: return 0
        val seconds = values[1].toLongOrNull() ?: return 0
        return (minutes * 60 + seconds) * 1000
    }

    private fun lookupLyricsOvh(
        trackName: String,
        artistName: String,
        durationMs: Long,
    ): ProviderLookup {
        val title = cleanTitle(trackName)
        val artist = primaryArtist(artistName)
        if (title.isBlank() || artist.isBlank()) return ProviderLookup(reachedServer = true)

        return try {
            val url = "https://api.lyrics.ovh/v1".toHttpUrl().newBuilder()
                .addPathSegment(artist)
                .addPathSegment(title)
                .build()
            val response = execute(url.toString())
            if (response.code == 404) return ProviderLookup(reachedServer = true)
            if (!response.isSuccessful) throw IOException("lyrics.ovh ${response.code}")
            val plainLyrics = gson.fromJson(response.body, LyricsOvhResponse::class.java).lyrics.orEmpty()
            val lines = PlainLyricsParser.parse(plainLyrics, durationMs)
            ProviderLookup(
                result = lines.takeIf { it.isNotEmpty() }?.let { LyricsResult.Synced(it, hasTiming = false) },
                reachedServer = true,
            )
        } catch (_: Exception) {
            ProviderLookup(reachedServer = false)
        }
    }

    private fun readCache(key: String): CachedLyrics? {
        val file = cacheDirectory?.resolve("$key.json") ?: return null
        if (!file.isFile) return null
        return runCatching {
            val cached = gson.fromJson(file.readText(), CachedLyrics::class.java)
            file.setLastModified(System.currentTimeMillis())
            cached
        }.getOrNull()
    }

    private fun writeCache(key: String, result: LyricsResult, checkedVibe: Boolean, checkedGenie: Boolean) {
        val cached = when (result) {
            is LyricsResult.Synced -> CachedLyrics(
                lines = result.lines, hasTiming = result.hasTiming, checkedVibe = checkedVibe, checkedGenie = checkedGenie,
            )
            LyricsResult.Instrumental -> CachedLyrics(instrumental = true, checkedVibe = checkedVibe, checkedGenie = checkedGenie)
            else -> return
        }
        val directory = cacheDirectory ?: return
        runCatching {
            val target = directory.resolve("$key.json")
            val temporary = directory.resolve("$key.tmp")
            temporary.writeText(gson.toJson(cached))
            if (!temporary.renameTo(target)) {
                target.writeText(temporary.readText())
                temporary.delete()
            }
            target.setLastModified(System.currentTimeMillis())
            directory.listFiles()
                ?.filter { it.isFile && it.extension == "json" }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(MAX_CACHE_ENTRIES)
                ?.forEach { it.delete() }
        }
    }

    private fun cacheKey(trackName: String, artistName: String, albumName: String, durationMs: Long): String {
        val identity = listOf(trackName, artistName, albumName, durationMs.toString())
            .joinToString("|") { it.lowercase().trim() }
        return MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    private fun fetchExact(
        trackName: String,
        artistName: String,
        albumName: String,
        durationMs: Long,
    ): LyricsRecord? {
        val url = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .addQueryParameter("artist_name", artistName)
            .apply {
                if (albumName.isNotBlank()) addQueryParameter("album_name", albumName)
                if (durationMs > 0L) {
                    addQueryParameter("duration", (durationMs / 1_000.0).roundToLong().coerceIn(1L, 3_600L).toString())
                }
            }
            .build()
        val response = execute(url.toString())
        if (response.code == 404) return null
        if (!response.isSuccessful) throw IOException("LRCLIB ${response.code}")
        return gson.fromJson(response.body, LyricsRecord::class.java)
    }

    private fun searchStructured(trackName: String, artistName: String, albumName: String): List<LyricsRecord> {
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("track_name", trackName)
            .apply {
                if (artistName.isNotBlank()) addQueryParameter("artist_name", artistName)
                if (albumName.isNotBlank()) addQueryParameter("album_name", albumName)
            }
            .build()
        return parseSearchResponse(execute(url.toString()))
    }

    private fun searchKeywords(query: String): List<LyricsRecord> {
        if (query.isBlank()) return emptyList()
        val url = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .build()
        return parseSearchResponse(execute(url.toString()))
    }

    private fun parseSearchResponse(response: SimpleResponse): List<LyricsRecord> {
        if (!response.isSuccessful) throw IOException("LRCLIB ${response.code}")
        val type = object : TypeToken<List<LyricsRecord>>() {}.type
        return gson.fromJson<List<LyricsRecord>>(response.body, type).orEmpty()
    }

    private data class SimpleResponse(val code: Int, val body: String) {
        val isSuccessful: Boolean get() = code in 200..299
    }

    private fun execute(url: String, http: OkHttpClient = client): SimpleResponse {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "SpotiLyric/1.1.1 (Android; personal lyrics viewer)")
            .header("Accept", "application/json")
            .build()
        return http.newCall(request).execute().use { response ->
            SimpleResponse(response.code, response.body?.string().orEmpty())
        }
    }

    private fun LyricsRecord.toResult(fallbackDurationMs: Long): LyricsResult {
        if (instrumental) return LyricsResult.Instrumental
        val totalMs = if (duration > 0.0) (duration * 1_000).roundToLong() else fallbackDurationMs
        val synced = syncedLyrics?.takeIf { it.isNotBlank() }
            ?.let { LrcParser.parse(it, totalMs) }
            .orEmpty()
        if (synced.isNotEmpty()) return LyricsResult.Synced(synced)
        val approximate = plainLyrics?.let { PlainLyricsParser.parse(it, totalMs) }.orEmpty()
        return if (approximate.isEmpty()) LyricsResult.NotFound else LyricsResult.Synced(approximate, hasTiming = false)
    }

    private fun LyricsRecord.matchScore(title: String, artist: String, durationMs: Long): Double {
        val durationPenalty = if (durationMs > 0L && duration > 0.0) {
            (abs(duration * 1_000 - durationMs) / 1_000.0).coerceAtMost(24.0)
        } else 4.0
        val titlePenalty = when {
            trackName.normalized() == title.normalized() -> 0.0
            trackName.normalized().contains(title.normalized()) || title.normalized().contains(trackName.normalized()) -> 4.0
            else -> 14.0
        }
        val artistPenalty = when {
            artist.isBlank() -> 0.0
            artistName.normalized().contains(artist.normalized()) -> 0.0
            else -> 9.0
        }
        return durationPenalty + titlePenalty + artistPenalty
    }

    private fun cleanTitle(value: String): String = value
        .replace(Regex("(?i)\\s*[\\[(](feat\\.?|ft\\.?|with|remaster(?:ed)?|live|version|edit|mix).*?[\\])]") , "")
        .replace(Regex("(?i)\\s+-\\s+.*?(remaster(?:ed)?|live|version|edit|mix).*$"), "")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun primaryArtist(value: String): String = value
        .split(Regex("(?i)\\s+(?:feat\\.?|ft\\.?|with|x)\\s+|,|&"), limit = 2)
        .firstOrNull()
        .orEmpty()
        .trim()

    private fun String?.normalized(): String = orEmpty()
        .lowercase()
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
}

private val nameGroup = Regex("""\(([^)]+)\)|\[([^]]+)]""")
private val nonNameCharacter = Regex("""[^\p{L}\p{N}]+""")

internal fun namesMatch(left: String, right: String): Boolean {
    fun variants(name: String): Set<String> = buildSet {
        val normalized = Normalizer.normalize(name, Normalizer.Form.NFKC)
        fun addName(value: String) {
            val key = nonNameCharacter.replace(value.lowercase(), "")
            if (key.isNotEmpty()) add(key)
        }
        addName(normalized)
        addName(nameGroup.replace(normalized, ""))
        nameGroup.findAll(normalized).forEach { match ->
            val alias = match.groupValues.drop(1).firstOrNull { it.isNotBlank() }.orEmpty()
            if (alias.any(Char::isHangul) != normalized.substringBefore('(').substringBefore('[').any(Char::isHangul)) {
                addName(alias)
            }
        }
    }
    return variants(left).any { it in variants(right) }
}

internal fun vibeTimedLines(starts: List<Double>, text: List<String?>, durationMs: Long): List<LyricLine> {
    val anchors = starts.zip(text).mapNotNull { (seconds, line) ->
        if (seconds.isFinite() && seconds >= 0) (seconds * 1000).roundToLong() to line.orEmpty().trim() else null
    }
    return lyricsFromAnchors(anchors, durationMs)
}

internal fun parseGenieTiming(body: String, durationMs: Long): List<LyricLine> {
    val response = body.trim().removePrefix("\uFEFF").trim()
    if (!response.startsWith("GenieCallback(")) return emptyList()
    val end = response.lastIndexOf(')')
    if (end <= "GenieCallback(".length) return emptyList()
    val json = try {
        com.google.gson.JsonParser.parseString(response.substring("GenieCallback(".length, end))
    } catch (_: JsonParseException) {
        return emptyList()
    }
    if (!json.isJsonObject) return emptyList()
    val anchors = json.asJsonObject.entrySet().mapNotNull { (key, value) ->
        val start = key.trim().toLongOrNull()?.takeIf { it >= 0 } ?: return@mapNotNull null
        if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) return@mapNotNull null
        start to value.asString.trim()
    }
    return lyricsFromAnchors(anchors, durationMs)
}

private fun lyricsFromAnchors(raw: List<Pair<Long, String>>, durationMs: Long): List<LyricLine> {
    val anchors = raw.filter { durationMs <= 0 || it.first < durationMs }.distinctBy { it.first }.sortedBy { it.first }
    return anchors.mapIndexedNotNull { index, (start, line) ->
        if (line.isBlank()) return@mapIndexedNotNull null
        val end = anchors.getOrNull(index + 1)?.first ?: durationMs.takeIf { it > start } ?: (start + 4_000)
        LyricLine(start, end, line)
    }
}

object LrcParser {
    private val timestampRegex = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    fun parse(lrcContent: String, totalDurationMs: Long): List<LyricLine> {
        val timedText = buildList {
            lrcContent.lineSequence().forEach lineLoop@ { rawLine ->
                val matches = timestampRegex.findAll(rawLine).toList()
                if (matches.isEmpty()) return@lineLoop
                val text = rawLine.substring(matches.last().range.last + 1).trim()
                if (text.isBlank()) return@lineLoop
                matches.forEach matchLoop@ { match ->
                    val minutes = match.groupValues[1].toLongOrNull() ?: return@matchLoop
                    val seconds = match.groupValues[2].toLongOrNull() ?: return@matchLoop
                    val fraction = match.groupValues[3]
                    val millis = when (fraction.length) {
                        1 -> fraction.toLongOrNull()?.times(100L) ?: 0L
                        2 -> fraction.toLongOrNull()?.times(10L) ?: 0L
                        3 -> fraction.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    add((minutes * 60_000L + seconds * 1_000L + millis) to text)
                }
            }
        }.distinctBy { it.first to it.second }.sortedBy { it.first }

        return timedText.mapIndexed { index, (startMs, text) ->
            val nextStart = timedText.getOrNull(index + 1)?.first
            val fallbackEnd = if (totalDurationMs > startMs) totalDurationMs else startMs + 4_000L
            LyricLine(startMs, (nextStart ?: fallbackEnd).coerceAtLeast(startMs + 250L), text)
        }
    }
}

object PlainLyricsParser {
    fun parse(content: String, totalDurationMs: Long): List<LyricLine> {
        val lines = content
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && it.length <= 300 }
            .toList()
        if (lines.isEmpty()) return emptyList()

        if (totalDurationMs <= 0L) {
            return lines.mapIndexed { index, text ->
                LyricLine(index * 4_000L, (index + 1) * 4_000L, text)
            }
        }

        val introMs = (totalDurationMs * 0.03).toLong().coerceAtMost(8_000L)
        val outroMs = (totalDurationMs * 0.03).toLong().coerceAtMost(8_000L)
        val usableMs = (totalDurationMs - introMs - outroMs).coerceAtLeast(lines.size * 750L)
        val weights = lines.map { it.codePointCount(0, it.length).coerceIn(8, 48).toLong() }
        val totalWeight = weights.sum().coerceAtLeast(1L)
        var accumulated = 0L

        return lines.mapIndexed { index, text ->
            val startMs = introMs + usableMs * accumulated / totalWeight
            accumulated += weights[index]
            val endMs = if (index == lines.lastIndex) {
                (totalDurationMs - outroMs).coerceAtLeast(startMs + 750L)
            } else {
                (introMs + usableMs * accumulated / totalWeight).coerceAtLeast(startMs + 750L)
            }
            LyricLine(startMs, endMs, text)
        }
    }
}
