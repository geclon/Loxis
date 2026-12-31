package com.gw7.netbridge.ams

import android.app.Notification
import com.gw7.netbridge.getStringOrFallback
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.Rating
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.RemoteViews
import com.gw7.netbridge.BleCentralKeepAliveService
import com.gw7.netbridge.LinkPowerReason
import com.gw7.netbridge.ancs.AncsAppIconStore
import com.gw7.netbridge.media.MediaControlsRouter
import com.gw7.netbridge.R
import kotlin.math.abs

internal class AmsMediaSessionBridge(
    private val context: Context,
    private val coverArt: CoverArtEngine = CoverArtEngine(context),
    private val client: AmsClient? = null,
    private val appIconStore: AncsAppIconStore? = null,
    private val buildMediaControlsIntent: () -> Intent = { MediaControlsRouter.buildLaunchIntent(context) },
    private val onCommand: (Int) -> Unit
) {
    private data class Metadata(
        val title: String,
        val artist: String,
        val album: String,
        val durationMs: Long,
        val mediaId: String
    )
    private data class PlaybackPresentation(
        val state: Int,
        val position: Long,
        val speed: Float,
        val updatedAt: Long,
        val actions: Long,
        val queueItemId: Long,
        val like: Boolean?,
        val shuffle: Boolean?,
        val repeat: Boolean?
    )
    private data class NowBarNotification(
        val source: IosAppBranding,
        val title: String,
        val subtitle: String,
        val realArtwork: Bitmap?,
        val appIcon: Bitmap?
    )
    private data class ArtworkRequest(
        val key: String,
        val artistTitleKey: String,
        val cleanArtistKey: String,
        val cleanTitleKey: String,
        val rawTitle: String,
        val allowNetwork: Boolean,
        val youtubeFirst: Boolean
    )
    private data class QueueState(val rows: List<AmsClient.DebugQueueEntry>, val activeId: Long = -1L)
    private data class NowBarPalette(val bitmap: Bitmap, val fallbackBrand: String?, val colors: Pair<Int, Int>)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private var mediaSession: MediaSession? = null
    private var volumeProvider: VolumeProvider? = null
    private var branding: IosAppBranding? = null
    private var preferCustomSlots = false
    private var debug = false
    private var localMode = false
    private var track = AmsTrackState()
    private var queue = QueueState(emptyList())
    private var debugQueueItems: List<AmsClient.DebugQueueEntry>? = null
    private val observedQueueEntries = mutableMapOf<Int, AmsClient.DebugQueueEntry>()
    private var lastConfirmedQueueIndex = -1
    private var lastConfirmedTitle = ""
    private var pendingQueueIndexUpdate = false
    private var postedNowBar: NowBarNotification? = null
    private var lastNowBarPalette: NowBarPalette? = null
    private var lastPlaybackPresentation: PlaybackPresentation? = null
    private var lastCustomActionIds = emptyList<String>()
    private var lastMetadata: Metadata? = null
    private enum class IconLookup { IDLE, LOADING, READY, RETRYABLE }
    private var iconLookup = IconLookup.IDLE
    private var iconTimedRetryUsed = false
    private var iconWakeRetryUsed = false
    private var pendingIconRetry: Runnable? = null
    private var lastPublishedBitmap: Bitmap? = null
    @Volatile private var artworkRequest: ArtworkRequest? = null
    @Volatile private var inFlightArtworkRequest: ArtworkRequest? = null
    private var artwork: Bitmap? = null
    private var artworkIsReal = false
    private var artworkTimedRetryUsed = false
    private var artworkWakeRetryUsed = false
    private var pendingArtworkRetry: Runnable? = null
    private val pendingClear = Runnable { clearOnMain() }
    private val fallbackCache = object : LinkedHashMap<String, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 8
    }

    init {
        // An older build attached this notification to the framework session.
        runCatching { notificationManager?.cancel(SESSION_TAG, LEGACY_MEDIA_NOTIFICATION_ID) }
    }

    private val callback = object : MediaSession.Callback() {
        override fun onPlay() = play()
        override fun onPause() = pause()
        override fun onStop() = pause()
        override fun onSkipToNext() = skipNext()
        override fun onSkipToPrevious() = skipPrevious()
        override fun onFastForward() = seekRelative(10)
        override fun onRewind() = seekRelative(-10)

        override fun onSeekTo(pos: Long) {
            if (client?.seekToDebugPosition(pos) == true) return
            val elapsed = if (track.isPlaying && track.playbackInfoUpdatedAtRealtimeMs > 0) {
                val age = (SystemClock.elapsedRealtime() - track.playbackInfoUpdatedAtRealtimeMs).coerceAtLeast(0)
                (age * track.playbackRate).toLong()
            } else 0L
            seekRelative(pos.compareTo(track.elapsedMs + elapsed) * 10)
        }

        override fun onSkipToQueueItem(id: Long) = skipToQueueItem(id)

        override fun onSetRating(rating: Rating) {
            if (rating.ratingStyle == Rating.RATING_HEART && rating.isRated && rating.hasHeart() != track.liked) {
                onCustomAction(ACTION_LIKE, null)
            }
        }

        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                ACTION_LIKE -> toggleLike()
                ACTION_SHUFFLE -> toggleShuffle()
                ACTION_REPEAT -> toggleRepeat()
            }
        }
    }

    fun update(
        trackState: AmsTrackState,
        preferCustomSlots: Boolean = false,
        queueItems: List<AmsClient.DebugQueueEntry>? = null,
        fetchCoverArt: Boolean = true,
        isDebug: Boolean = false,
        localMode: Boolean = false
    ) = runOnMain {
        // Remote command capabilities and queue count may outlive the player.
        val hasMedia = trackState.hasTrack || trackState.isPlaying || !queueItems.isNullOrEmpty()
        if (!hasMedia || (track.hasTrack && !trackState.hasTrack)) {
            scheduleClearOnMain()
            return@runOnMain
        }

        mainHandler.removeCallbacks(pendingClear)
        if (!isDebug && !localMode && (
                track.title != trackState.title || track.artist != trackState.artist ||
                    track.album != trackState.album || track.playerName != trackState.playerName
                )
        ) {
            BleCentralKeepAliveService.notifyActivity(LinkPowerReason.AMS_MEDIA)
        }
        track = trackState
        debug = isDebug
        debugQueueItems = queueItems
        val previousTitle = lastMetadata?.title
        val newBranding = IosAppCatalog.resolve(track.playerName)
        if (newBranding.packageName != branding?.packageName) resetObservedQueue()
        val initialVolume = track.volumeFraction?.let { volumeFractionToStep(it) } ?: volumeProvider?.currentVolume ?: 8
        if (newBranding.packageName != branding?.packageName || this.preferCustomSlots != preferCustomSlots ||
            this.localMode != localMode
        ) {
            releaseSession(keepNotification = track.hasTrack)
        }
        this.preferCustomSlots = preferCustomSlots
        this.localMode = localMode
        val session = mediaSession ?: createSession(newBranding, initialVolume)
        if (branding != newBranding) {
            resetAppIconLookup()
            session.setExtras(buildExtras(newBranding))
            branding = newBranding
        }
        volumeProvider?.let { if (it.currentVolume != initialVolume) it.setCurrentVolume(initialVolume) }

        if (queueItems == null && track.title.isNotBlank() && track.queueIndex >= 0) {
            val index = track.queueIndex
            // AMS can send the next title before it reports the new queue index.
            pendingQueueIndexUpdate = index == lastConfirmedQueueIndex &&
                !isSameOrExpandedTitle(lastConfirmedTitle, track.title)
            if (!pendingQueueIndexUpdate) {
                lastConfirmedQueueIndex = index
                lastConfirmedTitle = track.title
                observedQueueEntries[index] =
                    AmsClient.DebugQueueEntry(index.toLong(), track.title, track.artist, track.album)
            }
        }
        val queueChanged = publishQueue(session)
        var loadedFromCache = false

        val request = ArtworkRequest(
            CoverArtEngine.keyFor(track.artist, track.album, track.title),
            CoverArtEngine.artistTitleKeyFor(track.artist, track.title),
            CoverArtEngine.catalogArtistKey(track.artist),
            CoverArtEngine.catalogTitleKey(track.title),
            track.title,
            fetchCoverArt,
            newBranding.packageName == "com.google.android.youtube"
        )
        if (artworkRequest != request) {
            resetArtworkRetries()
            val cached = coverArt.cachedArtwork(track.artist, track.album, track.title)
            val inFlight = inFlightArtworkRequest
            artworkRequest = request
            if (cached != null) {
                inFlight?.let { coverArt.cancelLookup(it.key) }
                inFlightArtworkRequest = null
                artwork = cached
                artworkIsReal = true
                loadedFromCache = true
            } else if (inFlight == null || !isSameOrExpandedTrack(inFlight, request)) {
                inFlight?.let { coverArt.cancelLookup(it.key) }
                inFlightArtworkRequest = null
                if (track.title != previousTitle || artwork == null) {
                    artwork = fallbackCache.getOrPut(request.key) { coverArt.createFallbackArtwork(request.key) }
                    artworkIsReal = false
                }
                scheduleArtworkLookup(request, track)
            }
        }

        publishPlaybackState(session)
        // Publish metadata and notification before session activation so controllers read complete state immediately.
        publishMetadataAndNotification(session)
        if (!session.isActive) session.isActive = true
        publishLiveState(initialVolume)
        if (fetchCoverArt && artworkIsReal && (queueChanged || loadedFromCache)) prefetchNextArtwork()
    }

    private fun isSameOrExpandedTitle(previous: String, current: String): Boolean =
        previous.isBlank() || current.isBlank() ||
            CoverArtEngine.catalogTitleKey(previous) == CoverArtEngine.catalogTitleKey(current) ||
            current.startsWith(previous, ignoreCase = true) || previous.startsWith(current, ignoreCase = true)

    private fun isSameOrExpandedTrack(active: ArtworkRequest, next: ArtworkRequest): Boolean {
        if (active.allowNetwork != next.allowNetwork ||
            active.youtubeFirst != next.youtubeFirst || active.cleanArtistKey != next.cleanArtistKey ||
            next.cleanTitleKey.isEmpty()
        ) return false
        val rawPrefix = active.rawTitle.removeSuffix("...").removeSuffix("…")
        return active.cleanTitleKey == next.cleanTitleKey ||
            (active.cleanTitleKey.length >= 10 && next.cleanTitleKey.startsWith(active.cleanTitleKey)) ||
            (rawPrefix.length >= 12 && next.rawTitle.startsWith(rawPrefix, ignoreCase = true))
    }

    private fun scheduleArtworkLookup(request: ArtworkRequest, trackState: AmsTrackState, retry: Boolean = false) {
        // AMS delivers the artist, album and title in separate notifications.
        mainHandler.postDelayed({
            if (artworkRequest !== request || (artworkIsReal && retry) || inFlightArtworkRequest === request) {
                return@postDelayed
            }
            inFlightArtworkRequest = request
            val isCancelled = {
                val current = artworkRequest
                inFlightArtworkRequest !== request || current == null ||
                    (current !== request && !isSameOrExpandedTrack(request, current))
            }
            coverArt.fetchCoverArtAsync(
                trackState.artist,
                trackState.album,
                trackState.title,
                request.allowNetwork,
                isCancelled = isCancelled,
                onUnavailable = {
                    if (!isCancelled()) {
                        inFlightArtworkRequest = null
                        val current = artworkRequest
                        if (current != null && current.rawTitle != request.rawTitle) {
                            scheduleArtworkLookup(current, track)
                        } else if (current != null && current.allowNetwork && !artworkTimedRetryUsed &&
                            coverArt.hadTransientFailure(request.key)
                        ) {
                            artworkTimedRetryUsed = true
                            val task = Runnable {
                                pendingArtworkRetry = null
                                scheduleArtworkLookup(current, track, retry = true)
                            }
                            pendingArtworkRetry = task
                            mainHandler.postDelayed(task, ARTWORK_RETRY_DELAY_MS)
                        }
                    }
                },
                youtubeFirst = request.youtubeFirst,
                retryTransientFailure = retry
            ) { resultKey, bitmap ->
                val current = artworkRequest ?: return@fetchCoverArtAsync
                if (isCancelled()) return@fetchCoverArtAsync
                inFlightArtworkRequest = null
                val activeSession = mediaSession?.takeIf { it.isActive } ?: return@fetchCoverArtAsync
                if (current.key != resultKey) {
                    coverArt.cacheResolvedArtwork(current.key, current.artistTitleKey, bitmap)
                }
                artwork = bitmap
                artworkIsReal = true
                publishMetadataAndNotification(activeSession)
                publishLiveState()
                if (current.allowNetwork) prefetchNextArtwork()
            }
        }, ARTWORK_LOOKUP_DELAY_MS)
    }

    fun clear() = runOnMain { scheduleClearOnMain() }

    fun onScreenAwake() = runOnMain {
        val session = mediaSession ?: return@runOnMain
        if (!session.isActive) return@runOnMain
        artworkRequest?.let { request ->
            if (!artworkIsReal && request.allowNetwork && inFlightArtworkRequest == null &&
                !artworkWakeRetryUsed && coverArt.hadTransientFailure(request.key)
            ) {
                artworkWakeRetryUsed = true
                scheduleArtworkLookup(request, track, retry = true)
            }
        }
        branding?.let { source ->
            if (iconLookup == IconLookup.RETRYABLE && !iconWakeRetryUsed) {
                iconWakeRetryUsed = true
                updateSessionAppIcon(session, source, retry = true)
            }
        }
        refreshNowBar()
    }

    fun refreshNowBar() = runOnMain {
        val source = branding ?: return@runOnMain
        val bitmap = lastPublishedBitmap ?: return@runOnMain
        val manager = notificationManager ?: return@runOnMain
        if (!manager.areNotificationsEnabled()) return@runOnMain
        if (manager.activeNotifications.none { it.tag == NOW_BAR_TAG && it.id == NOW_BAR_NOTIFICATION_ID }) {
            postedNowBar = null
        }
        postNowBar(source, bitmap, artworkIsReal)
    }

    fun ingestDirectArtwork(key: String, bytes: ByteArray) {
        coverArt.ingestDirectArtwork(key, bytes) { resultKey, bitmap ->
            val session = mediaSession ?: return@ingestDirectArtwork
            if (artworkRequest?.key == resultKey && session.isActive) {
                artwork = bitmap
                artworkIsReal = true
                publishMetadataAndNotification(session)
                publishLiveState()
            }
        }
    }

    fun release() = runOnMain {
        mainHandler.removeCallbacks(pendingClear)
        LivePhoneBridgeRegistry.clear(this)
        releaseSession()
        artworkRequest = null
        resetArtworkRetries()
        inFlightArtworkRequest?.let { coverArt.cancelLookup(it.key) }
        inFlightArtworkRequest = null
        artwork = null
        artworkIsReal = false
        debugQueueItems = null
        resetObservedQueue()
        lastNowBarPalette = null
        fallbackCache.clear()
    }

    private fun releaseSession(keepNotification: Boolean = false) {
        if (!keepNotification) cancelNowBar()
        mediaSession?.let {
            it.isActive = false
            it.setCallback(null)
            it.release()
        }
        mediaSession = null
        volumeProvider = null
        branding = null
        resetAppIconLookup()
        lastPlaybackPresentation = null
        lastMetadata = null
        lastPublishedBitmap = null
        queue = QueueState(emptyList())
    }

    @Suppress("DEPRECATION")
    private fun createSession(source: IosAppBranding, currentVol: Int): MediaSession {
        val info = Bundle().apply { putString(BRIDGED_PACKAGE, source.packageName) }
        return MediaSession(context.applicationContext, SESSION_TAG, info).also { session ->
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            session.setCallback(callback, mainHandler)
            session.setRatingType(Rating.RATING_HEART)
            if (localMode) {
                session.setPlaybackToLocal(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            } else {
                val provider = object : VolumeProvider(VolumeProvider.VOLUME_CONTROL_ABSOLUTE, MAX_VOLUME, currentVol) {
                    override fun onAdjustVolume(direction: Int) = adjustFromProvider(this, direction)
                    override fun onSetVolumeTo(volume: Int) = setFromProvider(this, volume)
                }
                volumeProvider = provider
                session.setPlaybackToRemote(provider)
            }
            mediaSession = session
        }
    }

    private fun buildExtras(
        source: IosAppBranding,
        icon: Uri = IosAppCatalog.resourceUri(context, source.iconResId)
    ): Bundle {
        return Bundle().apply {
            putString(BRIDGED_PACKAGE, source.packageName)
            putString("BRIDGED_SESSION_APP_LABEL", source.displayLabel)
            putParcelable("BRIDGED_SESSION_APP_ICON", icon)
            putParcelable("APP_ICON_URI", icon)
            putParcelable("BRIDGED_SESSION_MEDIA_NOTIFICATION_ICON", icon)
            putBoolean(SHOW_ON_WEAR, true)
            if (preferCustomSlots) {
                putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_PREVIOUS", false)
                putBoolean("android.support.wearable.media.extra.RESERVE_SLOT_SKIP_TO_NEXT", false)
            }
        }
    }

    private fun publishMetadataAndNotification(session: MediaSession) {
        val bitmap = artwork ?: run {
            if (!track.hasTrack) return
            val key = CoverArtEngine.keyFor(track.artist, track.album, track.title)
            artworkIsReal = false
            fallbackCache.getOrPut(key) { coverArt.createFallbackArtwork(key) }.also { artwork = it }
        }
        val metadata = Metadata(
            track.title, track.artist, track.album, track.durationMs,
            listOf(track.artist, track.album, track.title, queue.activeId).joinToString("|")
        )
        val sameArtwork = bitmap === lastPublishedBitmap || lastPublishedBitmap?.sameAs(bitmap) == true
        val publishedArtwork = if (sameArtwork) checkNotNull(lastPublishedBitmap) else bitmap
        if (metadata != lastMetadata || !sameArtwork) {
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, metadata.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, metadata.artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, metadata.album)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, metadata.title.ifBlank { "iPhone media" })
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, metadata.artist.ifBlank { metadata.album })
                    .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, metadata.mediaId)
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, metadata.durationMs)
                    .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, publishedArtwork)
                    .putBitmap(MediaMetadata.METADATA_KEY_ART, publishedArtwork)
                    .build()
            )
            lastMetadata = metadata
            lastPublishedBitmap = publishedArtwork
            branding?.let { updateSessionAppIcon(session, it) }
        }
        branding?.let { postNowBar(it, publishedArtwork, artworkIsReal) }
    }

    private fun updateSessionAppIcon(session: MediaSession, source: IosAppBranding, retry: Boolean = false) {
        val store = appIconStore ?: return
        if (source.iosBundleId.isBlank()) return
        if (retry && iconLookup != IconLookup.RETRYABLE) return
        if (!retry && iconLookup != IconLookup.IDLE) return
        iconLookup = IconLookup.LOADING
        store.fetchIconAsync(source.iosBundleId, retryTransientFailure = retry) { bitmap, transientFailure ->
            if (mediaSession !== session || branding != source) {
                return@fetchIconAsync
            }
            iconLookup = when {
                bitmap != null -> IconLookup.READY
                transientFailure -> IconLookup.RETRYABLE
                else -> IconLookup.IDLE
            }
            if (transientFailure && !iconTimedRetryUsed) {
                iconTimedRetryUsed = true
                val task = Runnable {
                    pendingIconRetry = null
                    updateSessionAppIcon(session, source, retry = true)
                }
                pendingIconRetry = task
                mainHandler.postDelayed(task, ARTWORK_RETRY_DELAY_MS)
            }
            if (bitmap == null) return@fetchIconAsync
            store.cachedIconUri(source.iosBundleId)?.let { uri ->
                if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
                    runCatching {
                        context.grantUriPermission(MEDIA_CONTROLLER_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }.onFailure { Log.w(TAG, "Could not grant Samsung MediaController access to the app icon", it) }
                    session.setExtras(buildExtras(source, uri))
                }
            }
            refreshNowBar()
            publishLiveState()
        }
    }

    private fun resetAppIconLookup() {
        iconLookup = IconLookup.IDLE
        iconTimedRetryUsed = false
        iconWakeRetryUsed = false
        pendingIconRetry?.let(mainHandler::removeCallbacks)
        pendingIconRetry = null
    }

    private fun resetArtworkRetries() {
        artworkTimedRetryUsed = false
        artworkWakeRetryUsed = false
        pendingArtworkRetry?.let(mainHandler::removeCallbacks)
        pendingArtworkRetry = null
    }

    private fun buildQueue(items: List<AmsClient.DebugQueueEntry>?): QueueState {
        val count = items?.size ?: track.queueCount
        val activeIndex = track.queueIndex.takeIf { it in 0 until count } ?: -1
        val activeId = if (items != null) items.getOrNull(activeIndex)?.id ?: -1L else activeIndex.toLong()
        // Keep the active row visible and bound the size of the framework transaction.
        val start = (activeIndex.coerceAtLeast(0) - MAX_QUEUE_ROWS / 2)
            .coerceIn(0, (count - MAX_QUEUE_ROWS).coerceAtLeast(0))
        val end = minOf(start.toLong() + MAX_QUEUE_ROWS, count.toLong()).toInt()
        if (items != null) return QueueState(items.subList(start, end), activeId)

        val rows = (start until end).map { index ->
            val id = index.toLong()
            if (index == activeIndex && track.title.isNotBlank() && !pendingQueueIndexUpdate) {
                AmsClient.DebugQueueEntry(id, track.title, track.artist, track.album)
            } else {
                observedQueueEntries[index] ?: AmsClient.DebugQueueEntry(id, "Track ${index + 1} of $count", "", "")
            }
        }
        return QueueState(rows, activeId)
    }

    private fun publishQueue(session: MediaSession): Boolean {
        val updatedQueue = buildQueue(debugQueueItems)
        if (updatedQueue == queue) return false
        if (updatedQueue.rows != queue.rows) {
            session.setQueue(updatedQueue.rows.takeIf { it.isNotEmpty() }?.map(::queueItem))
            session.setQueueTitle("Up Next".takeIf { updatedQueue.rows.isNotEmpty() })
        }
        queue = updatedQueue
        return true
    }

    private fun prefetchNextArtwork() {
        val items = debugQueueItems
        val count = items?.size ?: track.queueCount
        if (pendingQueueIndexUpdate && items == null) return
        if (track.queueIndex !in 0 until (count - 1)) return
        val nextIndex = track.queueIndex + 1
        val nextRow = (items?.get(nextIndex) ?: observedQueueEntries[nextIndex]) ?: return
        if (nextRow.subtitle.isNotBlank() && nextRow.title.isNotBlank()) {
            coverArt.prefetchNextArtworkAsync(
                nextRow.subtitle, nextRow.album, nextRow.title,
                youtubeFirst = branding?.packageName == "com.google.android.youtube"
            )
        }
    }

    private fun queueItem(entry: AmsClient.DebugQueueEntry): MediaSession.QueueItem =
        MediaSession.QueueItem(
            MediaDescription.Builder()
                .setMediaId(entry.id.toString())
                .setTitle(entry.title.take(256))
                .setSubtitle(entry.subtitle.take(256))
                .setDescription(entry.album.take(256))
                .build(),
            entry.id
        )

    private fun publishPlaybackState(session: MediaSession) {
        val state = when (track.playbackState) {
            AmsPlaybackState.PLAYING -> PlaybackState.STATE_PLAYING
            AmsPlaybackState.PAUSED -> PlaybackState.STATE_PAUSED
            AmsPlaybackState.REWINDING -> PlaybackState.STATE_REWINDING
            AmsPlaybackState.FAST_FORWARDING -> PlaybackState.STATE_FAST_FORWARDING
        }
        val speed = when {
            track.playbackState == AmsPlaybackState.PAUSED -> 0f
            track.playbackRate != 0f -> track.playbackRate
            track.isPlaying -> 1f
            else -> 0f
        }
        val presentation = PlaybackPresentation(
            state = state,
            position = track.elapsedMs,
            speed = speed,
            updatedAt = track.playbackInfoUpdatedAtRealtimeMs,
            actions = supportedActions(),
            queueItemId = queue.activeId,
            like = track.liked.takeIf { canToggleLike() },
            shuffle = (track.shuffleMode != AmsShuffleMode.OFF).takeIf { supports(AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE) },
            repeat = (track.repeatMode != AmsRepeatMode.OFF).takeIf {
                supports(AmsRemoteCommandId.ADVANCE_REPEAT_MODE)
            }
        )
        // Metadata and volume callbacks can arrive without changing what playback controllers need.
        if (presentation == lastPlaybackPresentation) return

        val builder = PlaybackState.Builder()
            .setState(presentation.state, presentation.position, presentation.speed,
                presentation.updatedAt.takeIf { it > 0L } ?: SystemClock.elapsedRealtime())
            .setActions(presentation.actions)
            .setActiveQueueItemId(presentation.queueItemId)
        presentation.like?.let { enabled ->
            customAction(
                builder,
                ACTION_LIKE,
                enabled,
                context.getStringOrFallback(R.string.ams_action_like, "Like"),
                context.getStringOrFallback(R.string.ams_action_dislike, "Dislike"),
                R.drawable.ic_action_like_off,
                R.drawable.ic_action_like_on
            )
        }
        presentation.shuffle?.let { enabled ->
            customAction(
                builder,
                ACTION_SHUFFLE,
                enabled,
                context.getStringOrFallback(R.string.ams_action_shuffle, "Shuffle"),
                context.getStringOrFallback(R.string.ams_action_shuffle_on, "Shuffle on"),
                R.drawable.ic_action_shuffle_off,
                R.drawable.ic_action_shuffle_on
            )
        }
        presentation.repeat?.let { enabled ->
            customAction(
                builder,
                ACTION_REPEAT,
                enabled,
                context.getStringOrFallback(R.string.ams_action_repeat, "Repeat"),
                context.getStringOrFallback(R.string.ams_action_repeat_on, "Repeat on"),
                R.drawable.ic_action_repeat_off,
                R.drawable.ic_action_repeat_on
            )
        }
        val playbackState = builder.build()
        session.setPlaybackState(playbackState)
        logCustomActions(playbackState.customActions.map { it.action })
        lastPlaybackPresentation = presentation
    }

    private fun logCustomActions(actionIds: List<String>) {
        if (actionIds == lastCustomActionIds) return
        Log.i(TAG, "customActions=$actionIds")
        lastCustomActionIds = actionIds
    }

    private fun customAction(builder: PlaybackState.Builder, action: String, enabled: Boolean,
                             offLabel: String, onLabel: String, offIcon: Int, onIcon: Int) {
        val icon = if (enabled) onIcon else offIcon
        val extras = Bundle().apply {
            putParcelable("COMMAND_ICON_URI", IosAppCatalog.resourceUri(context, icon))
            putBoolean(SHOW_ON_WEAR, true)
        }
        builder.addCustomAction(PlaybackState.CustomAction.Builder(action, if (enabled) onLabel else offLabel, icon)
            .setExtras(extras).build())
    }

    private fun supportedActions(): Long {
        var actions = 0L
        val unknown = track.supportedCommands.isEmpty()
        val toggle = supports(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE)
        val canPlay = unknown || toggle || supports(AmsRemoteCommandId.PLAY)
        val canPause = unknown || toggle || supports(AmsRemoteCommandId.PAUSE)
        if (canPlay) actions = actions or PlaybackState.ACTION_PLAY
        if (canPause) actions = actions or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_STOP
        if (canPlay && canPause) actions = actions or PlaybackState.ACTION_PLAY_PAUSE
        if (!preferCustomSlots && (unknown || supports(AmsRemoteCommandId.NEXT_TRACK))) {
            actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        }
        if (!preferCustomSlots && (unknown || supports(AmsRemoteCommandId.PREVIOUS_TRACK))) {
            actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        }
        val forward = supports(AmsRemoteCommandId.SKIP_FORWARD)
        val backward = supports(AmsRemoteCommandId.SKIP_BACKWARD)
        if (forward) actions = actions or PlaybackState.ACTION_FAST_FORWARD
        if (backward) actions = actions or PlaybackState.ACTION_REWIND
        if (debug || forward || backward) actions = actions or PlaybackState.ACTION_SEEK_TO
        if (queue.rows.isNotEmpty()) actions = actions or PlaybackState.ACTION_SKIP_TO_QUEUE_ITEM
        if (canToggleLike()) actions = actions or PlaybackState.ACTION_SET_RATING
        return actions
    }

    private fun supports(command: Int): Boolean = command in track.supportedCommands

    private fun canToggleLike(): Boolean =
        supports(AmsRemoteCommandId.LIKE_TRACK) || supports(AmsRemoteCommandId.DISLIKE_TRACK)

    internal fun play() = runOnMain { sendPlayPause(AmsRemoteCommandId.PLAY) }

    internal fun pause() = runOnMain { sendPlayPause(AmsRemoteCommandId.PAUSE) }

    internal fun togglePlayPause() = runOnMain {
        if (supports(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE)) {
            onCommand(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE)
        } else {
            sendPlayPause(if (track.isPlaying) AmsRemoteCommandId.PAUSE else AmsRemoteCommandId.PLAY)
        }
    }

    internal fun skipNext() = runOnMain { onCommand(AmsRemoteCommandId.NEXT_TRACK) }

    internal fun skipPrevious() = runOnMain { onCommand(AmsRemoteCommandId.PREVIOUS_TRACK) }

    internal fun seekRelative(deltaSeconds: Int) = runOnMain {
        if (deltaSeconds == 0) return@runOnMain
        if (client != null) {
            client.seekRelative(deltaSeconds)
        } else {
            val command = if (deltaSeconds > 0) AmsRemoteCommandId.SKIP_FORWARD else AmsRemoteCommandId.SKIP_BACKWARD
            if (supports(command)) onCommand(command)
        }
    }

    internal fun toggleLike() = runOnMain {
        if (!canToggleLike()) return@runOnMain
        if (client != null) {
            client.toggleLike()
            return@runOnMain
        }
        val command = when {
            track.liked && supports(AmsRemoteCommandId.DISLIKE_TRACK) -> AmsRemoteCommandId.DISLIKE_TRACK
            supports(AmsRemoteCommandId.LIKE_TRACK) -> AmsRemoteCommandId.LIKE_TRACK
            else -> AmsRemoteCommandId.DISLIKE_TRACK
        }
        onCommand(command)
        track = track.copy(liked = !track.liked)
        mediaSession?.takeIf { it.isActive }?.let(::publishPlaybackState)
        publishLiveState()
    }

    internal fun toggleShuffle() = runOnMain {
        if (!supports(AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE)) return@runOnMain
        if (client != null) {
            client.toggleShuffle()
            return@runOnMain
        }
        onCommand(AmsRemoteCommandId.ADVANCE_SHUFFLE_MODE)
        track = track.copy(shuffleMode = AmsShuffleMode.entries[(track.shuffleMode.ordinal + 1) % 3])
        mediaSession?.takeIf { it.isActive }?.let(::publishPlaybackState)
        publishLiveState()
    }

    internal fun toggleRepeat() = runOnMain {
        if (!supports(AmsRemoteCommandId.ADVANCE_REPEAT_MODE)) return@runOnMain
        if (client != null) {
            client.toggleRepeat()
            return@runOnMain
        }
        onCommand(AmsRemoteCommandId.ADVANCE_REPEAT_MODE)
        track = track.copy(repeatMode = AmsRepeatMode.entries[(track.repeatMode.ordinal + 1) % 3])
        mediaSession?.takeIf { it.isActive }?.let(::publishPlaybackState)
        publishLiveState()
    }

    internal fun skipToQueueItem(id: Long) = runOnMain {
        if (queue.rows.none { it.id == id }) return@runOnMain
        if (client != null) {
            client.skipToQueueItem(id)
            return@runOnMain
        }
        val from = queue.rows.indexOfFirst { it.id == queue.activeId }
        val to = queue.rows.indexOfFirst { it.id == id }
        if (from == -1 || from == to) return@runOnMain
        val command = if (to > from) AmsRemoteCommandId.NEXT_TRACK else AmsRemoteCommandId.PREVIOUS_TRACK
        repeat(abs(to - from)) { onCommand(command) }
    }

    private fun currentVolumeStep(): Int =
        volumeProvider?.currentVolume ?: track.volumeFraction?.let { volumeFractionToStep(it) } ?: 8

    private fun publishLiveState(volumeStep: Int = currentVolumeStep()) {
        val currentSource = branding
        val currentArtwork = artwork
        val palette = if (currentArtwork != null && currentSource != null) {
            extractNowBarPalette(currentArtwork, artworkIsReal, currentSource)
        } else null
        val cachedAppIcon = currentSource?.iosBundleId?.takeIf { it.isNotBlank() }?.let {
            appIconStore?.getCachedIcon(it)
        }
        LivePhoneBridgeRegistry.publish(
            owner = this,
            track = track,
            volumeStep = volumeStep,
            localMode = localMode,
            artwork = currentArtwork,
            artworkIsReal = artworkIsReal,
            appIcon = cachedAppIcon,
            branding = currentSource,
            paletteStart = palette?.first,
            paletteEnd = palette?.second,
            queue = queue.rows,
            activeQueueItemId = queue.activeId
        )
    }

    private fun sendPlayPause(command: Int) {
        onCommand(if (!supports(command) && supports(AmsRemoteCommandId.TOGGLE_PLAY_PAUSE)) {
            AmsRemoteCommandId.TOGGLE_PLAY_PAUSE
        } else command)
    }

    private fun adjustFromProvider(provider: VolumeProvider, direction: Int) = runOnMain {
        if (volumeProvider === provider) adjustVolume(direction.compareTo(0))
    }

    private fun setFromProvider(provider: VolumeProvider, target: Int) = runOnMain {
        if (volumeProvider === provider) setVolumeStep(target)
    }

    fun adjustVolume(delta: Int) = runOnMain {
        if (mediaSession?.isActive != true || delta == 0) return@runOnMain
        if (client != null) {
            client.adjustVolumeByStep(delta)
        } else {
            val provider = volumeProvider ?: return@runOnMain
            val command = if (delta > 0) AmsRemoteCommandId.VOLUME_UP else AmsRemoteCommandId.VOLUME_DOWN
            repeat(abs(delta.toLong()).coerceAtMost(4).toInt()) { onCommand(command) }
            provider.setCurrentVolume((provider.currentVolume.toLong() + delta).coerceIn(1L, 15L).toInt())
            publishLiveState(provider.currentVolume)
        }
    }

    fun setVolumeStep(step: Int) = runOnMain {
        if (mediaSession?.isActive != true) return@runOnMain
        val target = step.coerceIn(0, MAX_VOLUME)
        if (client != null) client.setTargetVolumeStep(target)
        else volumeProvider?.let { adjustVolume(target - it.currentVolume) }
    }

    fun requestVolumeRefresh() = runOnMain {
        client?.requestVolumeRefresh()
    }

    fun reportCompanionVolume(step: Int) = runOnMain {
        if (debug || mediaSession?.isActive != true) return@runOnMain
        if (client != null) client.reportCompanionVolume(step)
        else {
            volumeProvider?.setCurrentVolume(step)
            publishLiveState(step)
        }
    }

    private fun postNowBar(source: IosAppBranding, artwork: Bitmap, isRealArtwork: Boolean) {
        if (!track.hasTrack) {
            cancelNowBar()
            return
        }
        val manager = notificationManager ?: return
        if (!manager.areNotificationsEnabled()) return
        val nowBar = NowBarNotification(
            source,
            track.title.ifBlank { source.displayLabel },
            track.artist.ifBlank { track.album },
            artwork.takeIf { isRealArtwork },
            if (!isRealArtwork && source.iosBundleId.isNotBlank()) appIconStore?.getCachedIcon(source.iosBundleId) else null
        )
        val posted = postedNowBar
        if (posted != null && posted.source == nowBar.source && posted.title == nowBar.title &&
            posted.realArtwork === nowBar.realArtwork && posted.appIcon === nowBar.appIcon
        ) {
            postedNowBar = nowBar
            return
        }
        try {
            if (postedNowBar == null) createMediaChannel(manager)
            val largeIcon = Bitmap.createScaledBitmap(artwork, NOW_BAR_ICON_SIZE, NOW_BAR_ICON_SIZE, true).let {
                if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false)
            }
            val (colorStart, colorEnd) = extractNowBarPalette(artwork, isRealArtwork, source)
            // Publish the transport notification alongside the active media session.
            val builder = Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(source.iconResId)
                .setContentTitle(nowBar.title)
                .setContentText(nowBar.subtitle)
                .setContentIntent(mediaControlsIntent())
                .setLargeIcon(largeIcon)
                .setColor(colorStart)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
            if (Build.MANUFACTURER.equals("samsung", ignoreCase = true)) {
                val iconBitmap = nowBar.realArtwork ?: nowBar.appIcon
                val nowBarIcon = if (iconBitmap != null) {
                    Icon.createWithBitmap(createCircularNowBarBitmap(iconBitmap))
                } else {
                    Icon.createWithResource(context, source.iconResId)
                }
                val cardTitleView = RemoteViews(context.packageName, R.layout.now_bar_card_text).apply {
                    setTextViewText(R.id.now_bar_card_title, nowBar.title)
                }
                val nowBarData = Bundle().apply {
                    putInt("type", 1)
                    putParcelable("cardIconLeft", nowBarIcon)
                    putParcelable("queIcon", nowBarIcon)
                    putParcelable("expandViewIcon", nowBarIcon)
                    putString("cardContents", nowBar.title)
                    putParcelable("cardChronometerRemoteView", cardTitleView)
                    putString("expandPrimaryInfo", nowBar.title)
                    if (nowBar.subtitle.isNotBlank()) putString("expandSecondaryInfo", nowBar.subtitle)
                    putInt("expandChronometerPosition", 1)
                    putInt("cardColorStart", colorStart)
                    putInt("cardColorEnd", colorEnd)
                    putInt("expandViewColorStart", colorStart)
                    putInt("expandViewColorEnd", colorEnd)
                }
                builder.addExtras(Bundle().apply {
                    putBundle("customDisplayBundle", Bundle().apply {
                        putBoolean("enableNowBar", true)
                        putBundle("nowBarData", nowBarData)
                    })
                })
            } else {
                mediaSession?.let { builder.setStyle(Notification.MediaStyle().setMediaSession(it.sessionToken)) }
            }
            manager.notify(NOW_BAR_TAG, NOW_BAR_NOTIFICATION_ID, builder.build())
            postedNowBar = nowBar
        } catch (_: SecurityException) {
        }
    }

    private fun extractNowBarPalette(bitmap: Bitmap, isRealArtwork: Boolean, source: IosAppBranding): Pair<Int, Int> {
        val fallbackBrand = source.packageName.takeUnless { isRealArtwork }
        lastNowBarPalette?.let {
            if (it.bitmap === bitmap && it.fallbackBrand == fallbackBrand) return it.colors
        }

        val hsv = FloatArray(3)
        val hueBuckets = 12
        val weights = FloatArray(hueBuckets * 2)
        val hues = FloatArray(weights.size)
        val saturations = FloatArray(weights.size)
        val values = FloatArray(weights.size)
        var brightness = 0f
        var opacity = 0f
        for (row in 0 until 8) {
            for (column in 0 until 8) {
                val pixel = bitmap.getPixel((2 * column + 1) * bitmap.width / 16, (2 * row + 1) * bitmap.height / 16)
                val alpha = Color.alpha(pixel) / 255f
                if (alpha == 0f) continue
                Color.colorToHSV(pixel, hsv)
                val (hue, saturation, value) = hsv
                brightness += value * alpha
                opacity += alpha
                if (!isRealArtwork || saturation < 0.15f || value < 0.12f) continue

                // Use bright pixels only when the cover has no midtone accent.
                val bucket = (hue / 30f).toInt().coerceAtMost(hueBuckets - 1) +
                    if (value > 0.95f) hueBuckets else 0
                val weight = alpha * saturation * value
                weights[bucket] += weight
                hues[bucket] += hue * weight
                saturations[bucket] += saturation * weight
                values[bucket] += value * weight
            }
        }

        val midtone = (0 until hueBuckets).maxBy { weights[it] }
        val dominant = if (weights[midtone] > 0f) midtone else (hueBuckets until weights.size).maxBy { weights[it] }
        val weight = weights[dominant]
        val hasAccent = weight > 0f
        val hue = if (hasAccent) hues[dominant] / weight else 210f + ((fallbackBrand?.hashCode() ?: 0) and 15)
        val saturation = if (hasAccent) saturations[dominant] / weight else 0.15f
        val value = if (hasAccent) values[dominant] / weight else if (opacity > 0f) brightness / opacity else 0.32f
        val startValue = value.coerceIn(0.32f, 0.48f)
        val startSaturation = if (hasAccent) saturation.coerceIn(0.45f, 0.85f) else saturation
        val endSaturation = if (hasAccent) saturation.coerceIn(0.40f, 0.80f) else saturation
        val start = Color.HSVToColor(0xFF, floatArrayOf(hue, startSaturation, startValue))
        val end = Color.HSVToColor(0xFF, floatArrayOf((hue + 20f) % 360f, endSaturation,
            (startValue * 0.65f).coerceIn(0.18f, 0.34f)))
        val colors = start to end
        lastNowBarPalette = NowBarPalette(bitmap, fallbackBrand, colors)
        return colors
    }

    private fun createCircularNowBarBitmap(bitmap: Bitmap): Bitmap {
        val size = NOW_BAR_ICON_SIZE.toFloat()
        val radius = size / 2
        val scale = size / minOf(bitmap.width, bitmap.height)
        val width = bitmap.width * scale
        val height = bitmap.height * scale
        val left = (size - width) / 2
        val top = (size - height) / 2
        val result = Bitmap.createBitmap(NOW_BAR_ICON_SIZE, NOW_BAR_ICON_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        canvas.drawCircle(radius, radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + width, top + height), paint)
        return result
    }

    private fun mediaControlsIntent(): PendingIntent = PendingIntent.getActivity(
        context,
        NOW_BAR_NOTIFICATION_ID,
        buildMediaControlsIntent(),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun createMediaChannel(manager: NotificationManager) {
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getStringOrFallback(R.string.wear_ams, "Media"), NotificationManager.IMPORTANCE_LOW).apply {
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
        )
    }

    private fun cancelNowBar() {
        if (postedNowBar == null) return
        postedNowBar = null
        runCatching { notificationManager?.cancel(NOW_BAR_TAG, NOW_BAR_NOTIFICATION_ID) }
    }

    private fun scheduleClearOnMain() {
        if (!mainHandler.hasCallbacks(pendingClear)) mainHandler.postDelayed(pendingClear, CLEAR_DEBOUNCE_MS)
    }

    private fun resetObservedQueue() {
        observedQueueEntries.clear()
        lastConfirmedQueueIndex = -1
        lastConfirmedTitle = ""
        pendingQueueIndexUpdate = false
    }

    private fun clearOnMain() {
        track = AmsTrackState()
        cancelNowBar()
        resetAppIconLookup()
        artworkRequest = null
        resetArtworkRetries()
        inFlightArtworkRequest?.let { coverArt.cancelLookup(it.key) }
        inFlightArtworkRequest = null
        artwork = null
        artworkIsReal = false
        debugQueueItems = null
        resetObservedQueue()
        lastNowBarPalette = null
        lastPlaybackPresentation = null
        lastMetadata = null
        lastPublishedBitmap = null
        queue = QueueState(emptyList())
        LivePhoneBridgeRegistry.clear(this)
        mediaSession?.let { session ->
            session.setPlaybackState(PlaybackState.Builder()
                .setState(PlaybackState.STATE_NONE, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
                .build())
            logCustomActions(emptyList())
            session.setMetadata(null)
            session.setQueue(null)
            session.setQueueTitle(null)
            session.isActive = false
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == mainHandler.looper) block() else mainHandler.post(block)
    }

    companion object {
        private const val TAG = "AmsMediaSessionBridge"
        private const val SESSION_TAG = "NetBridgeAms"
        private const val MEDIA_CONTROLLER_PACKAGE = "com.samsung.android.mediacontroller"
        private const val NOW_BAR_TAG = "NetBridgeNowBar"
        private const val CHANNEL_ID = "phone_media_channel"
        private const val BRIDGED_PACKAGE = "BRIDGED_SESSION_PACKAGE_NAME"
        private const val SHOW_ON_WEAR = "android.support.wearable.media.extra.CUSTOM_ACTION_SHOW_ON_WEAR"
        private const val ACTION_LIKE = "ACTION_LIKE"
        private const val ACTION_SHUFFLE = "ACTION_SHUFFLE"
        private const val ACTION_REPEAT = "ACTION_REPEAT"
        private const val LEGACY_MEDIA_NOTIFICATION_ID = 1
        private const val NOW_BAR_NOTIFICATION_ID = 3
        private const val NOW_BAR_ICON_SIZE = 96
        private const val MAX_VOLUME = 16
        private const val MAX_QUEUE_ROWS = 200
        private const val ARTWORK_LOOKUP_DELAY_MS = 15L
        private const val ARTWORK_RETRY_DELAY_MS = 15_000L
        private const val CLEAR_DEBOUNCE_MS = 3_000L
    }
}
