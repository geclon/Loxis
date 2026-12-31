package com.gw7.netbridge.ams

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.MediaDescription
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Looper
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.net.Uri
import android.widget.RemoteViews
import androidx.core.content.FileProvider
import com.gw7.netbridge.ancs.AncsAppIconStore
import com.gw7.netbridge.media.LoxisMediaPlayerActivity
import com.gw7.netbridge.media.MediaControlsRouter
import com.gw7.netbridge.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.util.concurrent.Executor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBuild
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [RecordingMediaSession::class])
class AmsMediaSessionBridgeTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val originalManufacturer = Build.MANUFACTURER

    @Before
    fun registerSamsungMediaController() {
        ShadowBuild.setManufacturer("Samsung")
        val component = ComponentName(
            MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE,
            "${MediaControlsRouter.SAMSUNG_MEDIA_CONTROLLER_PACKAGE}.view.launcher.LauncherActivity"
        )
        val filter = IntentFilter(MediaControlsRouter.ACTION_MEDIA_CONTROLS).apply {
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val pm = shadowOf(app.packageManager)
        pm.addActivityIfNotPresent(component)
        pm.addIntentFilterForActivity(component, filter)
    }

    @After
    fun restoreWatchManufacturer() {
        ShadowBuild.setManufacturer(originalManufacturer)
    }

    @Test
    @Suppress("DEPRECATION")
    fun keepsPlayingAndPausedMediaOngoingAndFallsBackToDefaultActions() {
        val commands = mutableListOf<Int>()
        val bridge = testBridge { commands.add(it) }
        val playing = AmsTrackState(
            title = "Song",
            artist = "Artist",
            playerName = "Music",
            playbackState = AmsPlaybackState.PLAYING,
            supportedCommands = setOf(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE, AmsRemoteCommandId.NEXT_TRACK)
        )
        try {
            bridge.update(playing)
            val session = sessionOf(bridge)
            val recorded = Shadow.extract<RecordingMediaSession>(session)
            assertTrue(session.isActive)
            assertEquals(PlaybackState.STATE_PLAYING, recorded.state.state)
            assertEquals(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
                recorded.recordedFlags
            )
            assertEquals(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT,
                recorded.state.actions
            )
            assertEquals("Song", recorded.recordedMetadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE))
            assertEquals("Artist", recorded.recordedMetadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))
            val playingIcon = checkNotNull(nowBarNotification())
            val source = IosAppCatalog.resolve(playing.playerName)
            assertWatchfaceNotification(playingIcon, source, "Song")
            assertEquals(1, manager.activeNotifications.size)
            assertEquals("phone_media_channel", playingIcon.channelId)
            val channel = checkNotNull(manager.getNotificationChannel(playingIcon.channelId))
            assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
            assertNull(channel.sound)
            assertFalse(channel.shouldVibrate())
            assertFalse(channel.canShowBadge())

            val callback = checkNotNull(recorded.recordedCallback)
            callback.onPause()
            advanceMain(1L)
            val paused = playing.copy(
                playbackState = AmsPlaybackState.PAUSED,
                playbackRate = 1f,
                elapsedMs = 12_000L,
                supportedCommands = emptySet()
            )
            bridge.update(paused)
            assertSame(session, sessionOf(bridge))
            assertTrue(session.isActive)
            assertEquals(PlaybackState.STATE_PAUSED, recorded.state.state)
            assertEquals(0f, recorded.state.playbackSpeed, 0f)
            assertEquals(12_000L, recorded.state.position)
            assertEquals(
                PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS,
                recorded.state.actions
            )
            val pausedIcon = checkNotNull(nowBarNotification())
            assertWatchfaceNotification(pausedIcon, source, "Song")
            assertEquals(playingIcon.`when`, pausedIcon.`when`)
            assertEquals(1, manager.activeNotifications.size)
            advanceMain(60_000L)
            bridge.update(paused.copy(volumeFraction = 0.75f))
            assertTrue(session.isActive)
            assertEquals(pausedIcon.`when`, checkNotNull(nowBarNotification()).`when`)
            assertEquals(1, manager.activeNotifications.size)

            callback.onPlay()
            assertEquals(listOf(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE, AmsRemoteCommandId.PLAY), commands)
            bridge.update(playing)
            assertSame(session, sessionOf(bridge))
            assertEquals(PlaybackState.STATE_PLAYING, recorded.state.state)
            val resumedIcon = checkNotNull(nowBarNotification())
            assertWatchfaceNotification(resumedIcon, source, "Song")
            assertEquals(playingIcon.`when`, resumedIcon.`when`)
            assertEquals(1, manager.activeNotifications.size)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun remembersVisitedQueueRowsUntilThePlayerChanges() {
        val bridge = testBridge()
        val first = AmsTrackState(title = "First", artist = "First artist", album = "First album",
            playerName = "Music", queueIndex = 0, queueCount = 3)
        try {
            bridge.update(first, fetchCoverArt = false)
            val second = first.copy(title = "Second", artist = "Second artist", album = "Second album", queueIndex = 1)
            bridge.update(second, fetchCoverArt = false)
            val recorded = recordingOf(bridge)
            assertEquals(listOf("First", "Second", "Track 3 of 3"), recorded.recordedQueue?.map { it.description.title })
            assertEquals("First artist", recorded.recordedQueue?.first()?.description?.subtitle)
            assertEquals("First album", recorded.recordedQueue?.first()?.description?.description)
            assertEquals(1L, recorded.state.activeQueueItemId)

            bridge.update(first, fetchCoverArt = false)
            assertEquals("Second", recorded.recordedQueue?.get(1)?.description?.title)
            bridge.update(second.copy(playerName = "Spotify"), fetchCoverArt = false)
            assertEquals(listOf("Track 1 of 3", "Second", "Track 3 of 3"),
                recordingOf(bridge).recordedQueue?.map { it.description.title })
        } finally {
            bridge.release()
        }
    }

    @Test
    fun keepsPreviousQueueRowWhenTheNextTitleArrivesBeforeItsIndex() {
        val bridge = testBridge()
        val first = AmsTrackState(title = "First Song", artist = "Artist 1", playerName = "YouTube Music",
            queueIndex = 77, queueCount = 79)
        val second = first.copy(title = "Second Song", artist = "Artist 2")
        try {
            bridge.update(first, fetchCoverArt = false)
            val recorded = recordingOf(bridge)
            fun row(id: Long) = checkNotNull(recorded.recordedQueue).first { it.queueId == id }.description

            assertEquals("First Song", row(77).title)
            assertEquals("Artist 1", row(77).subtitle)

            bridge.update(second, fetchCoverArt = false)
            assertEquals("Second Song", recorded.recordedMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
            advanceMain(483)
            assertEquals(77L, recorded.state.activeQueueItemId)
            assertEquals("First Song", row(77).title)
            assertEquals("Artist 1", row(77).subtitle)

            bridge.update(second.copy(queueIndex = 78), fetchCoverArt = false)
            assertEquals(78L, recorded.state.activeQueueItemId)
            assertEquals("Track 77 of 79", row(76).title)
            assertEquals("First Song", row(77).title)
            assertEquals("Artist 1", row(77).subtitle)
            assertEquals("Second Song", row(78).title)
            assertEquals("Artist 2", row(78).subtitle)

            bridge.update(second.copy(title = "Second Song (Live)", queueIndex = 78), fetchCoverArt = false)
            assertEquals("Second Song (Live)", row(78).title)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun catalogArtworkDoesNotCreateAQueueWithoutPhoneCount() {
        val currentPng = coverPng(Color.BLUE)
        val results = """{"results":[
            {"trackName":"Current","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/current/100x100.jpg"},
            {"trackName":"Next","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/next/100x100.jpg"},
            {"trackName":"Later","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/later/100x100.jpg"}
        ]}""".encodeToByteArray()
        val requests = mutableListOf<String>()
        val engine = CoverArtEngine(app, Executor { it.run() }) { url ->
            requests.add(url.host + url.path)
            val body = when (url.host) {
                "itunes.apple.com" -> results
                "example.com" -> currentPng
                else -> error("Unexpected request $url")
            }
            artworkResponse(url) { body }
        }
        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            val current = AmsTrackState(title = "Current", artist = "Artist", album = "Album")
            bridge.update(current)
            assertNull(recordingOf(bridge).recordedQueue)
            advanceMain(15)

            val recorded = recordingOf(bridge)
            assertNull(recorded.recordedQueue)
            assertEquals(-1L, recorded.state.activeQueueItemId)
            assertSame(engine.cachedArtwork("Artist", "Album", "Current"), albumArtworkOf(bridge))
            assertNull(engine.cachedArtwork("Artist", "Album", "Next"))
            assertEquals(listOf("itunes.apple.com/search", "example.com/current/432x432.jpg"), requests)

            bridge.update(current.copy(queueCount = 3))
            assertEquals(listOf("Track 1 of 3", "Track 2 of 3", "Track 3 of 3"),
                recorded.recordedQueue?.map { it.description.title })
            assertEquals(-1L, recorded.state.activeQueueItemId)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keepsUnvisitedRowsAsPlaceholdersAndPrefetchesVisitedTracks() {
        val png = coverPng(Color.BLUE)
        val results = """{"results":[
            {"trackName":"Current","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/current/100x100.jpg"},
            {"trackName":"Next","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/next/100x100.jpg"},
            {"trackName":"Nearby","artistName":"Artist","collectionName":"Album","artworkUrl100":"https://example.com/nearby/100x100.jpg"}
        ]}""".encodeToByteArray()
        val imageRequests = mutableListOf<String>()
        val engine = CoverArtEngine(app, Executor { it.run() }) { url ->
            artworkResponse(url) {
                if (url.host == "itunes.apple.com") results else {
                    imageRequests.add(url.path)
                    png
                }
            }
        }
        val current = AmsTrackState(title = "Current", artist = "Artist", album = "Album", playerName = "YouTube Music",
            queueIndex = 80, queueCount = 81)
        engine.fetchCoverArtAsync(current.artist, current.album, current.title) { _, _ -> }
        advanceMain(0)
        val cached = checkNotNull(engine.cachedArtwork(current.artist, current.album, current.title))

        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(current)
            assertSame(cached, albumArtworkOf(bridge))
            val recorded = recordingOf(bridge)
            val rows = checkNotNull(recorded.recordedQueue)
            assertEquals(81, rows.size)
            assertEquals("Track 1 of 81", rows.first().description.title)
            assertEquals(listOf("Track 80 of 81", "Current"), rows.takeLast(2).map { it.description.title })
            assertEquals(listOf(79L, 80L), rows.takeLast(2).map { it.queueId })
            assertEquals(80L, recorded.state.activeQueueItemId)
            assertEquals(listOf("/current/432x432.jpg"), imageRequests)
            assertNull(engine.cachedArtwork("Artist", "Album", "Next"))

            val nearEnd = current.copy(queueIndex = 298, queueCount = 300)
            bridge.update(nearEnd)
            val boundedRows = checkNotNull(recorded.recordedQueue)
            assertEquals(200, boundedRows.size)
            assertEquals(100L, boundedRows.first().queueId)
            assertEquals(299L, boundedRows.last().queueId)
            assertEquals("Track 300 of 300", boundedRows.last().description.title)
            assertEquals(298L, recorded.state.activeQueueItemId)
            assertEquals(listOf("/current/432x432.jpg"), imageRequests)

            bridge.update(nearEnd.copy(title = "Next", queueIndex = 299), fetchCoverArt = false)
            bridge.update(nearEnd)
            assertEquals("Next", recorded.recordedQueue?.last()?.description?.title)
            assertEquals(listOf("/current/432x432.jpg", "/next/432x432.jpg"), imageRequests)
            assertNotNull(engine.cachedArtwork("Artist", "Album", "Next"))
        } finally {
            bridge.release()
        }
    }

    @Test
    fun usesAppLabelOnWatchfaceWhenTrackTitleIsBlank() {
        val bridge = testBridge()
        val track = AmsTrackState(
            title = " ",
            artist = "Artist",
            playerName = "Music",
            playbackState = AmsPlaybackState.PLAYING
        )
        try {
            bridge.update(track, fetchCoverArt = false)
            val source = IosAppCatalog.resolve(track.playerName)
            assertWatchfaceNotification(checkNotNull(nowBarNotification()), source, source.displayLabel)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun removesLegacyTokenBearingNotification() {
        val legacySession = MediaSession(app, "legacy", Bundle())
        try {
            manager.createNotificationChannel(NotificationChannel("legacy", "Legacy", NotificationManager.IMPORTANCE_LOW))
            manager.notify("NetBridgeAms", 1, Notification.Builder(app, "legacy")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setStyle(Notification.MediaStyle().setMediaSession(legacySession.sessionToken))
                .build())
            assertTrue(manager.activeNotifications.single().notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))

            val bridge = testBridge()
            try {
                assertTrue(manager.activeNotifications.isEmpty())
                bridge.update(AmsTrackState(title = "Song", playbackState = AmsPlaybackState.PLAYING))
                assertTrue(sessionOf(bridge).isActive)
                assertFalse(manager.activeNotifications.single().notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
            } finally {
                bridge.release()
            }
        } finally {
            manager.cancel("NetBridgeAms", 1)
            legacySession.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun refreshesCurrentSourceWhenItsIconArrives() {
        registerAppIconPath()
        val tasks = ArrayDeque<Runnable>()
        val image = coverPng(Color.BLUE)
        val store = AncsAppIconStore(app, { url, _ ->
            if (url.host == "itunes.apple.com") {
                """{"results":[{"artworkUrl100":"https://example.com/icon.png"}]}""".encodeToByteArray()
            } else image
        }, Executor { tasks.addLast(it) })
        val bridge = AmsMediaSessionBridge(app, appIconStore = store) {}
        fun cardIcon(): Icon = checkNotNull(nowBarNotification()?.extras?.getBundle("customDisplayBundle")
            ?.getBundle("nowBarData")?.getParcelable("cardIconLeft", Icon::class.java))
        val track = AmsTrackState(title = "Song", playerName = "Spotify")
        try {
            bridge.update(track, fetchCoverArt = false)
            assertEquals(R.drawable.ic_media_music, cardIcon().resId)
            bridge.update(track.copy(playerName = "YouTube"), fetchCoverArt = false)
            tasks.removeFirst().run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(R.drawable.ic_media_video, cardIcon().resId)
            tasks.removeFirst().run()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(Icon.TYPE_BITMAP, cardIcon().type)
            val extras = recordingOf(bridge).recordedExtras
            assertEquals(store.cachedIconUri("com.google.ios.youtube"), extras.getParcelable("APP_ICON_URI", Uri::class.java))
            assertEquals("content", extras.getParcelable("APP_ICON_URI", Uri::class.java)?.scheme)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun postsAlreadyPausedTrackWhenNotificationPermissionBecomesAvailable() {
        val bridge = testBridge()
        val track = AmsTrackState(title = "Paused song")
        val notifications = shadowOf(manager)
        try {
            notifications.setNotificationsEnabled(false)
            bridge.update(track)
            assertTrue(sessionOf(bridge).isActive)
            assertNull(nowBarNotification())

            notifications.setNotificationsEnabled(true)
            bridge.refreshNowBar()
            assertEquals("Paused song", checkNotNull(nowBarNotification()).extras.getString(Notification.EXTRA_TITLE))

            notifications.setNotificationsEnabled(false)
            // Simulate the system removing the notification when permission is revoked.
            manager.cancel("NetBridgeNowBar", 3)
            bridge.refreshNowBar()
            assertNull(nowBarNotification())

            notifications.setNotificationsEnabled(true)
            bridge.refreshNowBar()
            assertEquals("Paused song", checkNotNull(nowBarNotification()).extras.getString(Notification.EXTRA_TITLE))
        } finally {
            notifications.setNotificationsEnabled(true)
            bridge.release()
        }
    }

    @Test
    fun publishesBrandingAndCustomSlotsWithNewTokens() {
        val commands = mutableListOf<Int>()
        val bridge = testBridge { commands.add(it) }
        val track = AmsTrackState(
            title = "Song",
            playerName = "Music",
            volumeFraction = 0.62f,
            queueIndex = 1,
            queueCount = 3,
            supportedCommands = setOf(
                AmsRemoteCommandId.NEXT_TRACK, AmsRemoteCommandId.PREVIOUS_TRACK,
                AmsRemoteCommandId.LIKE_TRACK, AmsRemoteCommandId.DISLIKE_TRACK, AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE,
                AmsRemoteCommandId.ADVANCE_REPEAT_MODE, AmsRemoteCommandId.SKIP_FORWARD
            )
        )
        try {
            bridge.update(track)
            val first = sessionOf(bridge)
            val firstRecording = recordingOf(bridge)
            val packageKey = "BRIDGED_SESSION_PACKAGE_NAME"
            assertEquals("com.apple.android.music", firstRecording.recordedSessionInfo?.getString(packageKey))
            assertEquals("com.apple.android.music", firstRecording.recordedExtras.getString(packageKey))
            assertEquals("Apple Music", firstRecording.recordedExtras.getString("BRIDGED_SESSION_APP_LABEL"))
            val icon = IosAppCatalog.resourceUri(app, IosAppCatalog.resolve("Music").iconResId)
            assertNull(firstRecording.recordedMetadata?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI))
            for (key in listOf("BRIDGED_SESSION_APP_ICON", "APP_ICON_URI", "BRIDGED_SESSION_MEDIA_NOTIFICATION_ICON")) {
                assertEquals(icon, firstRecording.recordedExtras.getParcelable(key, Uri::class.java))
            }
            assertEquals(10, firstRecording.volume.currentVolume)
            assertEquals(1L, firstRecording.state.activeQueueItemId)
            assertEquals(listOf("Track 1 of 3", "Song", "Track 3 of 3"), firstRecording.recordedQueue?.map { it.description.title })
            assertEquals("Up Next", firstRecording.recordedQueueTitle)
            firstRecording.recordedCallback?.onSkipToQueueItem(2L)
            assertEquals(listOf(AmsRemoteCommandId.NEXT_TRACK), commands)

            bridge.update(track, preferCustomSlots = true)
            val custom = sessionOf(bridge)
            assertNotSame(first, custom)
            assertFalse(first.isActive)
            val recording = recordingOf(bridge)
            assertEquals("com.apple.android.music", recording.recordedSessionInfo?.getString(packageKey))
            val wearExtra = "android.support.wearable.media.extra."
            for (suffix in listOf("PREVIOUS", "NEXT")) {
                val key = wearExtra + "RESERVE_SLOT_SKIP_TO_" + suffix
                assertTrue(recording.recordedExtras.containsKey(key))
                assertFalse(recording.recordedExtras.getBoolean(key))
            }
            assertEquals(0L, recording.state.actions and (PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS))
            assertTrue(recording.state.actions and PlaybackState.ACTION_FAST_FORWARD != 0L)
            assertTrue(recording.state.actions and PlaybackState.ACTION_SEEK_TO != 0L)
            assertEquals(listOf("ACTION_LIKE", "ACTION_SHUFFLE", "ACTION_REPEAT"), recording.state.customActions.map { it.action })
            for (action in recording.state.customActions) {
                assertEquals(IosAppCatalog.resourceUri(app, action.icon), action.extras.getParcelable("COMMAND_ICON_URI", Uri::class.java))
                assertTrue(action.extras.getBoolean(wearExtra + "CUSTOM_ACTION_SHOW_ON_WEAR"))
            }
            recording.recordedCallback?.onCustomAction("ACTION_LIKE", null)
            assertEquals(AmsRemoteCommandId.LIKE_TRACK, commands.last())
            assertEquals("Dislike", recording.state.customActions.first().name)

            bridge.update(track.copy(playerName = "Spotify"), preferCustomSlots = true)
            val spotify = sessionOf(bridge)
            assertNotSame(custom, spotify)
            assertEquals("com.spotify.music", recordingOf(bridge).recordedExtras.getString(packageKey))
            val iconNotification = checkNotNull(nowBarNotification())
            assertEquals(IosAppCatalog.resolve("Spotify").iconResId, iconNotification.smallIcon.resId)
            assertFalse(iconNotification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
            assertEquals(1, manager.activeNotifications.size)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun likedTrackCanToggleWithOnlyLikeCommand() {
        val commands = mutableListOf<Int>()
        val bridge = testBridge { commands.add(it) }
        try {
            bridge.update(
                AmsTrackState(title = "Song", liked = true, supportedCommands = setOf(AmsRemoteCommandId.LIKE_TRACK)),
                fetchCoverArt = false
            )
            val recording = recordingOf(bridge)
            assertEquals("ACTION_LIKE", recording.state.customActions.single().action)
            assertEquals(R.drawable.ic_action_like_on, recording.state.customActions.single().icon)
            checkNotNull(recording.recordedCallback).onCustomAction("ACTION_LIKE", null)
            assertEquals(listOf(AmsRemoteCommandId.LIKE_TRACK), commands)
            assertEquals(R.drawable.ic_action_like_off, recording.state.customActions.single().icon)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun allSourcesRequestThumbnailFallbackAndOnlyYouTubeSearchesItFirst() {
        for (source in listOf("YouTube", "YouTube Music", "Spotify", "Apple Music")) {
            val requests = mutableListOf<String>()
            val engine = CoverArtEngine(app, Executor { it.run() }) { url ->
                requests.add(url.host)
                artworkResponse(url) {
                    when (url.host) {
                        "itunes.apple.com" -> """{"results":[]}"""
                        "api.deezer.com" -> """{"data":[]}"""
                        "www.youtube.com" -> "<html></html>"
                        else -> error("Unexpected request $url")
                    }.encodeToByteArray()
                }
            }
            val bridge = AmsMediaSessionBridge(app, engine) {}
            try {
                bridge.update(AmsTrackState(title = "Song", playerName = source))
                advanceMain(15)
                assertTrue(source, "api.deezer.com" in requests)
                assertTrue(source, "www.youtube.com" in requests)
                assertEquals(source, if (source == "YouTube") "www.youtube.com" else "itunes.apple.com", requests.first())
            } finally {
                bridge.release()
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun cachedCoverDoesNotBlockSessionIconUriRefresh() {
        registerAppIconPath()
        val tasks = ArrayDeque<Runnable>()
        val engine = CoverArtEngine(app, Executor { it.run() }) { error("Unexpected artwork request") }
        engine.ingestDirectArtwork("artist|album|song", coverPng(Color.RED)) { _, _ -> }
        val store = AncsAppIconStore(app, { url, _ ->
            if (url.host == "itunes.apple.com") {
                """{"results":[{"artworkUrl100":"https://example.com/icon.png"}]}""".encodeToByteArray()
            } else coverPng(Color.BLUE)
        }, Executor { tasks.addLast(it) })
        val bridge = AmsMediaSessionBridge(app, engine, appIconStore = store) {}
        try {
            bridge.update(AmsTrackState(title = "Song", artist = "Artist", album = "Album", playerName = "Spotify"))
            val recording = recordingOf(bridge)
            val metadata = recording.recordedMetadata
            assertEquals("android.resource", recording.recordedExtras.getParcelable("APP_ICON_URI", Uri::class.java)?.scheme)
            tasks.removeFirst().run()
            advanceMain(0)
            val uri = checkNotNull(recording.recordedExtras.getParcelable("APP_ICON_URI", Uri::class.java))
            assertEquals("content", uri.scheme)
            assertEquals("${app.packageName}.appicons.fileprovider", uri.authority)
            assertEquals(uri, recording.recordedExtras.getParcelable("BRIDGED_SESSION_APP_ICON", Uri::class.java))
            assertEquals(uri, recording.recordedExtras.getParcelable("BRIDGED_SESSION_MEDIA_NOTIFICATION_ICON", Uri::class.java))
            assertSame(metadata, recording.recordedMetadata)
            assertEquals(Color.RED, albumArtworkOf(bridge).getPixel(0, 0))
        } finally {
            bridge.release()
        }
    }

    private fun registerAppIconPath() {
        // FileProvider expects Android's "/" paths, even inside Robolectric on Windows.
        val authority = "${app.packageName}.appicons.fileprovider"
        val directory = File(app.cacheDir, "ancs_icons").canonicalFile
        val strategyClass = Class.forName("androidx.core.content.FileProvider\$PathStrategy")
        val strategy = Proxy.newProxyInstance(strategyClass.classLoader, arrayOf(strategyClass)) { _, method, args ->
            check(method.name == "getUriForFile")
            val icon = (args.single() as File).canonicalFile
            check(icon.parentFile == directory && icon.isFile)
            Uri.Builder().scheme("content").authority(authority)
                .appendPath("app_icons").appendPath(icon.name).build()
        }
        val strategies = ReflectionHelpers.getStaticField<MutableMap<String, Any>>(FileProvider::class.java, "sCache")
        strategies[authority] = strategy
    }

    @Test
    fun appIconStartsIndependentlyOfCoverArt() {
        val coverTasks = ArrayDeque<Runnable>()
        val iconTasks = ArrayDeque<Runnable>()
        val engine = CoverArtEngine(app, Executor { coverTasks.addLast(it) }) { url ->
            artworkResponse(url) {
                (if (url.host == "itunes.apple.com") """{"results":[]}""" else """{"data":[]}""").encodeToByteArray()
            }
        }
        val store = AncsAppIconStore(app, { _, _ -> error("Unexpected download") }, Executor { iconTasks.addLast(it) })
        val bridge = AmsMediaSessionBridge(app, engine, appIconStore = store) {}
        try {
            val source = IosAppCatalog.resolve("Spotify")
            bridge.update(AmsTrackState(title = "Song", artist = "Artist", playerName = source.displayLabel))
            assertWatchfaceNotification(checkNotNull(nowBarNotification()), source, "Song")
            assertEquals(1, iconTasks.size)
            advanceMain(15)
            assertEquals(1, iconTasks.size)
            coverTasks.removeFirst().run()
            advanceMain(0)
            assertEquals(1, iconTasks.size)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun positionAndVolumeChangesLeaveMetadataAndArtworkUntouched() {
        val bridge = testBridge()
        val track = AmsTrackState(title = "Song", artist = "Artist", durationMs = 50_000)
        try {
            bridge.update(track)
            val recording = recordingOf(bridge)
            val artwork = albumArtworkOf(bridge)
            bridge.update(track.copy(elapsedMs = 9_000, volumeFraction = 0.75f))
            assertEquals(1, recording.metadataWrites)
            assertSame(artwork, albumArtworkOf(bridge))
            assertEquals(12, recording.volume.currentVolume)
            assertEquals(9_000L, recording.state.position)
            bridge.update(track.copy(durationMs = 60_000))
            assertEquals(2, recording.metadataWrites)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun asynchronousDirectArtworkUpdatesOnlyTheMatchingTrack() {
        val bridge = testBridge()
        val bitmap = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
        val png = ByteArrayOutputStream().use { stream ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            stream.toByteArray()
        }
        try {
            bridge.update(AmsTrackState(title = "Previous"), fetchCoverArt = false)
            bridge.ingestDirectArtwork("||previous", png)
            bridge.update(AmsTrackState(title = "Current"), fetchCoverArt = false)
            advanceMain(0)
            val recording = recordingOf(bridge)
            assertEquals(2, recording.metadataWrites)
            assertTrue(albumArtworkOf(bridge).getPixel(0, 0) != Color.MAGENTA)
            val (fallbackStart, fallbackEnd) = assertNowBarPalette(checkNotNull(nowBarNotification()))

            bridge.ingestDirectArtwork("||current", png)
            advanceMain(0)
            assertEquals(3, recording.metadataWrites)
            assertEquals(Color.MAGENTA, albumArtworkOf(bridge).getPixel(0, 0))
            assertEquals(Color.MAGENTA, notificationArtwork().getPixel(0, 0))
            val (start, end) = assertNowBarPalette(checkNotNull(nowBarNotification()))
            assertTrue(start != fallbackStart)
            assertTrue(end != fallbackEnd)
            assertTrue(Color.red(start) > Color.green(start) && Color.blue(start) > Color.green(start))
            val nowBarData = checkNotNull(nowBarNotification()?.extras?.getBundle("customDisplayBundle")?.getBundle("nowBarData"))
            val cardIcon = checkNotNull(nowBarData.getParcelable("cardIconLeft", Icon::class.java))
            assertEquals(Icon.TYPE_BITMAP, cardIcon.type)
            val cardBitmap = (cardIcon.loadDrawable(app) as BitmapDrawable).bitmap
            assertEquals(96, cardBitmap.width)
            assertEquals(96, cardBitmap.height)
            assertEquals(Bitmap.Config.ARGB_8888, cardBitmap.config)
            assertEquals(Color.MAGENTA, cardBitmap.getPixel(48, 48))
            assertEquals(0, Color.alpha(cardBitmap.getPixel(0, 0)))
        } finally {
            bridge.release()
        }
    }

    @Test
    fun startsArtworkLookupAfter15MillisecondsForTheCurrentTrack() {
        val tasks = mutableListOf<Runnable>()
        val engine = CoverArtEngine(app, Executor { tasks.add(it) }) { error("Unexpected network request") }
        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(AmsTrackState(title = "First song"))
            advanceMain(5)
            bridge.update(AmsTrackState(title = "Next song"))
            advanceMain(14)
            assertTrue(tasks.isEmpty())
            advanceMain(1)
            assertEquals(1, tasks.size)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wakeRetriesCurrentArtworkOnceAndPublishesTheResult() {
        val track = AmsTrackState(title = "Wake recovery", artist = "Test artist", album = "Wake album")
        val tasks = ArrayDeque<Runnable>()
        val png = coverPng(Color.MAGENTA)
        var offline = true
        val engine = CoverArtEngine(app, Executor(tasks::addLast)) { url ->
            if (offline) throw IOException("Connection unavailable")
            artworkResponse(url) {
                when (url.host) {
                    "itunes.apple.com" -> """{"results":[{"trackName":"${track.title}",
                        "artistName":"${track.artist}","collectionName":"${track.album}",
                        "artworkUrl100":"https://example.com/100x100.jpg"}]}""".encodeToByteArray()
                    "example.com" -> png
                    else -> error("Unexpected request $url")
                }
            }
        }
        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(track)
            advanceMain(15)
            tasks.removeFirst().run()
            advanceMain(0)
            assertTrue(engine.hadTransientFailure(CoverArtEngine.keyFor(track.artist, track.album, track.title)))
            val fallback = albumArtworkOf(bridge)
            offline = false

            bridge.onScreenAwake()
            bridge.onScreenAwake()
            advanceMain(15)
            assertEquals(1, tasks.size)
            bridge.onScreenAwake()
            tasks.removeFirst().run()
            advanceMain(0)

            assertNotSame(fallback, albumArtworkOf(bridge))
            assertEquals(Color.MAGENTA, albumArtworkOf(bridge).getPixel(0, 0))
            advanceMain(15_100)
            assertTrue(tasks.isEmpty())
        } finally {
            bridge.release()
        }
    }

    @Test
    fun replacingTheTrackCancelsItsQueuedWakeRetryAndDelayedRetry() {
        val track = AmsTrackState(title = "Cancelled wake recovery", artist = "Test artist")
        val tasks = ArrayDeque<Runnable>()
        var networkRequests = 0
        val engine = CoverArtEngine(app, Executor(tasks::addLast)) {
            networkRequests++
            throw IOException("Connection unavailable")
        }
        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(track)
            advanceMain(15)
            tasks.removeFirst().run()
            advanceMain(0)
            val initialRequests = networkRequests
            assertTrue(initialRequests > 0)

            bridge.onScreenAwake()
            advanceMain(15)
            val cancelledRetry = tasks.removeFirst()
            val replacement = AmsTrackState(title = "Replacement track")
            bridge.update(replacement, fetchCoverArt = false)
            cancelledRetry.run()
            advanceMain(15)
            tasks.removeFirst().run()
            advanceMain(15_100)

            assertEquals(initialRequests, networkRequests)
            assertEquals(replacement.title, recordingOf(bridge).recordedMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertTrue(tasks.isEmpty())
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keepsArtworkDownloadRunningThroughAlbumAndTruncatedTitleUpdates() {
        val truncated = AmsTrackState(title = "Suffocation (Slowed...", artist = "Test artist", album = "Short album")
        val albumUpdated = truncated.copy(album = "Full album title")
        val expanded = albumUpdated.copy(title = "Suffocation (Slowed Remix)")
        val artworkKey = CoverArtEngine.keyFor(expanded.artist, expanded.album, expanded.title)
        val artistTitleKey = CoverArtEngine.artistTitleKeyFor(expanded.artist, expanded.title)
        val tasks = ArrayDeque<Runnable>()
        val requests = mutableListOf<String>()
        val png = coverPng(Color.MAGENTA)
        lateinit var bridge: AmsMediaSessionBridge
        val engine = CoverArtEngine(app, Executor(tasks::addLast)) { url ->
            requests.add(url.host + url.path)
            artworkResponse(url) {
                when (url.host) {
                    "itunes.apple.com" -> """{"results":[{"trackName":"${truncated.title}",
                        "artistName":"${truncated.artist}","collectionName":"${truncated.album}",
                        "artworkUrl100":"https://example.com/100x100.jpg"}]}""".encodeToByteArray()
                    "example.com" -> {
                        bridge.update(albumUpdated)
                        bridge.update(expanded)
                        png
                    }
                    else -> error("Unexpected request $url")
                }
            }
        }
        bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(truncated)
            advanceMain(15)
            assertEquals(1, tasks.size)
            tasks.removeFirst().run()
            advanceMain(15)

            assertEquals(listOf("itunes.apple.com/search", "example.com/432x432.jpg"), requests)
            assertTrue(tasks.isEmpty())
            val artwork = albumArtworkOf(bridge)
            assertEquals(Color.MAGENTA, artwork.getPixel(0, 0))
            assertEquals(expanded.title, recordingOf(bridge).recordedMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertSame(artwork, engine.cachedArtwork(artworkKey))
            assertSame(artwork, engine.cachedArtwork(artistTitleKey))
        } finally {
            bridge.release()
        }
    }

    @Test
    fun commandsAndQueueAloneDoNotReviveClosedPlayer() {
        val bridge = testBridge()
        try {
            bridge.update(AmsTrackState(title = "Song", playerName = "Spotify"), fetchCoverArt = false)
            val session = sessionOf(bridge)
            val stale = AmsTrackState(supportedCommands = setOf(0, 1, 3), queueCount = 5)
            bridge.update(stale, fetchCoverArt = false)
            advanceMain(3_001)
            bridge.update(stale, fetchCoverArt = false)
            assertFalse(session.isActive)
            assertNull(nowBarNotification())
        } finally {
            bridge.release()
        }
    }

    @Test
    fun emptyTrackClearsAfterThreeSeconds() {
        val bridge = AmsMediaSessionBridge(app) {}
        try {
            bridge.update(AmsTrackState(title = "Song"))
            val session = sessionOf(bridge)
            val recorded = Shadow.extract<RecordingMediaSession>(session)
            bridge.update(AmsTrackState())
            assertTrue(session.isActive)
            assertEquals("Song", checkNotNull(nowBarNotification()).extras.getString(Notification.EXTRA_TITLE))

            advanceMain(2_999L)
            assertTrue(session.isActive)
            assertEquals("Song", recorded.recordedMetadata?.getString(MediaMetadata.METADATA_KEY_TITLE))
            assertEquals(1, manager.activeNotifications.size)

            advanceMain(1L)
            assertFalse(session.isActive)
            assertEquals(PlaybackState.STATE_NONE, recorded.state.state)
            assertEquals(0L, recorded.state.actions)
            assertNull(recorded.recordedMetadata)
            assertTrue(manager.activeNotifications.isEmpty())
        } finally {
            bridge.release()
        }
    }

    @Test
    fun newTrackCancelsPendingClearAndKeepsSessionActive() {
        val bridge = AmsMediaSessionBridge(app) {}
        try {
            bridge.update(AmsTrackState(title = "First"))
            val session = sessionOf(bridge)
            bridge.update(AmsTrackState())
            advanceMain(1_000L)
            bridge.update(AmsTrackState(title = "Second"))
            advanceMain(3_000L)

            assertSame(session, sessionOf(bridge))
            assertTrue(session.isActive)
            assertEquals("Second", checkNotNull(nowBarNotification()).extras.getString(Notification.EXTRA_TITLE))

            bridge.clear()
            advanceMain(2_999L)
            assertTrue(session.isActive)
            assertEquals("Second", checkNotNull(nowBarNotification()).extras.getString(Notification.EXTRA_TITLE))
            advanceMain(1L)
            assertFalse(session.isActive)
            assertTrue(manager.activeNotifications.isEmpty())
        } finally {
            bridge.release()
        }
    }

    @Test
    fun routesAbsoluteAndRelativeVolumeWithClampedEndpoints() {
        val commands = mutableListOf<Int>()
        val bridge = AmsMediaSessionBridge(app) { commands.add(it) }
        val up = AmsRemoteCommandId.VOLUME_UP
        val down = AmsRemoteCommandId.VOLUME_DOWN
        try {
            bridge.update(AmsTrackState(title = "Song"))
            val volume = recordingOf(bridge).volume
            assertEquals(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, volume.volumeControl)
            assertEquals(16, volume.maxVolume)
            assertEquals(8, volume.currentVolume)

            volume.onAdjustVolume(1)
            assertEquals(9, volume.currentVolume)
            volume.onAdjustVolume(0)
            assertEquals(9, volume.currentVolume)
            volume.onAdjustVolume(-1)
            assertEquals(8, volume.currentVolume)
            assertEquals(listOf(up, down), commands)

            commands.clear()
            volume.onSetVolumeTo(10)
            assertEquals(10, volume.currentVolume)
            volume.onSetVolumeTo(9)
            assertEquals(9, volume.currentVolume)
            volume.onSetVolumeTo(9)
            assertEquals(listOf(up, up, down), commands)

            commands.clear()
            volume.onSetVolumeTo(16)
            assertEquals(15, volume.currentVolume)
            assertEquals(List(4) { up }, commands)
            volume.onSetVolumeTo(16)
            volume.onAdjustVolume(1)
            assertEquals(15, volume.currentVolume)
            assertEquals(List(6) { up }, commands)

            commands.clear()
            volume.onSetVolumeTo(0)
            assertEquals(1, volume.currentVolume)
            assertEquals(List(4) { down }, commands)
            volume.onSetVolumeTo(0)
            volume.onAdjustVolume(-1)
            assertEquals(1, volume.currentVolume)
            assertEquals(List(6) { down }, commands)
        } finally {
            bridge.release()
        }
    }

    @Test
    fun releaseClearsImmediatelyAndNextSessionGetsFreshVolumeProvider() {
        val bridge = AmsMediaSessionBridge(app) {}
        val track = AmsTrackState(title = "Song")
        try {
            bridge.update(track)
            val firstSession = sessionOf(bridge)
            val firstProvider = recordingOf(bridge).volume
            firstProvider.onAdjustVolume(1)
            assertEquals(1, manager.activeNotifications.size)
            bridge.clear()

            bridge.release()
            assertFalse(firstSession.isActive)
            assertTrue(manager.activeNotifications.isEmpty())
            assertNull(ReflectionHelpers.getField<MediaSession?>(bridge, "mediaSession"))

            bridge.update(track)
            val secondSession = sessionOf(bridge)
            val secondProvider = recordingOf(bridge).volume

            assertNotSame(firstSession, secondSession)
            assertNotSame(firstProvider, secondProvider)
            assertEquals(8, secondProvider.currentVolume)
            advanceMain(3_000L)
            assertTrue(secondSession.isActive)
            assertEquals(1, manager.activeNotifications.size)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun publishesDiskArtworkImmediatelyWithoutSchedulingALookup() {
        val track = AmsTrackState(title = "Cached song", artist = "Cached artist", album = "Original album")
        val png = ByteArrayOutputStream().use { stream ->
            val bitmap = Bitmap.createBitmap(40, 80, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.MAGENTA) }
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            stream.toByteArray()
        }
        val writer = CoverArtEngine(app, Executor { it.run() }) { error("Unexpected network request") }
        writer.ingestDirectArtwork(CoverArtEngine.keyFor(track.artist, track.album, track.title), png) { _, _ -> }
        advanceMain(0)

        val engine = CoverArtEngine(app, Executor { error("Cached artwork scheduled a lookup") }) {
            error("Unexpected network request")
        }
        val bridge = AmsMediaSessionBridge(app, engine) {}
        try {
            bridge.update(track.copy(album = ""))
            assertEquals(Color.MAGENTA, albumArtworkOf(bridge).getPixel(0, 0))
            assertEquals(Color.MAGENTA, notificationArtwork().getPixel(0, 0))
            val nowBarData = checkNotNull(nowBarNotification()?.extras?.getBundle("customDisplayBundle")?.getBundle("nowBarData"))
            val cardIcon = checkNotNull(nowBarData.getParcelable("cardIconLeft", Icon::class.java))
            assertEquals(Icon.TYPE_BITMAP, cardIcon.type)
            val cardBitmap = (cardIcon.loadDrawable(app) as BitmapDrawable).bitmap
            assertEquals(96, cardBitmap.width)
            assertEquals(96, cardBitmap.height)
            assertEquals(Color.MAGENTA, cardBitmap.getPixel(48, 48))
            assertEquals(0, Color.alpha(cardBitmap.getPixel(0, 0)))
            advanceMain(100)

            bridge.update(track)
            assertEquals(Color.MAGENTA, albumArtworkOf(bridge).getPixel(0, 0))
            advanceMain(100)
        } finally {
            bridge.release()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun retainsFallbackDuringSameTitleMetadataUpdates() {
        val bridge = testBridge()
        val track = AmsTrackState(title = "Song", artist = "Artist", album = "First album")
        try {
            bridge.update(track)
            val original = albumArtworkOf(bridge)
            assertEquals(432, original.width)
            assertEquals(432, original.height)
            assertEquals(Bitmap.Config.ARGB_8888, original.config)
            assertTrue(original.getPixel(0, 0) != original.getPixel(431, 431))
            assertTrue(original.getPixel(190, 213) != original.getPixel(216, 213))
            assertSame(original, recordingOf(bridge).recordedMetadata?.getBitmap(MediaMetadata.METADATA_KEY_ART))
            val firstNotifArt = notificationArtwork()
            assertTrue(firstNotifArt.width > 0 && firstNotifArt.height > 0)
            val originalNotification = checkNotNull(nowBarNotification())
            advanceMain(1)

            bridge.update(track.copy(artist = "New artist"))
            assertSame(original, albumArtworkOf(bridge))
            assertEquals("New artist", recordingOf(bridge).recordedMetadata?.getString(MediaMetadata.METADATA_KEY_ARTIST))
            assertEquals("Artist", nowBarNotification()?.extras?.getCharSequence(Notification.EXTRA_TEXT))
            assertEquals(originalNotification.`when`, nowBarNotification()?.`when`)
            bridge.update(track.copy(artist = "New artist", album = "Second album"))
            assertSame(original, albumArtworkOf(bridge))
            assertTrue(firstNotifArt.sameAs(notificationArtwork()))

            bridge.update(track.copy(elapsedMs = 1_000L))
            assertSame(original, albumArtworkOf(bridge))
            assertTrue(firstNotifArt.sameAs(notificationArtwork()))

            bridge.update(track.copy(elapsedMs = 2_000L))
            assertSame(original, albumArtworkOf(bridge))
            assertTrue(firstNotifArt.sameAs(notificationArtwork()))

            bridge.update(track.copy(title = "New song"))
            assertFalse(original.sameAs(albumArtworkOf(bridge)))
            assertFalse(firstNotifArt.sameAs(notificationArtwork()))

            repeat(8) { bridge.update(track.copy(title = "Song $it")) }
            bridge.update(track)
            val regenerated = albumArtworkOf(bridge)
            assertNotSame(original, regenerated)
            assertFalse(original.isRecycled)
            assertTrue(original.sameAs(regenerated))

            bridge.release()
            bridge.update(track)
            assertNotSame(regenerated, albumArtworkOf(bridge))
            assertTrue(regenerated.sameAs(albumArtworkOf(bridge)))
        } finally {
            bridge.release()
        }
    }

    @Test
    @Config(sdk = [30])
    fun wearOs3PublishesStandardMediaSessionNotification() {
        ShadowBuild.setManufacturer("Mobvoi")
        val bridge = testBridge()
        try {
            bridge.update(AmsTrackState(title = "Song", playbackState = AmsPlaybackState.PLAYING), fetchCoverArt = false)
            val notification = checkNotNull(nowBarNotification())
            @Suppress("DEPRECATION")
            val token = notification.extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
            assertEquals(sessionOf(bridge).sessionToken, token)
            assertNull(notification.extras.getBundle("customDisplayBundle"))
        } finally {
            bridge.release()
        }
    }

    @Test
    fun routesNowBarToBuiltInPlayerOnOneUi9AndOnNonSamsungWatches() {
        val ultra2Bridge = AmsMediaSessionBridge(
            app,
            CoverArtEngine(app, Executor { it.run() }) { error("No artwork network in tests") },
            buildMediaControlsIntent = {
                MediaControlsRouter.buildLaunchIntent(app, "samsung", oneUiVersion = 90000, hasSamsungMediaController = true)
            }
        ) {}
        try {
            ultra2Bridge.update(AmsTrackState(title = "Song", artist = "Artist"), fetchCoverArt = false)
            val launch = shadowOf(checkNotNull(nowBarNotification()?.contentIntent)).savedIntent
            assertEquals(LoxisMediaPlayerActivity::class.java.name, launch.component?.className)
        } finally {
            ultra2Bridge.release()
        }

        val pixelBridge = AmsMediaSessionBridge(
            app,
            CoverArtEngine(app, Executor { it.run() }) { error("No artwork network in tests") },
            buildMediaControlsIntent = {
                MediaControlsRouter.buildLaunchIntent(app, "Google", oneUiVersion = 80000, hasSamsungMediaController = true)
            }
        ) {}
        try {
            pixelBridge.update(AmsTrackState(title = "Song", artist = "Artist"), fetchCoverArt = false)
            val launch = shadowOf(checkNotNull(nowBarNotification()?.contentIntent)).savedIntent
            assertEquals(LoxisMediaPlayerActivity::class.java.name, launch.component?.className)
        } finally {
            pixelBridge.release()
        }
    }

    @Test
    fun publishesArtworkPaletteQueueToRegistryAndDispatchesDirectCommands() {
        val commands = mutableListOf<Int>()
        val bridge = testBridge { commands.add(it) }
        val queueItems = listOf(
            AmsClient.DebugQueueEntry(10L, "First", "Artist", "Album"),
            AmsClient.DebugQueueEntry(11L, "Second", "Artist", "Album")
        )
        val track = AmsTrackState(
            title = "First",
            artist = "Artist",
            album = "Album",
            playerName = "Spotify",
            queueIndex = 0,
            queueCount = 2,
            supportedCommands = setOf(
                AmsRemoteCommandId.TOGGLE_PLAY_PAUSE,
                AmsRemoteCommandId.NEXT_TRACK,
                AmsRemoteCommandId.PREVIOUS_TRACK,
                AmsRemoteCommandId.SKIP_FORWARD,
                AmsRemoteCommandId.SKIP_BACKWARD,
                AmsRemoteCommandId.LIKE_TRACK,
                AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE,
                AmsRemoteCommandId.ADVANCE_REPEAT_MODE
            )
        )
        try {
            bridge.update(track, queueItems = queueItems, fetchCoverArt = false)
            val state = LivePhoneBridgeRegistry.observeState.value
            assertNotNull(state.artwork)
            assertEquals("Spotify", state.branding?.displayLabel)
            assertNotNull(state.paletteStart)
            assertNotNull(state.paletteEnd)
            assertEquals(listOf(10L, 11L), state.queue.map { it.id })
            assertEquals(10L, state.activeQueueItemId)

            LivePhoneBridgeRegistry.togglePlayPause()
            LivePhoneBridgeRegistry.skipNext()
            LivePhoneBridgeRegistry.skipPrevious()
            LivePhoneBridgeRegistry.seekRelative(10)
            LivePhoneBridgeRegistry.seekRelative(-10)
            LivePhoneBridgeRegistry.toggleLike()
            LivePhoneBridgeRegistry.toggleShuffle()
            LivePhoneBridgeRegistry.toggleRepeat()
            LivePhoneBridgeRegistry.skipToQueueItem(11L)
            advanceMain(0)

            assertEquals(
                listOf(
                    AmsRemoteCommandId.TOGGLE_PLAY_PAUSE,
                    AmsRemoteCommandId.NEXT_TRACK,
                    AmsRemoteCommandId.PREVIOUS_TRACK,
                    AmsRemoteCommandId.SKIP_FORWARD,
                    AmsRemoteCommandId.SKIP_BACKWARD,
                    AmsRemoteCommandId.LIKE_TRACK,
                    AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE,
                    AmsRemoteCommandId.ADVANCE_REPEAT_MODE,
                    AmsRemoteCommandId.NEXT_TRACK
                ),
                commands
            )
            val updated = checkNotNull(LivePhoneBridgeRegistry.observeState.value.track)
            assertTrue(updated.liked)
            assertEquals(AmsShuffleMode.ONE, updated.shuffleMode)
            assertEquals(AmsRepeatMode.ONE, updated.repeatMode)
        } finally {
            bridge.release()
        }
    }

    private fun assertNowBarPalette(notification: Notification): Pair<Int, Int> {
        val data = checkNotNull(notification.extras.getBundle("customDisplayBundle")?.getBundle("nowBarData"))
        val start = data.getInt("cardColorStart", -1)
        val end = data.getInt("cardColorEnd", -1)
        assertTrue(start != -1 && end != -1 && start != end)
        assertEquals(start, data.getInt("expandViewColorStart", -1))
        assertEquals(end, data.getInt("expandViewColorEnd", -1))
        assertEquals(start, notification.color)
        return start to end
    }

    private fun assertWatchfaceNotification(notification: Notification, source: IosAppBranding, expectedTitle: String) {
        assertNull(notification.extras.getString(Notification.EXTRA_TEMPLATE))
        assertFalse(notification.extras.containsKey(Notification.EXTRA_MEDIA_SESSION))
        assertEquals(expectedTitle, notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("Artist", notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        val icon = checkNotNull(notification.smallIcon)
        assertEquals(Icon.TYPE_RESOURCE, icon.type)
        assertEquals(source.iconResId, icon.resId)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertTrue(notification.flags and Notification.FLAG_LOCAL_ONLY != 0)
        assertEquals(Notification.CATEGORY_TRANSPORT, notification.category)
        assertEquals(Notification.VISIBILITY_PUBLIC, notification.visibility)
        val customDisplay = checkNotNull(notification.extras.getBundle("customDisplayBundle"))
        assertTrue(customDisplay.getBoolean("enableNowBar"))
        val nowBarData = checkNotNull(customDisplay.getBundle("nowBarData"))
        assertEquals(1, nowBarData.getInt("type"))
        assertFalse(nowBarData.containsKey("cardIconBgLeft"))
        assertEquals(expectedTitle, nowBarData.getString("cardContents"))
        val cardTitle = nowBarData.getParcelable("cardChronometerRemoteView", RemoteViews::class.java)
        assertNotNull(cardTitle)
        assertEquals(R.layout.now_bar_card_text, cardTitle?.layoutId)
        assertEquals(expectedTitle, nowBarData.getString("expandPrimaryInfo"))
        assertEquals("Artist", nowBarData.getString("expandSecondaryInfo"))
        assertEquals(1, nowBarData.getInt("expandChronometerPosition"))
        for (key in listOf("cardIconLeft", "queIcon", "expandViewIcon")) {
            val iconPart = checkNotNull(nowBarData.getParcelable(key, Icon::class.java))
            assertEquals(Icon.TYPE_RESOURCE, iconPart.type)
            assertEquals(source.iconResId, iconPart.resId)
        }
        val launch = shadowOf(checkNotNull(notification.contentIntent)).savedIntent
        assertEquals("com.google.android.wearable.action.MEDIA_CONTROLS", launch.action)
        assertEquals("com.samsung.android.mediacontroller", launch.`package`)
    }

    private fun coverPng(color: Int): ByteArray = ByteArrayOutputStream().use { stream ->
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        stream.toByteArray()
    }

    private fun artworkResponse(url: URL, body: () -> ByteArray) = object : HttpURLConnection(url) {
        override fun getResponseCode() = HTTP_OK
        override fun getInputStream() = body().inputStream()
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
    }

    private fun testBridge(onCommand: (Int) -> Unit = {}): AmsMediaSessionBridge =
        AmsMediaSessionBridge(app, CoverArtEngine(app, Executor { it.run() }) { error("No artwork network in tests") },
            onCommand = onCommand)

    private fun sessionOf(bridge: AmsMediaSessionBridge): MediaSession =
        ReflectionHelpers.getField(bridge, "mediaSession")

    private fun recordingOf(bridge: AmsMediaSessionBridge): RecordingMediaSession = Shadow.extract(sessionOf(bridge))

    private fun albumArtworkOf(bridge: AmsMediaSessionBridge): Bitmap =
        checkNotNull(recordingOf(bridge).recordedMetadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART))

    private fun nowBarNotification(): Notification? =
        manager.activeNotifications.singleOrNull { it.tag == "NetBridgeNowBar" && it.id == 3 }?.notification

    private fun notificationArtwork(): Bitmap {
        val icon = checkNotNull(nowBarNotification()?.getLargeIcon())
        return (icon.loadDrawable(app) as BitmapDrawable).bitmap
    }

    private fun advanceMain(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    }
}

@Implements(MediaSession::class)
class RecordingMediaSession {
    @RealObject private lateinit var realSession: MediaSession

    var recordedSessionInfo: Bundle? = null
        private set
    var recordedFlags: Int = 0
        private set
    lateinit var state: PlaybackState
        private set
    var recordedMetadata: MediaMetadata? = null
        private set
    var metadataWrites = 0
        private set
    lateinit var recordedExtras: Bundle
        private set
    var recordedQueue: List<MediaSession.QueueItem>? = null
        private set
    var recordedQueueTitle: CharSequence? = null
        private set
    var recordedCallback: MediaSession.Callback? = null
        private set
    lateinit var volume: VolumeProvider
        private set

    @Implementation
    protected fun __constructor__(context: Context, tag: String, sessionInfo: Bundle?) {
        Shadow.invokeConstructor(
            MediaSession::class.java,
            realSession,
            ClassParameter.from(Context::class.java, context),
            ClassParameter.from(String::class.java, tag),
            ClassParameter.from(Bundle::class.java, sessionInfo)
        )
        recordedSessionInfo = sessionInfo
    }

    @Implementation
    protected fun setFlags(value: Int) {
        recordedFlags = value
    }

    @Implementation
    protected fun setPlaybackState(value: PlaybackState) {
        state = value
    }

    @Implementation
    protected fun setMetadata(value: MediaMetadata?) {
        recordedMetadata = value
        metadataWrites++
    }

    @Implementation
    protected fun setExtras(value: Bundle) {
        recordedExtras = value
    }

    @Implementation
    protected fun setQueue(value: List<MediaSession.QueueItem>?) {
        recordedQueue = value
    }

    @Implementation
    protected fun setQueueTitle(value: CharSequence?) {
        recordedQueueTitle = value
    }

    @Implementation
    protected fun setCallback(value: MediaSession.Callback?, handler: Handler?) {
        recordedCallback = value
    }

    @Implementation
    protected fun setPlaybackToRemote(value: VolumeProvider) {
        volume = value
    }
}
