package com.gw7.netbridge.ams

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import com.gw7.netbridge.BuildConfig
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject

data class CatalogTrack(val title: String, val artist: String, val album: String, val artworkUrl: String = "")

class CoverArtEngine internal constructor(
    context: Context,
    private val executor: Executor,
    private val openConnection: (URL) -> HttpURLConnection
) {
    constructor(context: Context) : this(context, worker, { it.openConnection() as HttpURLConnection })

    private val powerManager = context.getSystemService(PowerManager::class.java)
    private val cacheDir = File(context.cacheDir, "cover_art")
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val memory = object : LinkedHashMap<String, Bitmap>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 48
    }
    private val negative = object : LinkedHashMap<String, SearchMiss>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SearchMiss>?): Boolean = size > 256
    }
    private val catalogTracks = object : LinkedHashMap<String, List<CatalogTrack>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<CatalogTrack>>?): Boolean = size > 64
    }
    private val recentCatalogTracks = object : LinkedHashMap<String, CatalogTrack>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CatalogTrack>?): Boolean = size > 64
    }
    private data class CallbackEntry(
        val isCancelled: () -> Boolean,
        val onReady: (String, Bitmap) -> Unit,
        val onUnavailable: () -> Unit = {}
    )
    private inner class Fetch(
        var allowNetwork: Boolean,
        var allowWhenScreenOff: Boolean,
        @Volatile var allowYouTubeFallback: Boolean,
        @Volatile var youtubeFirst: Boolean,
        val callbacks: MutableList<CallbackEntry>
    ) {
        val activeConnection = AtomicReference<HttpURLConnection?>()
        @Volatile var cancelled = false

        fun isCancelled(): Boolean = synchronized(lock) { cancelled || callbacks.all { it.isCancelled() } }

        fun checkCancelled() {
            if (isCancelled()) throw IOException("Cover art download cancelled")
        }

        fun releaseConnection(connection: HttpURLConnection, disconnect: Boolean) {
            if (activeConnection.compareAndSet(connection, null) && disconnect) connection.disconnect()
        }
    }
    private data class ArtworkMatch(val score: Int, val urls: List<String>)
    private data class CatalogResult(val track: CatalogTrack, val artworkUrls: List<String>)
    private data class SearchState(var hadNetworkError: Boolean = false, var searchedYouTube: Boolean = false)
    private data class SearchMiss(val expiresAt: Long, val includesYouTube: Boolean, val transient: Boolean)
    private val inFlight = mutableMapOf<String, Fetch>()

    internal fun cachedArtwork(key: String): Bitmap? {
        synchronized(lock) { memory[key] }?.let { return it }
        return synchronized(diskLock) {
            synchronized(lock) { memory[key] } ?: readDisk(key)?.also { bitmap ->
                synchronized(lock) { memory[key] = bitmap }
            }
        }
    }

    internal fun cachedArtwork(artist: String, album: String, title: String): Bitmap? =
        cachedArtwork(keyFor(artist, album, title))
            ?: artistTitleCacheKeys(artist, title).firstNotNullOfOrNull(::cachedArtwork)

    internal fun hadTransientFailure(key: String): Boolean = synchronized(lock) {
        negative[key]?.transient == true
    }

    internal fun cachedCatalogTracks(artist: String, title: String): List<CatalogTrack> = synchronized(lock) {
        val cleanedArtist = cleanArtist(artist)
        val matchingTrack = catalogTracks[artistTitleKeyFor(cleanedArtist, cleanTitle(title))].orEmpty()
        val matchingArtist = catalogTracks[normalizeForSearch(cleanedArtist)].orEmpty()
        (matchingTrack + matchingArtist + recentCatalogTracks.values.toList().asReversed()).distinctBy(::catalogTrackKey)
    }

    internal fun cacheResolvedArtwork(key: String, artistTitleKey: String, bitmap: Bitmap) {
        synchronized(lock) {
            memory[key] = bitmap
            memory[artistTitleKey] = bitmap
            negative.remove(key)
            negative.remove(artistTitleKey)
        }
    }

    fun prefetchNextArtworkAsync(artist: String, album: String, title: String, allowYouTubeFallback: Boolean = true, youtubeFirst: Boolean = false) {
        val pool = executor as? ThreadPoolExecutor
        if (pool != null && (pool.activeCount != 0 || pool.queue.isNotEmpty())) return
        if (cachedArtwork(artist, album, title) == null) {
            fetchCoverArtAsync(
                artist, album, title, backgroundPrefetch = true, allowYouTubeFallback = allowYouTubeFallback,
                youtubeFirst = youtubeFirst
            ) { _, _ -> }
        }
    }

    fun ingestDirectArtwork(key: String, bytes: ByteArray, onReady: (String, Bitmap) -> Unit) {
        val normalized = key.split('|').joinToString("|") { it.trim().lowercase(Locale.ROOT) }
        val parts = key.split('|', limit = 3)
        val aliases = if (parts.size == 3) artistTitleCacheKeys(parts[0], parts[2]) else emptyList()
        val payload = bytes.copyOf()
        submit {
            val bitmap = decode(payload) ?: return@submit
            store(normalized, aliases, bitmap)
            deliver(normalized, bitmap, listOf(CallbackEntry({ false }, onReady)))
        }
    }

    fun fetchCoverArtAsync(
        artist: String,
        album: String,
        title: String,
        allowNetwork: Boolean = true,
        isCancelled: () -> Boolean = { false },
        onUnavailable: () -> Unit = {},
        backgroundPrefetch: Boolean = false,
        allowYouTubeFallback: Boolean = true,
        youtubeFirst: Boolean = false,
        retryTransientFailure: Boolean = false,
        onReady: (String, Bitmap) -> Unit
    ) {
        val key = keyFor(artist, album, title)
        val entry = CallbackEntry(isCancelled, onReady, onUnavailable)
        val fetch = synchronized(lock) {
            memory[key]?.let { bitmap ->
                if (!isCancelled()) deliver(key, bitmap, listOf(entry))
                return
            }
            inFlight[key]?.let {
                it.allowNetwork = it.allowNetwork || allowNetwork
                it.allowWhenScreenOff = it.allowWhenScreenOff || (allowNetwork && !backgroundPrefetch)
                it.allowYouTubeFallback = it.allowYouTubeFallback || allowYouTubeFallback
                it.youtubeFirst = it.youtubeFirst || youtubeFirst
                it.callbacks.add(entry)
                return
            }
            Fetch(allowNetwork, allowNetwork && !backgroundPrefetch, allowYouTubeFallback, youtubeFirst, mutableListOf(entry)).also {
                inFlight[key] = it
            }
        }
        if (!submit {
            if (fetch.cancelled) return@submit
            val cached = cachedArtwork(artist, album, title)
            if (cached != null) {
                finish(key, fetch, cached)
                return@submit
            }
            val skippedCallbacks = synchronized(lock) {
                if (inFlight[key] !== fetch) return@submit
                val backoff = negative[key]?.let {
                    !(retryTransientFailure && it.transient) && it.expiresAt > SystemClock.elapsedRealtime() &&
                        (it.includesYouTube || !fetch.allowYouTubeFallback || !BuildConfig.ENABLE_YOUTUBE_ARTWORK_FALLBACK)
                } == true
                if (!fetch.isCancelled() && fetch.allowNetwork && title.isNotBlank() &&
                    (fetch.allowWhenScreenOff || powerManager?.isInteractive != false) &&
                    !backoff
                ) null else inFlight.remove(key)?.callbacks.orEmpty()
            }
            if (skippedCallbacks != null) {
                deliver(key, null, skippedCallbacks)
                return@submit
            }

            val searchState = SearchState()
            val downloaded = downloadArtwork(artist, album, title, fetch, searchState)
            if (downloaded != null && !fetch.cancelled) store(key, artistTitleCacheKeys(artist, title), downloaded)
            finish(key, fetch, downloaded, searchState)
        }) {
            finish(key, fetch, null)
        }
    }

    fun cancelLookup(key: String) {
        val fetch = synchronized(lock) { inFlight.remove(key)?.also { it.cancelled = true } }
        fetch?.activeConnection?.getAndSet(null)?.disconnect()
    }

    private fun finish(key: String, fetch: Fetch, bitmap: Bitmap?, searchState: SearchState? = null) {
        val callbacks = synchronized(lock) {
            if (inFlight[key] !== fetch) return
            if (bitmap == null && searchState != null && !fetch.isCancelled()) {
                val ttl = if (searchState.hadNetworkError) NETWORK_ERROR_NEGATIVE_TTL_MS else NEGATIVE_TTL_MS
                negative[key] = SearchMiss(
                    SystemClock.elapsedRealtime() + ttl, searchState.searchedYouTube, searchState.hadNetworkError
                )
            }
            inFlight.remove(key)?.callbacks.orEmpty()
        }
        deliver(key, bitmap, callbacks)
    }

    private fun deliver(key: String, bitmap: Bitmap?, callbacks: List<CallbackEntry>) {
        if (callbacks.isEmpty()) return
        main.post {
            for (entry in callbacks) {
                if (entry.isCancelled()) continue
                if (bitmap == null) entry.onUnavailable() else entry.onReady(key, bitmap)
            }
        }
    }

    private fun submit(task: () -> Unit): Boolean = try {
        executor.execute { task() }
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    private fun downloadArtwork(
        artist: String,
        album: String,
        title: String,
        fetch: Fetch,
        searchState: SearchState
    ): Bitmap? {
        val cleanedArtist = cleanArtist(artist)
        val rawTitle = title.trim()
        val parts = artistTitleSeparator.split(rawTitle, limit = 2)
        val attemptedArtwork = mutableSetOf<String>()
        val splitArtist = parts.firstOrNull()?.let(::cleanArtist).orEmpty()
        val splitTitle = parts.getOrNull(1).orEmpty()
        val hasVideoAnnotation = youtubeTitleNoise.containsMatchIn(rawTitle)
        val splitArtistName = normalizeForSearch(splitArtist)
        val combinedTitle = splitArtistName.isNotEmpty() && normalizeForSearch(splitTitle).isNotEmpty() &&
            (hasVideoAnnotation || splitArtistName == normalizeForSearch(cleanedArtist) ||
                !titleSuffix.matches(" - $splitTitle"))
        val searchArtist = if (combinedTitle) splitArtist else cleanedArtist
        val searchTitle = if (combinedTitle) splitTitle else rawTitle

        if (fetch.youtubeFirst) {
            downloadFromYouTube(searchArtist, cleanTitle(searchTitle), fetch, searchState)?.let { return it }
        }
        downloadFromCatalogs(searchArtist, album, searchTitle, attemptedArtwork, fetch, searchState)?.let { return it }
        // A dash can also be part of the original song title.
        if (!fetch.isCancelled() && combinedTitle && cleanedArtist.isNotEmpty()) {
            downloadFromCatalogs(cleanedArtist, album, rawTitle, attemptedArtwork, fetch, searchState)?.let { return it }
        }
        if (!searchState.searchedYouTube) {
            return downloadFromYouTube(searchArtist, cleanTitle(searchTitle), fetch, searchState)
        }
        return null
    }

    private fun downloadFromCatalogs(
        cleanedArtist: String,
        album: String,
        title: String,
        attemptedArtwork: MutableSet<String>,
        fetch: Fetch,
        searchState: SearchState
    ): Bitmap? {
        val cleanedTitle = cleanTitle(title)
        val artistName = normalizeForSearch(cleanedArtist)
        val albumName = normalizeForSearch(album)
        val trackName = normalizeForSearch(title)
        val trackNames = setOf(trackName, normalizeForSearch(cleanedTitle)) - ""
        val unwantedVersions = versionTerms.filter { term ->
            !containsPhrase(artistName, term) && trackNames.none { containsPhrase(it, term) }
        }
        val unrequestedSpeedMods = speedVersionTerms.filter { term ->
            !containsPhrase(artistName, term) && trackNames.none { containsPhrase(it, term) }
        }
        val queryArtistCredits = artistCredits.split(cleanedArtist).map { normalizeForSearch(cleanArtist(it)) }.filter { it.isNotEmpty() }

        fun cacheTracks(results: List<CatalogTrack>) {
            val tracks = results.filter { track ->
                val titleName = normalizeForSearch(track.title)
                val trackArtist = normalizeForSearch(cleanArtist(track.artist))
                val trackAlbum = normalizeForSearch(track.album)
                val credits = artistCredits.split(track.artist).map { normalizeForSearch(cleanArtist(it)) }
                titleName.isNotEmpty() && trackArtist.isNotEmpty() &&
                    (artistName.isEmpty() || trackArtist == artistName ||
                        trackArtist.replace(" ", "") == artistName.replace(" ", "") ||
                        credits.any { it.isNotEmpty() && it in queryArtistCredits }) &&
                    versionTerms.none { term ->
                        containsPhrase(titleName, term) || containsPhrase(trackArtist, term) ||
                            containsPhrase(trackAlbum, term)
                    }
            }
            if (tracks.isEmpty()) return
            val trackKey = artistTitleKeyFor(cleanedArtist, cleanedTitle)
            synchronized(lock) {
                for (key in listOf(trackKey, artistName).filter { it.isNotEmpty() }) {
                    catalogTracks[key] = (tracks + catalogTracks[key].orEmpty())
                        .distinctBy(::catalogTrackKey)
                        .take(25)
                }
                for (candidate in tracks.distinctBy(::catalogTrackKey).asReversed()) {
                    recentCatalogTracks[catalogTrackKey(candidate)] = candidate
                }
            }
        }

        fun score(queryTitle: String, track: CatalogTrack): Int? {
            val (resultTitle, resultArtist, resultAlbum) = track
            val resultArtistName = normalizeForSearch(cleanArtist(resultArtist))
            val rawResultArtist = normalizeForSearch(resultArtist)
            val resultTrack = normalizeForSearch(resultTitle)
            val cleanedResultTrack = normalizeForSearch(cleanTitle(resultTitle))
            val resultAlbumName = normalizeForSearch(resultAlbum)
            if (unwantedVersions.any { term ->
                    containsPhrase(rawResultArtist, term) ||
                        containsPhrase(resultTrack, term) || containsPhrase(resultAlbumName, term)
                }
            ) return null
            val exactTrackMatch = resultTrack in trackNames || cleanedResultTrack in trackNames
            val overlap = matchScore(artistName, resultArtistName)
            val resultCredits = artistCredits.split(resultArtist).map { normalizeForSearch(cleanArtist(it)) }.filter { it.isNotEmpty() }
            val queryName = normalizeForSearch("$cleanedArtist $queryTitle")
            val albumOverlap = matchScore(albumName, resultAlbumName)
            val artistScore = when {
                artistName.isEmpty() -> 0
                artistName == resultArtistName -> 40
                artistName.replace(" ", "") == resultArtistName.replace(" ", "") -> 35
                resultCredits.any { it == artistName || it in queryArtistCredits } -> 30
                overlap > 0 -> minOf(overlap, 25)
                resultArtistName.isNotEmpty() && cleanedResultTrack.isNotEmpty() &&
                    containsPhrase(queryName, resultArtistName) && containsPhrase(queryName, cleanedResultTrack) -> 0
                else -> return null
            }
            val titleScore = when {
                exactTrackMatch -> 40
                artistScore >= 30 && cleanedResultTrack.isNotEmpty() && trackNames.any { t ->
                    t.length >= 3 && (containsPhrase(cleanedResultTrack, t) || containsPhrase(t, cleanedResultTrack))
                } -> 25
                else -> return null
            }
            val exactTitleBonus = if (trackName == resultTrack) 10 else 0
            val speedPenalty = if (unrequestedSpeedMods.any { term ->
                    containsPhrase(resultTrack, term) || containsPhrase(resultAlbumName, term)
                }
            ) -15 else 0
            return artistScore + titleScore + exactTitleBonus + albumOverlap / 4 + speedPenalty
        }

        val queryTitles = setOf(cleanedTitle, title)
        for (queryTitle in queryTitles) {
            if (fetch.isCancelled()) return null
            val encoded = searchTerm(cleanedArtist, queryTitle)
            val url = "https://itunes.apple.com/search?term=$encoded&media=music&entity=song&limit=6"
            downloadMatches(
                "itunes", url, "results", attemptedArtwork, fetch, searchState,
                "$url&country=UA", ::parseItunesResult, ::cacheTracks
            ) { score(queryTitle, it) }?.let { return it }
        }
        if (fetch.isCancelled()) return null
        Log.i(TAG, "Falling back to Deezer")
        val encoded = searchTerm(cleanedArtist, cleanedTitle)
        return downloadMatches(
            "deezer", "https://api.deezer.com/search?q=$encoded&limit=6", "data",
            attemptedArtwork, fetch, searchState, parse = ::parseDeezerResult, onTracks = ::cacheTracks
        ) { score(cleanedTitle, it) }
    }

    private fun parseItunesResult(result: JSONObject): CatalogResult? {
        if (result.optString("kind", "song") != "song") return null
        val artwork = result.optString("artworkUrl100")
        val urls = if (artwork.startsWith("https://")) {
            listOf(artwork.replace("100x100", "432x432"), artwork).distinct()
        } else emptyList()
        val track = CatalogTrack(result.optString("trackName"), result.optString("artistName"),
            result.optString("collectionName"), urls.firstOrNull().orEmpty())
        return CatalogResult(track, urls)
    }

    private fun parseDeezerResult(result: JSONObject): CatalogResult {
        val artist = result.optJSONObject("artist")?.optString("name").orEmpty()
        val album = result.optJSONObject("album")
        val urls = listOf("cover_big", "cover_medium", "cover_xl").map { field ->
            val url = album?.optString(field).orEmpty()
            if (url.startsWith("http://")) "https://" + url.removePrefix("http://") else url
        }.filter { it.startsWith("https://") }.distinct()
        val track = CatalogTrack(result.optString("title"), artist, album?.optString("title").orEmpty(),
            urls.firstOrNull().orEmpty())
        return CatalogResult(track, urls)
    }

    private fun downloadMatches(
        provider: String,
        url: String,
        resultKey: String,
        attemptedArtwork: MutableSet<String>,
        fetch: Fetch,
        searchState: SearchState,
        fallbackUrl: String? = null,
        parse: (JSONObject) -> CatalogResult?,
        onTracks: (List<CatalogTrack>) -> Unit,
        score: (CatalogTrack) -> Int?
    ): Bitmap? {
        fun findMatches(searchUrl: String): List<ArtworkMatch>? {
            if (fetch.isCancelled()) return null
            val bytes = runCatching { download(URL(searchUrl), fetch) }
                .onFailure {
                    searchState.hadNetworkError = true
                    Log.w(TAG, "$provider search failed: ${it.message}")
                }
                .getOrNull() ?: return null
            val results = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray(resultKey) }
                .onFailure { Log.w(TAG, "$provider search parse failed: ${it.message}") }
                .getOrNull() ?: return null
            val parsed = (0 until results.length()).mapNotNull { results.optJSONObject(it)?.let(parse) }
            onTracks(parsed.map { it.track })
            return parsed.mapNotNull { result ->
                val rank = score(result.track) ?: return@mapNotNull null
                ArtworkMatch(rank, result.artworkUrls).takeIf { rank > 30 && result.artworkUrls.isNotEmpty() }
            }.sortedByDescending { it.score }
        }

        fun downloadCandidates(searchUrl: String, source: String): Bitmap? {
            val candidates = findMatches(searchUrl) ?: return null
            for ((candidateIndex, candidate) in candidates.take(2).withIndex()) {
                for ((artworkIndex, artwork) in candidate.urls.withIndex()) {
                    if (fetch.isCancelled()) return null
                    if (!attemptedArtwork.add(artwork)) continue
                    downloadImage(artwork, fetch, searchState)?.let {
                        val fallback = if (candidateIndex > 0 || artworkIndex > 0) " fallback" else ""
                        Log.i(TAG, "$source artwork hit$fallback score=${candidate.score}")
                        return it
                    }
                }
            }
            return null
        }

        downloadCandidates(url, provider)?.let { return it }
        if (fallbackUrl == null || fetch.isCancelled()) return null
        val source = "$provider UA storefront"
        Log.i(TAG, "Falling back to $source")
        return downloadCandidates(fallbackUrl, source)
    }

    private fun downloadFromYouTube(
        artist: String,
        title: String,
        fetch: Fetch,
        searchState: SearchState
    ): Bitmap? {
        if (!fetch.allowYouTubeFallback || !BuildConfig.ENABLE_YOUTUBE_ARTWORK_FALLBACK ||
            fetch.isCancelled()
        ) return null
        searchState.searchedYouTube = true
        Log.i(TAG, "Searching YouTube thumbnails")
        val query = searchTerm(artist, title)
        val url = URL("https://www.youtube.com/results?search_query=$query&sp=EgIQAQ%3D%3D")
        val id = runCatching { findYouTubeVideoId(url, fetch) }
            .onFailure {
                searchState.hadNetworkError = true
                Log.w(TAG, "YouTube search failed: ${it.message}")
            }
            .getOrNull() ?: return null
        val thumbnail = "https://i.ytimg.com/vi/$id"
        downloadImage("$thumbnail/hqdefault.jpg", fetch, searchState)?.let {
            Log.i(TAG, "YouTube artwork hit video=$id")
            return it
        }
        return downloadImage("$thumbnail/mqdefault.jpg", fetch, searchState)?.also {
            Log.i(TAG, "YouTube artwork hit fallback video=$id")
        }
    }

    private fun downloadImage(url: String, fetch: Fetch, searchState: SearchState): Bitmap? {
        if (fetch.isCancelled()) return null
        val bytes = runCatching { download(URL(url), fetch) }
            .onFailure {
                searchState.hadNetworkError = true
                Log.w(TAG, "Artwork failed for $url: ${it.message}")
            }
            .getOrNull() ?: return null
        return runCatching { decode(bytes) ?: throw IOException("Bitmap decode failed") }
            .onFailure { Log.w(TAG, "Artwork decode failed for $url: ${it.message}") }
            .getOrNull()
    }

    private fun searchTerm(artist: String, title: String): String =
        URLEncoder.encode("$artist $title".trim(), Charsets.UTF_8.name())

    private fun matchScore(expected: String, actual: String): Int {
        if (expected.isEmpty() || actual.isEmpty()) return 0
        if (expected == actual) return 40
        val expectedTokens = expected.split(' ').toSet() - commonWords
        val actualTokens = actual.split(' ').toSet()
        if (expectedTokens.isEmpty()) return 0
        return 30 * expectedTokens.count { it in actualTokens } / expectedTokens.size
    }

    private fun containsPhrase(value: String, phrase: String): Boolean = " $phrase " in " $value "

    private fun openValidatedConnection(url: URL, fetch: Fetch): HttpURLConnection {
        var current = url
        var redirects = 0
        while (true) {
            fetch.checkCancelled()
            if (current.protocol != "https" || current.host.isEmpty() || current.userInfo != null) {
                throw IOException("Invalid HTTPS cover art URL")
            }
            val connection = openConnection(current)
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            if (current.host == "www.youtube.com") {
                connection.setRequestProperty("User-Agent", YOUTUBE_USER_AGENT)
                connection.setRequestProperty("Cookie", "SOCS=CAI")
                connection.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            fetch.activeConnection.set(connection)
            var handOff = false
            try {
                fetch.checkCancelled()
                val status = connection.responseCode
                fetch.checkCancelled()
                if (connection.contentLengthLong > MAX_RESPONSE_BYTES) {
                    throw IOException("Cover art response too large from ${current.host}")
                }
                when (status) {
                    301, 302, 303, 307, 308 -> {
                        if (redirects == MAX_REDIRECTS) throw IOException("Too many cover art redirects")
                        val location = connection.getHeaderField("Location")?.trim()?.takeIf { it.isNotEmpty() }
                            ?: throw IOException("Missing Location for HTTP $status from ${current.host}")
                        current = URL(current, location)
                        redirects++
                    }
                    HttpURLConnection.HTTP_OK -> {
                        handOff = true
                        return connection
                    }
                    else -> throw IOException("HTTP $status from ${current.host}")
                }
            } finally {
                if (!handOff) fetch.releaseConnection(connection, disconnect = true)
            }
        }
    }

    private fun download(url: URL, fetch: Fetch): ByteArray {
        val connection = openValidatedConnection(url, fetch)
        var disconnect = true
        return try {
            val bytes = connection.inputStream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    fetch.checkCancelled()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count > MAX_RESPONSE_BYTES - output.size()) {
                        throw IOException("Cover art response too large from ${connection.url.host}")
                    }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            // Keep HTTP/1.1 connection alive in the pool when the stream drained cleanly.
            disconnect = false
            bytes
        } finally {
            fetch.releaseConnection(connection, disconnect)
        }
    }

    private fun findYouTubeVideoId(url: URL, fetch: Fetch): String? {
        val connection = openValidatedConnection(url, fetch)
        var fallbackWatchId: String? = null
        var fallbackRawId: String? = null
        var disconnect = true
        try {
            val input = connection.inputStream
            val buffer = ByteArray(16384)
            var totalBytes = 0
            var fallbackEndAt: Int? = null
            var overlap = ""
            var lastRenderer: String? = null
            while (true) {
                if (fetch.isCancelled()) return null
                val remaining = fallbackEndAt?.minus(totalBytes) ?: buffer.size
                if (remaining <= 0) return fallbackWatchId ?: fallbackRawId
                val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                if (count < 0) break
                totalBytes += count
                if (totalBytes > MAX_RESPONSE_BYTES) {
                    throw IOException("Cover art response too large from ${connection.url.host}")
                }
                val window = overlap + buffer.decodeToString(0, count)
                var matchStart = 0
                for (match in youtubeRendererOrVideoId.findAll(window)) {
                    matchStart = match.range.last + 1
                    val renderer = match.groupValues[1]
                    if (renderer.isNotEmpty()) {
                        lastRenderer = renderer
                    } else {
                        val videoId = match.groupValues[2]
                        if (lastRenderer == "videoRenderer" || lastRenderer == "compactVideoRenderer" ||
                            lastRenderer == "lockupViewModel") return videoId
                        if (match.value.startsWith("\"contentId\"")) continue
                        if (fallbackRawId == null) fallbackRawId = videoId
                        lastRenderer = null
                    }
                }
                if (fallbackWatchId == null) {
                    fallbackWatchId = youtubeWatchLink.find(window)?.groupValues?.get(1)
                }
                if (fallbackEndAt == null && (fallbackWatchId != null || fallbackRawId != null)) {
                    fallbackEndAt = totalBytes + 256 * 1024
                }
                val tailKeep = (window.length - matchStart).coerceAtMost(512).coerceAtLeast(128)
                overlap = if (window.length > tailKeep) window.substring(window.length - tailKeep) else window
            }
            input.close()
            disconnect = false
        } finally {
            fetch.releaseConnection(connection, disconnect)
        }
        return fallbackWatchId ?: fallbackRawId
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth !in 1..MAX_SOURCE_SIZE || options.outHeight !in 1..MAX_SOURCE_SIZE) return null
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        options.inSampleSize = Integer.highestOneBit((minOf(options.outWidth, options.outHeight) / ARTWORK_SIZE).coerceAtLeast(1))
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return scaleArtwork(source)
    }

    private fun scaleArtwork(source: Bitmap): Bitmap {
        if (source.width == ARTWORK_SIZE && source.height == ARTWORK_SIZE && source.config == Bitmap.Config.ARGB_8888) {
            return source
        }
        val scale = ARTWORK_SIZE.toFloat() / minOf(source.width, source.height)
        val width = source.width * scale
        val height = source.height * scale
        val left = (ARTWORK_SIZE - width) / 2
        val top = (ARTWORK_SIZE - height) / 2
        return Bitmap.createBitmap(ARTWORK_SIZE, ARTWORK_SIZE, Bitmap.Config.ARGB_8888).also { cropped ->
            Canvas(cropped).drawBitmap(source, null, RectF(left, top, left + width, top + height),
                Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    private fun cacheFile(key: String): AtomicFile {
        val hash = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(cacheDir, "$hash.png"))
    }

    private fun readDisk(key: String): Bitmap? = runCatching {
        val file = cacheFile(key)
        file.openRead().use { BitmapFactory.decodeStream(it) }?.let(::scaleArtwork)?.also {
            file.baseFile.setLastModified(System.currentTimeMillis())
        }
    }.getOrNull()

    private fun store(key: String, aliases: List<String>, bitmap: Bitmap) {
        val pngBytes = ByteArrayOutputStream().use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw IOException("Artwork encoding failed")
            out.toByteArray()
        }
        synchronized(diskLock) {
            val keys = (listOf(key) + aliases).distinct()
            synchronized(lock) {
                for (cacheKey in keys) {
                    memory[cacheKey] = bitmap
                    negative.remove(cacheKey)
                }
            }
            for (cacheKey in keys) {
                runCatching {
                    val file = cacheFile(cacheKey)
                    val stream = file.startWrite()
                    try {
                        stream.write(pngBytes)
                        file.finishWrite(stream)
                    } catch (error: Exception) {
                        file.failWrite(stream)
                        throw error
                    }
                }
            }
            runCatching {
                val files = cacheDir.listFiles { entry -> entry.extension == "png" }.orEmpty()
                var size = files.sumOf { it.length() }
                for (entry in files.sortedBy { it.lastModified() }) {
                    if (size <= MAX_DISK_BYTES) break
                    val length = entry.length()
                    if (entry.delete()) size -= length
                }
            }
        }
    }

    fun createFallbackArtwork(key: String): Bitmap {
        val hash = key.hashCode()
        val tint = Color.rgb(44 + (hash and 63), 48 + ((hash ushr 8) and 63), 72 + ((hash ushr 16) and 63))
        return Bitmap.createBitmap(ARTWORK_SIZE, ARTWORK_SIZE, Bitmap.Config.ARGB_8888).also { bitmap ->
            val canvas = Canvas(bitmap)
            canvas.scale(ARTWORK_SIZE / 256f, ARTWORK_SIZE / 256f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 256f, 256f, tint, Color.rgb(11, 14, 23), Shader.TileMode.CLAMP)
            }
            canvas.drawPaint(paint)
            paint.shader = null
            paint.color = Color.argb(125, 180, 196, 229)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            canvas.drawCircle(128f, 128f, 92f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.rgb(224, 234, 255)
            canvas.drawOval(85f, 147f, 121f, 173f, paint)
            canvas.drawOval(136f, 134f, 172f, 160f, paint)
            canvas.drawRect(109f, 96f, 121f, 155f, paint)
            canvas.drawRect(160f, 84f, 172f, 144f, paint)
            paint.strokeWidth = 12f
            canvas.drawLine(115f, 102f, 166f, 88f, paint)
        }
    }

    companion object {
        private const val TAG = "CoverArtEngine"
        internal const val ARTWORK_SIZE = 432
        private const val MAX_SOURCE_SIZE = 4096
        private const val MAX_DISK_BYTES = 20L * 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 3
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 3_000
        private const val YOUTUBE_USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val NEGATIVE_TTL_MS = 2 * 60 * 1000L
        private const val NETWORK_ERROR_NEGATIVE_TTL_MS = 15_000L
        // AtomicFile readers and writers share the cache directory across engine instances.
        private val diskLock = Any()
        private val artistBulletMetadata = Regex("""\s*[•·]\s*.*$""")
        private val artistSuffix = Regex(
            """(?:\s*[-–—]\s*(?:topic|vevo|official(?:\s+artist\s+channel)?)|\s+official(?:\s+artist\s+channel)?|\s*vevo)\s*$""",
            RegexOption.IGNORE_CASE
        )
        private val artistCredits = Regex(
            """\s*(?:[,;&+]|\s+(?:feat\.?|ft\.?|featuring|x|with)\s+)\s*""", RegexOption.IGNORE_CASE
        )
        private val artistTitleSeparator = Regex("""\s+[-–—]\s+""")
        private val channelLabel = Regex("""(?:official(?:\s+artist\s+channel)?|topic|vevo)""", RegexOption.IGNORE_CASE)
        private const val YOUTUBE_VIDEO_ID = "[A-Za-z0-9_-]{11}"
        private val youtubeVideoId = Regex(""""(?:videoId|contentId)"\s*:\s*"($YOUTUBE_VIDEO_ID)"""")
        private val youtubeRendererOrVideoId = Regex(""""(\w+Renderer|lockupViewModel)"\s*:\s*\{|${youtubeVideoId.pattern}""")
        private val youtubeWatchLink = Regex("""/watch\?v=($YOUTUBE_VIDEO_ID)(?![A-Za-z0-9_-])""")
        private val youtubeTitleNoise = Regex(
            """[\[(]\s*(?:official\b|lyric(?:s|\s+video)?\b|audio\b|music video\b|visuali[sz]er\b|[48]k\b|hd\b)[^)\]]*[)\]]|\s*(?:\||//).*$""",
            RegexOption.IGNORE_CASE
        )
        private val youtubeTopicSuffix = Regex("""\s*[-–—]\s*topic\s*$""", RegexOption.IGNORE_CASE)
        private val titleAnnotations = Regex(
            """[\[(]\s*(?:(?:feat\.?|ft\.?|featuring|prod\.?)\s+|deluxe\b|remaster\w*\b|\d{4}\s+remaster\w*\b|(?:super\s+|ultra\s+)?slowed\b|sped\s+up\b|speed\s+up\b|reverb\b|nightcore\b|bass\s+boosted\b|8d\b|tiktok\b|extended\b|original\s+mix\b|radio\s+edit\b|edit\b|explicit\b|clean\b|acoustic\b|unplugged\b|live\b|single\b|album\s+version\b|bonus\s+track\b|remix\b)[^)\]]*[)\]]""",
            RegexOption.IGNORE_CASE
        )
        private val titleSuffix = Regex(
            """(?:\s+-\s*|\s*[\u2013\u2014]\s*)(?:remaster\w*|single|live|radio edit|bonus track|album version|(?:super\s+|ultra\s+)?slowed(?:\s*\+\s*reverb)?|sped\s+up|speed\s+up|reverb|nightcore|extended(?:\s+mix)?|edit|remix|acoustic)\b.*$""",
            RegexOption.IGNORE_CASE
        )
        private val nonSearchCharacters = Regex("""[^\p{L}\p{N}]+""")
        private val commonWords = setOf("a", "an", "and", "the")
        private val versionTerms = setOf(
            "karaoke", "tribute", "cover version", "made famous", "instrumental", "8 bit", "8bit", "ringtone", "lullaby"
        )
        private val speedVersionTerms = setOf("slowed", "sped up", "speed up", "nightcore")
        private val worker = ThreadPoolExecutor(
            4, 4, 15L, TimeUnit.SECONDS, ArrayBlockingQueue(48),
            { task -> Thread(task, "AMS cover art").apply { isDaemon = true } }
        ).apply { allowCoreThreadTimeOut(true) }

        internal fun keyFor(artist: String, album: String, title: String): String =
            listOf(artist, album, title).joinToString("|") { it.trim().lowercase(Locale.ROOT) }

        internal fun artistTitleKeyFor(artist: String, title: String): String =
            listOf(artist, title).joinToString("|") { it.trim().lowercase(Locale.ROOT) }

        internal fun catalogTitleKey(title: String): String = normalizeForSearch(cleanTitle(title))

        internal fun catalogArtistKey(artist: String): String = normalizeForSearch(cleanArtist(artist))

        private fun catalogTrackKey(track: CatalogTrack): String =
            artistTitleKeyFor(catalogArtistKey(track.artist), catalogTitleKey(track.title))

        private fun artistTitleCacheKeys(artist: String, title: String): List<String> {
            if (title.isBlank()) return emptyList()
            val original = artistTitleKeyFor(artist, title)
            val cleanedArtist = cleanArtist(artist)
            if (cleanedArtist.isBlank()) return listOf(original)
            val cleaned = artistTitleKeyFor(cleanedArtist, cleanTitle(title))
            return if (cleaned == original) listOf(original) else listOf(original, cleaned)
        }

        private fun cleanArtist(artist: String): String {
            var cleaned = artist.trim().replace(artistBulletMetadata, "").trim()
            if (channelLabel.matches(cleaned)) return ""
            while (true) {
                val suffix = artistSuffix.find(cleaned) ?: break
                val name = cleaned.substring(0, suffix.range.first).trim()
                if (name.isEmpty()) break
                cleaned = name
            }
            return cleaned
        }

        private fun cleanTitle(title: String): String =
            title.replace(youtubeTitleNoise, " ").replace(youtubeTopicSuffix, "")
                .replace(titleAnnotations, " ").replace(titleSuffix, "").trim().ifBlank { title.trim() }

        private fun normalizeForSearch(value: String): String =
            value.lowercase(Locale.ROOT).replace(nonSearchCharacters, " ").trim()
    }
}
