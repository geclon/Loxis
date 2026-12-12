package com.gw7.netbridge.ams

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import org.junit.Before
import org.junit.After
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CoverArtEngineTest {
    private val originalLocale = Locale.getDefault()

    @Before fun useRegionalStorefront() { Locale.setDefault(Locale.GERMANY) }
    @After fun restoreLocale() { Locale.setDefault(originalLocale) }

    private val app = RuntimeEnvironment.getApplication()
    private val immediateExecutor = Executor { it.run() }
    private val image = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply {
        for (y in 0 until height) {
            for (x in 0 until width) {
                setPixel(x, y, if (x in 20 until 60) Color.BLUE else Color.RED)
            }
        }
    }
    private val png = ByteArrayOutputStream().apply { image.compress(Bitmap.CompressFormat.PNG, 100, this) }.toByteArray()

    @Test
    fun directArtworkCenterCropsAndHitsMemoryAndDisk() {
        val engine = offlineEngine()
        var direct: Bitmap? = null
        engine.ingestDirectArtwork(" Artist | Album | Song ", png) { key, bitmap ->
            assertEquals("artist|album|song", key)
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            direct = bitmap
        }
        assertNull(direct)
        idleMain()
        val artwork = checkNotNull(direct)
        assertEquals(432, artwork.width)
        assertEquals(432, artwork.height)
        assertEquals(Bitmap.Config.ARGB_8888, artwork.config)
        assertEquals(Color.BLUE, artwork.getPixel(36, 216))
        assertEquals(Color.BLUE, artwork.getPixel(396, 216))
        assertSame(artwork, fetch(engine))
        val fresh = CoverArtEngine(app, Executor { error("Unexpected artwork task") }) {
            error("Unexpected network request")
        }
        val disk = checkNotNull(fresh.cachedArtwork("artist|album|song"))
        assertNotSame(artwork, disk)
        assertTrue(artwork.sameAs(disk))
        assertSame(disk, fresh.cachedArtwork(" Artist ", "Album", "Song"))
        val alias = checkNotNull(fresh.cachedArtwork(" Artist ", "", " Song "))
        assertTrue(artwork.sameAs(alias))
        assertSame(alias, fresh.cachedArtwork("Artist", "Different album", "Song"))
        assertSame(artwork, engine.cachedArtwork(" Artist - Topic ", "Reissue", "Song (Official Audio)"))
        assertSame(alias, fresh.cachedArtwork(" Artist - Topic ", "Reissue", "Song (Official Audio)"))
    }

    @Test
    fun memoryEvictsLeastRecentlyUsedAndDiskStaysBounded() {
        val engine = offlineEngine()
        engine.ingestDirectArtwork("artist|album|song", png) { _, _ -> }
        val initial = fetch(engine)
        assertNotNull(initial)
        repeat(24) { index -> engine.ingestDirectArtwork("artist|album|song $index", png) { _, _ -> } }
        val restored = checkNotNull(engine.cachedArtwork("artist|album|song"))
        assertNotSame(initial, restored)
        assertTrue(checkNotNull(initial).sameAs(restored))
        assertSame(restored, fetch(engine))

        val folder = File(app.cacheDir, "cover_art")
        val old = File(folder, "old.png")
        RandomAccessFile(old, "rw").use { it.setLength(21L * 1024 * 1024) }
        assertTrue(old.setLastModified(1L))
        engine.ingestDirectArtwork("artist|album|new", png) { _, _ -> }
        assertFalse(old.exists())
        assertTrue(folder.listFiles().orEmpty().sumOf { it.length() } <= 20L * 1024 * 1024)
    }

    @Test
    fun deduplicatesItunesSearchAndRewritesArtworkSize() {
        val tasks = ArrayDeque<Runnable>()
        val requests = mutableListOf<HttpURLConnection>()
        val engine = CoverArtEngine(app, Executor { tasks.addLast(it) }) { url ->
            val body = if (url.host == "itunes.apple.com") {
                """{"results":[{"artistName":"Artist","trackName":"Song","collectionName":"Album",
                    "artworkUrl100":"https://example.com/cover/100x100bb.jpg"}]}""".encodeToByteArray()
            } else png
            response(url, body).also { requests.add(it) }
        }
        val results = mutableListOf<Bitmap>()
        repeat(2) { engine.fetchCoverArtAsync(" Artist ", "Album", "Song") { _, art -> results.add(art) } }
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        idleMain()
        assertEquals(2, results.size)
        assertSame(results.first(), results.last())
        assertEquals(432, results.first().width)
        assertEquals(
            "https://itunes.apple.com/search?term=Artist+Song&media=music&entity=song&limit=6",
            requests.first().url.toString()
        )
        assertEquals("https://example.com/cover/432x432bb.jpg", requests.last().url.toString())
        for (connection in requests) {
            assertEquals(3_000, connection.connectTimeout)
            assertEquals(3_000, connection.readTimeout)
            assertFalse(connection.instanceFollowRedirects)
        }
    }

    @Test
    fun artworkDownloadFollowsUpToThreeHttpsRedirects() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            when (url.path) {
                "/search" -> response(url, itunesArtwork("Artist", "Song", "https://example.com/100x100.jpg"))
                "/432x432.jpg" -> response(url, status = 404)
                "/100x100.jpg" -> response(url, status = 302, location = "https://cdn.example.com/redirect.jpg")
                "/redirect.jpg" -> response(url, status = 301, location = "/next.jpg")
                "/next.jpg" -> response(url, status = 307, location = "/final.jpg")
                "/final.jpg" -> response(url, png)
                else -> error("Unexpected request $url")
            }
        }

        assertEquals(432, fetch(engine, allowNetwork = true)?.width)
        assertEquals(listOf(
            "https://example.com/432x432.jpg",
            "https://example.com/100x100.jpg",
            "https://cdn.example.com/redirect.jpg",
            "https://cdn.example.com/next.jpg",
            "https://cdn.example.com/final.jpg"
        ), requests.drop(1).map(URL::toString))
    }

    @Test
    fun artworkDownloadRejectsInsecureOversizedAndExcessiveRedirects() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            when (url.host) {
                "itunes.apple.com" -> {
                    val (title, path) = if ("Artist+Loop" in url.query) "Loop" to "/loop/0" else "Song" to "/100x100.jpg"
                    response(url, itunesArtwork("Artist", title, "https://example.com$path"))
                }
                "api.deezer.com" -> response(url, """{"data":[]}""".encodeToByteArray())
                "www.youtube.com" -> error("Unexpected fallback $url")
                else -> when (url.path) {
                    "/432x432.jpg" -> response(url, status = 302, location = "http://example.com/insecure.jpg")
                    "/100x100.jpg" -> response(
                        url, status = 302, location = "/oversized.jpg", contentLength = 4 * 1024 * 1024 + 1L
                    )
                    else -> {
                        val hop = url.path.substringAfterLast('/').toInt()
                        response(url, status = 302, location = "/loop/${hop + 1}")
                    }
                }
            }
        }

        for (title in listOf("Song", "Loop")) {
            var unavailable = false
            engine.fetchCoverArtAsync(
                "Artist", "Album", title, allowYouTubeFallback = false, onUnavailable = { unavailable = true }
            ) { _, _ -> error("Unexpected artwork") }
            idleMain()
            assertTrue(unavailable)
        }
        assertEquals(listOf("/432x432.jpg", "/100x100.jpg", "/loop/0", "/loop/1", "/loop/2", "/loop/3"),
            requests.filter { it.host == "example.com" }.map { it.path })
        assertEquals(2, requests.count { it.host == "api.deezer.com" })
        assertTrue(requests.none { it.host == "www.youtube.com" })
        assertTrue(requests.all { it.protocol == "https" })
    }

    @Test
    fun itunesRanksTheRealArtistAndSongAboveWrongArtistsAndKaraoke() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            val body = if (url.host == "itunes.apple.com") {
                """{"results":[
                    {"artistName":"Other Artist","trackName":"Bright Lights","collectionName":"Album",
                        "artworkUrl100":"https://example.com/wrong/100x100bb.jpg"},
                    {"artistName":"The Singers","trackName":"Bright Lights","collectionName":"Album (Karaoke)",
                        "artworkUrl100":"https://example.com/karaoke/100x100bb.jpg"},
                    {"artistName":"The Singers & Guests","trackName":"Bright Lights","collectionName":"Album",
                        "artworkUrl100":"https://example.com/collaboration/100x100bb.jpg"},
                    {"artistName":"The Singers","trackName":"Bright Lights","collectionName":"Album",
                        "artworkUrl100":"https://example.com/real/100x100bb.jpg"},
                    {"artistName":"The Singers","trackName":"Next Song","collectionName":"Album",
                        "artworkUrl100":"https://example.com/next/100x100bb.jpg"},
                    {"artistName":"The Singers","trackName":"Next Song","collectionName":"Another Album"}
                ]}""".encodeToByteArray()
            } else png
            response(url, body)
        }

        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("The Singers", "Album", "Bright Lights") { _, bitmap -> artwork = bitmap }
        idleMain()

        assertNotNull(artwork)
        assertEquals(2, requests.size)
        assertEquals("https://example.com/real/432x432bb.jpg", requests.last().toString())
        val tracks = engine.cachedCatalogTracks("The Singers", "Bright Lights")
        assertEquals(listOf("Bright Lights", "Bright Lights", "Next Song"), tracks.map { it.title })
        assertEquals(CatalogTrack("Next Song", "The Singers", "Album", "https://example.com/next/432x432bb.jpg"), tracks.last())
        assertEquals(tracks, engine.cachedCatalogTracks("The Singers", "Another Track"))
    }

    @Test
    fun prefersMatchingCatalogTracksBeforeRecentTracksFromOtherArtists() {
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            val body = if (url.host == "itunes.apple.com") {
                val (artist, title) = if ("Second+Artist" in url.query) "Second Artist" to "Second Song"
                else "First Artist" to "First Song"
                itunesArtwork(artist, title, "https://example.com/100x100.jpg")
            } else png
            response(url, body)
        }
        engine.fetchCoverArtAsync("First Artist", "", "First Song") { _, _ -> }
        engine.fetchCoverArtAsync("Second Artist", "", "Second Song") { _, _ -> }
        idleMain()

        assertEquals(listOf("First Song", "Second Song"),
            engine.cachedCatalogTracks("First Artist", "First Song").map { it.title })
        assertEquals(listOf("First Song", "Second Song"),
            engine.cachedCatalogTracks("First Artist", "Other Song").map { it.title })
        assertEquals(listOf("Second Song", "First Song"),
            engine.cachedCatalogTracks("Unknown Artist", "Unknown Song").map { it.title })
    }

    @Test
    fun itunesDoesNotUseWrongArtistOrKaraokeWhenNoValidMatchExists() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            val body = if (url.host == "itunes.apple.com") {
                """{"results":[
                    {"artistName":"The Others","trackName":"Song","collectionName":"Album",
                        "artworkUrl100":"https://example.com/wrong/100x100bb.jpg"},
                    {"artistName":"The Artist","trackName":"Song","collectionName":"Album (Karaoke)",
                        "artworkUrl100":"https://example.com/karaoke/100x100bb.jpg"}
                ]}""".encodeToByteArray()
            } else png
            response(url, body)
        }
        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("The Artist", "Album", "Song") { _, bitmap -> artwork = bitmap }
        idleMain()

        assertNull(artwork)
        assertEquals(
            listOf("itunes.apple.com", "itunes.apple.com", "api.deezer.com", "www.youtube.com"),
            requests.map { it.host }
        )
    }

    @Test
    fun itunesRetriesDeviceStorefrontAndMatchesASubsetOfTheArtistCredits() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            val body = when {
                url.host == "example.com" -> png
                url.query.endsWith("&country=UA") ->
                    itunesArtwork("Jerry Heil", "Тереза та Марія", "https://example.com/cover/100x100.jpg")
                else -> """{"resultCount":0,"results":[]}""".encodeToByteArray()
            }
            response(url, body)
        }
        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("Jerry Heil & alyona alyona", "", "Тереза та Марія") { _, bitmap -> artwork = bitmap }
        idleMain()

        assertEquals(432, artwork?.width)
        assertEquals(3, requests.size)
        assertEquals("${requests.first()}&country=UA", requests[1].toString())
        assertEquals("https://example.com/cover/432x432.jpg", requests.last().toString())
    }

    @Test
    fun youtubeTopicArtistAndOfficialAudioTitleMatchItunesOnTheFirstSearch() {
        val requests = mutableListOf<String>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url.toString())
            val body = if (url.host == "itunes.apple.com") {
                """{"results":[{"artistName":"M83","trackName":"Midnight City","collectionName":"Hurry Up, We're Dreaming",
                    "artworkUrl100":"https://example.com/m83/100x100bb.jpg"}]}""".encodeToByteArray()
            } else png
            response(url, body)
        }

        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("M83 - Topic", "Hurry Up, We're Dreaming", "Midnight City (Official Audio)") { _, bitmap ->
            artwork = bitmap
        }
        idleMain()

        assertNotNull(artwork)
        assertEquals(listOf(
            "https://itunes.apple.com/search?term=M83+Midnight+City&media=music&entity=song&limit=6",
            "https://example.com/m83/432x432bb.jpg"
        ), requests)
    }

    @Test
    fun combinedVideoTitleSuppliesArtistWhenChannelArtistIsWrongOrBlank() {
        val channels = listOf("Trap Nation", "", "Official", "OtherVEVO", "Other - Topic")
        for ((index, channel) in channels.withIndex()) {
            val requests = mutableListOf<String>()
            // Exercise catalog matching independently for channels that share a normalized cache key.
            val context = object : ContextWrapper(app) {
                override fun getCacheDir() = File(app.cacheDir, "channel-$index")
            }
            val engine = CoverArtEngine(context, immediateExecutor) { url ->
                requests.add(url.toString())
                val body = if (url.host == "itunes.apple.com") {
                    itunesArtwork("Artist", "Song", "https://example.com/cover/100x100.jpg")
                } else png
                response(url, body)
            }

            var artwork: Bitmap? = null
            val title = "Artist - Song (Official Music Video)"
            engine.fetchCoverArtAsync(channel, "", title) { key, bitmap ->
                assertEquals(CoverArtEngine.keyFor(channel, "", title), key)
                artwork = bitmap
            }
            idleMain()

            assertEquals(432, artwork?.width)
            assertEquals(listOf(
                "https://itunes.apple.com/search?term=Artist+Song&media=music&entity=song&limit=6",
                "https://example.com/cover/432x432.jpg"
            ), requests)
        }
    }

    @Test
    fun catalogCanStillMatchASongWithADashInItsTitle() {
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            val body = when (url.host) {
                "itunes.apple.com" -> itunesArtwork("Artist", "Song - Part II", "https://example.com/cover.jpg")
                "api.deezer.com" -> """{"data":[]}""".encodeToByteArray()
                "example.com" -> png
                else -> error("Unexpected request $url")
            }
            response(url, body)
        }

        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("Artist", "", "Song - Part II (Official Music Video)") { _, bitmap -> artwork = bitmap }
        idleMain()

        assertEquals(432, artwork?.width)
    }

    @Test
    fun emptyItunesSearchFallsBackToValidatedDeezerCoverSizes() {
        val requests = mutableListOf<String>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url.toString())
            val body = when (url.host) {
                "itunes.apple.com" -> """{"resultCount":0,"results":[]}""".encodeToByteArray()
                "api.deezer.com" -> """{"data":[
                    {"artist":{"name":"Other Artist"},"title":"Bright Lights","album":{
                        "title":"Album","cover_big":"https://example.com/wrong-artist.jpg"}},
                    {"artist":{"name":"Artist"},"title":"Bright Nights","album":{
                        "title":"Album","cover_big":"https://example.com/wrong-song.jpg"}},
                    {"artist":{"name":"Artist"},"title":"Bright Lights","album":{
                        "title":"Album (Karaoke)","cover_big":"https://example.com/karaoke.jpg"}},
                    {"artist":{"name":"Artist"},"title":"Bright Lights","album":{
                        "title":"Album","cover_big":"http://example.com/big.jpg","cover_medium":"https://example.com/medium.jpg"}}
                ]}""".encodeToByteArray()
                else -> if (url.path == "/big.jpg") byteArrayOf(0) else png
            }
            response(url, body)
        }

        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("ArtistVEVO", "Album", "Bright Lights") { _, bitmap -> artwork = bitmap }
        idleMain()

        assertEquals(432, artwork?.width)
        assertEquals(listOf(
            "https://itunes.apple.com/search?term=Artist+Bright+Lights&media=music&entity=song&limit=6",
            "https://itunes.apple.com/search?term=Artist+Bright+Lights&media=music&entity=song&limit=6&country=UA",
            "https://api.deezer.com/search?q=Artist+Bright+Lights&limit=6",
            "https://example.com/big.jpg",
            "https://example.com/medium.jpg"
        ), requests)
        assertEquals(listOf("Bright Nights", "Bright Lights"),
            engine.cachedCatalogTracks("ArtistVEVO", "Bright Lights").map { it.title })
    }

    @Test
    fun largeYouTubeHtmlWithoutInitialDataFallsBackToFirstStandaloneVideoThumbnail() {
        val requests = mutableListOf<String>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url.toString())
            val body = when (url.host) {
                "itunes.apple.com" -> """{"results":[]}""".encodeToByteArray()
                "api.deezer.com" -> """{"data":[]}""".encodeToByteArray()
                "www.youtube.com" -> ("<html>" + " ".repeat(2 * 1024 * 1024) + """
                    <script type="application/json">
                      {"contents":[
                        {"playlistRenderer":{"videos":[{"childVideoRenderer":{"videoId":"wrongVid123"}}]}},
                        {"videoRenderer":{"videoId":"bad"}},
                        {"videoRenderer":{"title":{"simpleText":"Song"},"videoId":"abcDEF_12-3"}},
                        {"videoRenderer":{"videoId":"laterVID123"}}
                      ]}</script></html>
                """.trimIndent()).encodeToByteArray()
                "i.ytimg.com" -> png
                else -> error("Unexpected request $url")
            }
            response(url, body)
        }

        val artwork = checkNotNull(fetch(engine, allowNetwork = true))
        assertEquals(432, artwork.width)
        assertEquals(432, artwork.height)
        assertEquals(Color.BLUE, artwork.getPixel(36, 216))
        assertEquals(Color.BLUE, artwork.getPixel(396, 216))
        assertEquals(listOf(
            "https://itunes.apple.com/search?term=Artist+Song&media=music&entity=song&limit=6",
            "https://itunes.apple.com/search?term=Artist+Song&media=music&entity=song&limit=6&country=UA",
            "https://api.deezer.com/search?q=Artist+Song&limit=6",
            "https://www.youtube.com/results?search_query=Artist+Song&sp=EgIQAQ%3D%3D",
            "https://i.ytimg.com/vi/abcDEF_12-3/hqdefault.jpg"
        ), requests)
    }

    @Test
    fun youtubeWatchLinkCanFallBackToMediumThumbnail() {
        val thumbnails = mutableListOf<String>()
        var disconnected = false
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            when (url.host) {
                "itunes.apple.com" -> response(url, """{"results":[]}""".encodeToByteArray())
                "api.deezer.com" -> response(url, """{"data":[]}""".encodeToByteArray())
                "www.youtube.com" -> {
                    val html = """<a href="/watch?v=badID">Invalid</a>
                        <a href="/watch?v=abcDEF_12-3&amp;list=playlist">Song</a>""" +
                        " ".repeat(300 * 1024) + """{"videoRenderer":{"videoId":"laterVID123"}}"""
                    response(url, html.encodeToByteArray(), onDisconnect = { disconnected = true })
                }
                "i.ytimg.com" -> {
                    thumbnails.add(url.path)
                    if (url.path.endsWith("/hqdefault.jpg")) response(url, status = 404) else response(url, png)
                }
                else -> error("Unexpected request $url")
            }
        }

        assertEquals(432, fetch(engine, allowNetwork = true)?.width)
        assertEquals(listOf("/vi/abcDEF_12-3/hqdefault.jpg", "/vi/abcDEF_12-3/mqdefault.jpg"), thumbnails)
        assertTrue(disconnected)
    }

    @Test
    fun itunesRetriesTheCleanTitleAndReusesDownloadedArtworkAcrossAlbums() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            val body = when {
                url.host != "itunes.apple.com" -> png
                url.query.startsWith("term=Artist+Song&") ->
                    """{"results":[{"artistName":"Artist","trackName":"Song","collectionName":"Album",
                        "artworkUrl100":"https://example.com/cover/100x100bb.jpg"}]}""".encodeToByteArray()
                else -> """{"results":[]}""".encodeToByteArray()
            }
            response(url, body)
        }
        val title = "Song (feat. Guest) [Deluxe] - Remastered 2024"
        var artwork: Bitmap? = null
        engine.fetchCoverArtAsync("Artist", "Album", title) { _, bitmap -> artwork = bitmap }
        idleMain()

        assertNotNull(artwork)
        assertEquals(
            listOf("term=Artist+Song&media=music&entity=song&limit=6"),
            requests.filter { it.host == "itunes.apple.com" }.map { it.query }
        )
        assertSame(artwork, engine.cachedArtwork("Artist", "Other album", title))
        assertSame(artwork, engine.cachedArtwork("Artist - Topic", "Other album", "Song (Official Audio)"))
        val fresh = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            error("Unexpected network request")
        }
        var restored: Bitmap? = null
        val replayedTitle = "Song (Radio Edit)"
        fresh.fetchCoverArtAsync("Artist", "", replayedTitle) { key, bitmap ->
            assertEquals(CoverArtEngine.keyFor("Artist", "", replayedTitle), key)
            restored = bitmap
        }
        idleMain()
        assertTrue(checkNotNull(artwork).sameAs(checkNotNull(restored)))
        assertEquals(2, requests.size)
    }

    @Test
    fun matchesGothVariantsWithSpaceCollapsedArtistBulletAndYouTubeConsent() {
        fun itunesEngine(): CoverArtEngine = CoverArtEngine(app, immediateExecutor) { url ->
            val body = when {
                url.host == "itunes.apple.com" && (
                    url.query.startsWith("term=SidewalksAndSkeletons+Goth&") ||
                        url.query.startsWith("term=Sidewalks+and+Skeletons+Goth&") ||
                        url.query.startsWith("term=goth&")
                    ) -> itunesArtwork("Sidewalks and Skeletons", "Goth", "https://example.com/goth/100x100.jpg")
                url.host == "example.com" -> png
                else -> """{"results":[]}""".encodeToByteArray()
            }
            response(url, body)
        }

        var collapsedArt: Bitmap? = null
        itunesEngine().fetchCoverArtAsync("SidewalksAndSkeletons", "", "Goth (Slowed + Reverb)") { _, b ->
            collapsedArt = b
        }
        idleMain()
        assertEquals(432, collapsedArt?.width)

        var bulletArt: Bitmap? = null
        itunesEngine().fetchCoverArtAsync("Sidewalks and Skeletons • White Light", "", "Goth - Slowed + Reverb") { _, b ->
            bulletArt = b
        }
        idleMain()
        assertEquals(432, bulletArt?.width)

        var titleOnlyArt: Bitmap? = null
        itunesEngine().fetchCoverArtAsync("", "", "goth") { _, b ->
            titleOnlyArt = b
        }
        idleMain()
        assertEquals(432, titleOnlyArt?.width)

        lateinit var youtubeConnection: HttpURLConnection
        val youtubeEngine = CoverArtEngine(app, immediateExecutor) { url ->
            val body = when (url.host) {
                "itunes.apple.com" -> """{"results":[]}""".encodeToByteArray()
                "api.deezer.com" -> """{"data":[]}""".encodeToByteArray()
                "www.youtube.com" -> """{"videoRenderer":{"videoId":"gothVID_123"}}""".encodeToByteArray()
                "i.ytimg.com" -> png
                else -> error("Unexpected request $url")
            }
            response(url, body).also { conn ->
                if (url.host == "www.youtube.com") youtubeConnection = conn
            }
        }
        var youtubeArt: Bitmap? = null
        youtubeEngine.fetchCoverArtAsync("Random Reupload Channel", "", "Goth") { _, b -> youtubeArt = b }
        idleMain()
        assertEquals("SOCS=CAI", youtubeConnection.getRequestProperty("Cookie"))
        assertEquals(432, youtubeArt?.width)
    }

    @Test
    fun canSkipYouTubeFallbackAfterCatalogMisses() {
        val requests = mutableListOf<String>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url.host)
            val body = when (url.host) {
                "itunes.apple.com" -> """{"results":[]}"""
                "api.deezer.com" -> """{"data":[]}"""
                else -> error("Unexpected request $url")
            }
            response(url, body.encodeToByteArray())
        }

        var unavailable = false
        engine.fetchCoverArtAsync(
            "Artist", "Album", "Song", allowYouTubeFallback = false, onUnavailable = { unavailable = true }
        ) { _, _ -> error("Unexpected artwork") }
        idleMain()

        assertTrue(unavailable)
        assertEquals(listOf("itunes.apple.com", "itunes.apple.com", "api.deezer.com"), requests)
    }

    @Test
    fun catalogNetworkErrorsStillTryTheRegionalStorefrontAndRawTitles() {
        val requests = mutableListOf<URL>()
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests.add(url)
            throw IOException("Offline")
        }

        var unavailable = false
        engine.fetchCoverArtAsync(
            "Channel", "Album", "Artist - Song (Official Video)", allowYouTubeFallback = false, onUnavailable = { unavailable = true }
        ) { _, _ -> error("Unexpected artwork") }
        idleMain()

        assertTrue(unavailable)
        assertEquals("itunes.apple.com", requests.first().host)
        assertTrue(requests.first().query.startsWith("term=Artist+Song&"))
        assertFalse(requests.first().query.contains("country="))
        assertTrue(requests.any { it.query.endsWith("&country=UA") })
        assertTrue(requests.any { it.host == "itunes.apple.com" && "Official+Video" in it.query })
        assertTrue(requests.any { it.host == "api.deezer.com" })
    }

    @Test
    fun cancelLookupDisconnectsActiveConnection() {
        val key = CoverArtEngine.keyFor("Artist", "Album", "Song")
        var disconnects = 0
        var unavailable = false
        var requests = 0
        lateinit var engine: CoverArtEngine
        engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests++
            object : HttpURLConnection(url) {
                override fun getResponseCode(): Int {
                    engine.cancelLookup(key)
                    assertEquals(1, disconnects)
                    throw IOException("Disconnected")
                }
                override fun disconnect() { disconnects++ }
                override fun connect() = Unit
                override fun usingProxy() = false
            }
        }

        engine.fetchCoverArtAsync("Artist", "Album", "Song", onUnavailable = { unavailable = true }) { _, _ ->
            error("Unexpected artwork")
        }
        idleMain()

        assertEquals(1, requests)
        assertEquals(1, disconnects)
        assertFalse(unavailable)
    }

    @Test
    fun negativeSearchSkipsRepeatRequestsAndNetworkErrorUsesShortBackoff() {
        var requests = 0
        var failNetwork = true
        val engine = CoverArtEngine(app, immediateExecutor) { url ->
            requests++
            if (failNetwork) throw java.io.IOException("Offline")
            response(url, """{"results":[]}""".encodeToByteArray())
        }
        assertNull(fetch(engine, allowNetwork = true))
        val afterFirstError = requests
        assertNull(fetch(engine, allowNetwork = true))
        assertEquals(afterFirstError, requests)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(15_001L))
        failNetwork = false
        assertNull(fetch(engine, allowNetwork = true))
        assertTrue(requests > afterFirstError)
        engine.ingestDirectArtwork("artist|album|song", png) { _, _ -> }
        assertNotNull(fetch(engine))
    }

    @Test fun youtubeFirstAndMusicFallbackAfterCatalogFailure() {
        for ((index, renderer) in listOf(
            """{"compactVideoRenderer":{"videoId":"abcDEF_12-3"}}""",
            """{"lockupViewModel":{"contentId":"abcDEF_12-3","contentType":"LOCKUP_CONTENT_TYPE_VIDEO"}}""",
            """{"videoRenderer":{"videoId":"abcDEF_12-3"}}"""
        ).withIndex()) {
            val hosts = mutableListOf<String>()
            val engine = CoverArtEngine(app, immediateExecutor) { url ->
                hosts.add(url.host)
                when (url.host) {
                    "www.youtube.com" -> response(url, ("""{"videoId":"wrongVid123"}""" + renderer).encodeToByteArray())
                    "i.ytimg.com" -> {
                        assertEquals("/vi/abcDEF_12-3/hqdefault.jpg", url.path)
                        response(url, png)
                    }
                    else -> throw IOException("Catalog unavailable")
                }
            }
            var found = false
            engine.fetchCoverArtAsync("Channel", "", "Video $index", youtubeFirst = index != 2) { _, _ -> found = true }
            idleMain()
            assertTrue(found)
            val catalogs = if (index == 2) listOf("itunes.apple.com", "itunes.apple.com", "api.deezer.com") else emptyList()
            assertEquals(catalogs + listOf("www.youtube.com", "i.ytimg.com"), hosts)
        }
    }

    private fun offlineEngine() = CoverArtEngine(app, immediateExecutor) { error("Unexpected network request") }

    private fun fetch(engine: CoverArtEngine, allowNetwork: Boolean = false): Bitmap? {
        var result: Bitmap? = null
        engine.fetchCoverArtAsync("Artist", "Album", "Song", allowNetwork) { _, art -> result = art }
        idleMain()
        return result
    }

    private fun idleMain() = shadowOf(Looper.getMainLooper()).idle()

    private fun itunesArtwork(artist: String, title: String, url: String): ByteArray =
        """{"results":[{"artistName":"$artist","trackName":"$title","artworkUrl100":"$url"}]}""".encodeToByteArray()

    private fun response(
        url: URL,
        body: ByteArray = byteArrayOf(),
        status: Int = HttpURLConnection.HTTP_OK,
        location: String? = null,
        contentLength: Long = body.size.toLong(),
        onDisconnect: () -> Unit = {}
    ) = object : HttpURLConnection(url) {
        override fun getResponseCode(): Int = status
        override fun getContentLengthLong(): Long = contentLength
        override fun getHeaderField(name: String): String? = if (name.equals("Location", ignoreCase = true)) location else null
        override fun getInputStream() = body.inputStream()
        override fun disconnect() = onDisconnect()
        override fun usingProxy(): Boolean = false
        override fun connect() = Unit
    }
}
