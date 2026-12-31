package com.gw7.netbridge.ancs

import android.Manifest
import com.gw7.netbridge.getStringOrFallback
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.LocusId
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.gw7.netbridge.MainActivity
import com.gw7.netbridge.R
import com.gw7.netbridge.feature.FeatureSuite
import com.gw7.netbridge.map.ImessageReplyReceiver
import com.gw7.netbridge.map.PbapContactStore
import com.gw7.netbridge.map.RecipientHandle
import com.gw7.netbridge.map.detectDefaultCountryIso
import java.util.UUID

internal class AncsNotificationPoster(
    private val context: Context,
    private val contactPhotoResolver: (String, RecipientHandle?) -> Bitmap? = { _, _ -> null }
) {
    data class ReplyTarget(val senderTitle: String, val messageSnippet: String, val recipient: RecipientHandle?)

    private data class ThreadKey(val appId: String, val sender: String)
    private data class Bubble(val uid: Long?, val text: String, val time: Long, val senderName: String = "")

    private data class PostedNotification(
        val uid: Long,
        val notificationId: Int,
        val appId: String,
        val appName: String,
        val title: String,
        val subtitle: String = "",
        val message: String,
        val categoryId: Int,
        val channelId: String,
        val quietRevision: Boolean,
        val preExisting: Boolean,
        var dismissible: Boolean,
        var canAnswer: Boolean,
        val artwork: Bitmap?,
        val contactPhoto: Bitmap?,
        val recipient: RecipientHandle?,
        val token: String,
        val thread: ThreadKey?,
        val isGroupChat: Boolean = false,
        val delegated: Boolean,
        val failure: String?,
        val timestamp: Long,
        val key: AncsActionKey,
        val positiveLabel: String?,
        val negativeLabel: String?,
        val flags: AncsEventFlags,
        val sourceTimeKnown: Boolean
    )

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val activeUids = LinkedHashMap<Long, PostedNotification>()
    // Preserve only channel metadata while a modified notification is being reread.
    private val revisionChannels = object : LinkedHashMap<Long, Pair<String, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Pair<String, String>>?) = size > MAX_ACTIVE
    }
    private val mirrorPrefs by lazy { context.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE) }
    private val persistedMirror = LinkedHashMap<Long, Pair<Int, String>>()
    private var mirrorLoaded = false
    private val threads = object : LinkedHashMap<ThreadKey, List<Bubble>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ThreadKey, List<Bubble>>?) = size > 64
    }
    private val replyIcon by lazy { Icon.createWithBitmap(glyph(reply = true)) }
    private val smallIcon by lazy { Icon.createWithBitmap(glyph(reply = false)) }
    private val shellContext by lazy { context.createPackageContext(SHELL, 0) }
    // Only groups already posted by an older build need the upgrade lookup on each update.
    private val legacyGroups by lazy {
        manager?.activeNotifications.orEmpty().filter {
            (it.tag == TAG || it.tag == SUMMARY_TAG) && it.notification.extras
                .getBundle("customDisplayBundle")?.getString("customPanel") == null
        }.mapNotNullTo(mutableSetOf()) { it.notification.group }
    }
    private var channelsReady = false
    val activeCount: Int
        @Synchronized get() = activeUids.size

    @Synchronized
    fun postOrUpdate(
        event: AncsNotificationEvent,
        appId: String,
        appDisplayName: String,
        title: String,
        message: String,
        cachedIcon: Bitmap?,
        alertOnFirstPost: Boolean = event.shouldAlert,
        recipient: RecipientHandle? = null,
        contactPhoto: Bitmap? = null,
        subtitle: String = "",
        actionKey: AncsActionKey = AncsActionKey("", event.uid, 0, ""),
        positiveActionLabel: String = "",
        negativeActionLabel: String = "",
        eventTime: AncsEventTime? = null
    ): Boolean {
        val uid = event.uid
        val previous = activeUids[uid]
        val originalChannel = revisionChannels.remove(uid)?.takeIf { it.first == appId }?.second
        val preExisting = previous?.preExisting ?: event.eventFlags.has(AncsEventFlags.PRE_EXISTING)
        val isCall = event.categoryId == AncsCategoryId.INCOMING_CALL.id
        val isMessengerApp = !isCall && delegatedChannel(appId) != GENERAL_CHANNEL
        val isGroupChat = appId == IMESSAGE && subtitle.isNotBlank()
        val senderKey = senderThreadKey(title, appDisplayName, appId, uid)
        val thread = if (isMessengerApp) ThreadKey(appId, senderKey) else null
        val notificationId = if (thread != null) threadNotificationId(appId, senderKey) else uid.toInt()
        val replyTo = when {
            isGroupChat -> null
            appId == IMESSAGE -> recipient ?: PbapContactStore.resolveDirectHandle(title, detectDefaultCountryIso(context))
            else -> recipient
        }
        val resolvedPhoto = contactPhoto
            ?: previous?.takeIf { it.title == title && it.contactPhoto != null }?.contactPhoto
            ?: if (isMessengerApp || isCall) contactPhotoResolver(title, replyTo) else null
        val previousThreadOwner = if (thread != null) {
            activeUids.values.lastOrNull { it.thread == thread }
        } else {
            previous
        }
        val sameThread = previousThreadOwner != null && previousThreadOwner.appId == appId && previousThreadOwner.thread == thread
        val now = eventTime?.receivedAtMillis ?: System.currentTimeMillis()
        val posted = PostedNotification(
            uid = uid,
            notificationId = notificationId,
            appId = appId,
            appName = appDisplayName,
            title = title,
            subtitle = subtitle,
            message = message,
            categoryId = event.categoryId,
            channelId = previous?.channelId ?: originalChannel ?: if (alertOnFirstPost) ALERTS_CHANNEL else SILENT_CHANNEL,
            quietRevision = !alertOnFirstPost,
            preExisting = preExisting,
            dismissible = event.eventFlags.has(AncsEventFlags.NEGATIVE_ACTION),
            canAnswer = isCall && event.eventFlags.has(AncsEventFlags.POSITIVE_ACTION),
            artwork = cachedIcon ?: previousThreadOwner?.takeIf { it.appId == appId }?.artwork
                ?: activeUids.values.lastOrNull { it.appId == appId && it.artwork != null }?.artwork,
            contactPhoto = resolvedPhoto,
            recipient = replyTo,
            token = if (actionKey.session.isEmpty()) previousThreadOwner?.takeIf { sameThread }?.token ?: UUID.randomUUID().toString()
                    else actionKey.token,
            thread = thread,
            isGroupChat = isGroupChat,
            delegated = previousThreadOwner?.delegated ?: false,
            failure = previous?.takeIf { sameThread && it.message == message }?.failure,
            timestamp = eventTime?.sourceEpochMillis ?: previous?.timestamp ?: now,
            sourceTimeKnown = eventTime?.sourceEpochMillis != null || previous?.sourceTimeKnown == true,
            key = actionKey,
            flags = event.eventFlags,
            positiveLabel = positiveActionLabel.takeIf { event.eventFlags.has(AncsEventFlags.POSITIVE_ACTION) && it.validActionLabel() },
            negativeLabel = negativeActionLabel.takeIf { event.eventFlags.has(AncsEventFlags.NEGATIVE_ACTION) && it.validActionLabel() }
        )
        while (previous == null) {
            val summaryCount = activeUids.values.mapTo(mutableSetOf(appId)) { it.appId }.size
            if (activeUids.size + summaryCount < MAX_ACTIVE) break
            val oldestReplay = activeUids.entries.firstOrNull { it.value.preExisting }?.key
            if (preExisting && oldestReplay == null) return false
            cancel(oldestReplay ?: activeUids.keys.first())
        }
        val history = incomingHistory(uid, posted)
        val updated = notify(uid, posted, history) ?: return false
        if (previous != null && previous.notificationId != notificationId) cancel(uid)
        if (thread != null) {
            threads[thread] = history
            for (entry in activeUids.entries) {
                if (entry.value.thread == thread) {
                    entry.setValue(entry.value.copy(token = updated.token, delegated = updated.delegated))
                }
            }
        }
        activeUids.remove(uid)
        activeUids[uid] = updated
        persistMirrorEntry(uid, notificationId, appId)
        if (previous != null && (previous.appId != appId || previous.delegated != updated.delegated)) {
            updateSummary(previous.appId, previous.delegated)
        }
        updateSummary(appId, updated.delegated)
        return true
    }

    @Synchronized
    fun unresolvedSenders(): List<String> = activeUids.values
        .filter { it.appId == IMESSAGE && !it.isGroupChat && it.recipient == null && it.title.isNotBlank() }
        .map { it.title }.distinct()

    @Synchronized
    fun refreshRecipients(resolve: (String) -> RecipientHandle?) {
        val resolved = unresolvedSenders().associateWith(resolve)
        updateActive(IMESSAGE, { !it.isGroupChat && it.recipient == null && resolved[it.title] != null }) {
            val handle = resolved[it.title]
            it.copy(
                recipient = handle,
                contactPhoto = it.contactPhoto ?: contactPhotoResolver(it.title, handle)
            )
        }
    }

    @Synchronized
    fun replyTarget(uid: Long, token: String): ReplyTarget? {
        val direct = activeUids[uid]?.takeIf { it.token == token && it.appId == IMESSAGE && !it.isGroupChat }
        val target = direct ?: activeUids.values.lastOrNull { it.token == token && it.appId == IMESSAGE && !it.isGroupChat }
        return target?.let { ReplyTarget(it.title, it.message, it.recipient) }
    }

    @Synchronized
    fun completeReply(token: String, text: String, failure: String?) {
        val posted = activeUids.values.lastOrNull { it.token == token && it.appId == IMESSAGE } ?: return
        val thread = posted.thread ?: return
        val history = incomingHistory(posted.uid, posted).let {
            if (failure == null) {
                (it + Bubble(null, text, System.currentTimeMillis())).takeLast(maxBubbles(posted.appId))
            } else {
                it
            }
        }
        threads[thread] = history
        if (posted.notificationId !in showingIds()) return
        notify(posted.uid, posted.copy(failure = failure), history)?.let {
            activeUids[posted.uid] = it
            if (posted.delegated != it.delegated) {
                updateSummary(posted.appId, posted.delegated)
                updateSummary(it.appId, it.delegated)
            }
        }
    }

    @Synchronized
    fun updateDismissibility(event: AncsNotificationEvent) {
        activeUids[event.uid]?.apply {
            dismissible = event.eventFlags.has(AncsEventFlags.NEGATIVE_ACTION)
            canAnswer = event.categoryId == AncsCategoryId.INCOMING_CALL.id &&
                event.eventFlags.has(AncsEventFlags.POSITIVE_ACTION)
        }
    }

    @Synchronized
    fun updateIconIfActive(appId: String, bitmap: Bitmap) {
        updateActive(appId, { it.artwork == null }) { it.copy(artwork = bitmap) }
    }

    @Synchronized
    fun updateAppNameIfActive(appId: String, name: String) {
        if (name.isBlank()) return
        updateActive(appId, { it.appName != name }) { it.copy(appName = name) }
    }

    private fun updateActive(
        appId: String,
        needsUpdate: (PostedNotification) -> Boolean,
        update: (PostedNotification) -> PostedNotification
    ) {
        val updatedIds = mutableSetOf<Int>()
        for (entry in activeUids.entries) {
            val posted = entry.value
            if (posted.appId == appId && needsUpdate(posted)) {
                entry.setValue(update(posted))
                updatedIds += posted.notificationId
            }
        }
        if (updatedIds.isEmpty()) return
        updatedIds.retainAll(showingIds())
        val summaryRoutes = mutableSetOf<Boolean>()
        val latestById = activeUids.values.filter { it.appId == appId }.associateBy { it.notificationId }
        for ((id, posted) in latestById) {
            summaryRoutes += posted.delegated
            if (id !in updatedIds) continue
            val history = posted.thread?.let(threads::get) ?: incomingHistory(posted.uid, posted)
            notify(posted.uid, posted, history)?.let {
                activeUids[posted.uid] = it
                summaryRoutes += it.delegated
            }
        }
        summaryRoutes.forEach { updateSummary(appId, it) }
    }

    private fun showingIds(): Set<Int> = try {
        manager?.activeNotifications.orEmpty().filter { it.tag == TAG }.mapTo(mutableSetOf()) { it.id }
    } catch (_: SecurityException) {
        emptySet()
    }

    private fun incomingHistory(uid: Long, posted: PostedNotification): List<Bubble> {
        val thread = posted.thread ?: return emptyList()
        val history = threads[thread].orEmpty()
        val senderLabel = if (posted.isGroupChat) posted.subtitle else ""
        if (posted.message.isBlank()) return history.filterNot { it.uid == uid }
        if (history.any { it.uid == uid }) {
            return history.map { if (it.uid == uid) it.copy(text = posted.message, senderName = senderLabel) else it }
        }
        val previous = activeUids[uid]
        if (history.isNotEmpty() && previous?.thread == thread && previous.message == posted.message) {
            return history
        }
        return (history + Bubble(uid, posted.message, posted.timestamp, senderLabel)).takeLast(maxBubbles(posted.appId))
    }

    private fun notify(uid: Long, posted: PostedNotification, history: List<Bubble>): PostedNotification? {
        val manager = this.manager ?: return null
        val notifId = posted.notificationId
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && manager.canNotifyAsPackage(SHELL)) {
                publish(shellContext, uid, posted, history, delegated = true) {
                    manager.notifyAsPackage(SHELL, TAG, notifId, it)
                }
                if (!posted.delegated && uid in activeUids) cancelLocalId(notifId)
                return posted.copy(delegated = true)
            }
        } catch (e: SecurityException) {
            Log.w("AncsNotificationPoster", "Delegated notifyAsPackage failed: ${e.javaClass.simpleName}")
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w("AncsNotificationPoster", "Delegated notifyAsPackage failed: ${e.javaClass.simpleName}")
        }
        if (!canPostNotifications(context)) {
            Log.w("AncsNotificationPoster", "POST_NOTIFICATIONS missing; dropped notification")
            return null
        }
        try {
            ensureChannels(manager)
            publish(context, uid, posted, history, delegated = false) { manager.notify(TAG, notifId, it) }
            if (posted.delegated) cancelDelegatedId(notifId)
            return posted.copy(delegated = false)
        } catch (_: SecurityException) {
            Log.w("AncsNotificationPoster", "Local notify SecurityException for ${posted.appId}")
            return null
        }
    }

    private fun publish(
        builderContext: Context,
        uid: Long,
        posted: PostedNotification,
        history: List<Bubble>,
        delegated: Boolean,
        send: (Notification) -> Unit
    ) {
        try {
            send(build(builderContext, uid, posted, history, delegated))
        } catch (e: IllegalArgumentException) {
            if (posted.categoryId != AncsCategoryId.INCOMING_CALL.id || e.message?.contains("CallStyle") != true) {
                throw e
            }
            send(build(builderContext, uid, posted, history, delegated, useCallStyle = false))
        }
    }

    private fun build(
        builderContext: Context,
        uid: Long,
        posted: PostedNotification,
        history: List<Bubble>,
        delegated: Boolean,
        useCallStyle: Boolean = true
    ): Notification {
        val displayName = posted.displayName()
        val quiet = FeatureSuite.get(context).quiet.state.value.quietEnabled
        val channel = posted.channel(delegated, quiet)
        val appIcon = posted.artwork ?: createMonogramIcon(displayName, posted.appId)
        val avatarOrAppIcon = posted.contactPhoto ?: appIcon
        val senderTitle = posted.title.ifBlank { displayName }
        val subtitle = posted.subtitle.trim()
        val contentTitle = if (!posted.isGroupChat && subtitle.isNotBlank() && subtitle != senderTitle) {
            "$senderTitle · $subtitle"
        } else {
            senderTitle
        }
        val isCall = posted.categoryId == AncsCategoryId.INCOMING_CALL.id
        val locusKey = when {
            isCall -> "${posted.appId}:call:$uid"
            posted.thread != null -> "${posted.appId}:${posted.thread.sender}"
            else -> posted.appId
        }
        val builder = Notification.Builder(builderContext, channel)
            .setSmallIcon(smallIcon)
            .setLargeIcon(Icon.createWithBitmap(avatarOrAppIcon))
            .setContentTitle(contentTitle)
            .setContentText(posted.failure ?: posted.message)
            .setGroup(groupKey(posted.appId))
            .setGroupAlertBehavior(
                if (quiet || posted.quietRevision || (delegated && posted.channelId == SILENT_CHANNEL)) Notification.GROUP_ALERT_SUMMARY
                else Notification.GROUP_ALERT_CHILDREN
            )
            .setWhen(posted.timestamp)
            .setDeleteIntent(AncsTapIntent.make(context, posted.key, AncsTap.LOCAL, confirm = false))
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addExtras(panelExtras(posted.appId, TAG, posted.notificationId))
        if (quiet || posted.quietRevision) silence(builder)
        if (locusKey.isNotBlank()) builder.setLocusId(LocusId(locusKey))
        if (delegated) {
            builder.addExtras(Bundle().apply { putString("android.substName", displayName) })
            builder.extend(Notification.WearableExtender().setBridgeTag(posted.appId))
        } else {
            builder.setSubText(displayName)
        }
        if (!posted.sourceTimeKnown) {
            val local = android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(posted.timestamp))
            builder.setSubText(context.getStringOrFallback(R.string.ancs_action_received, "Received at %1\$s", local))
        }
        if (isCall) {
            val caller = Person.Builder()
                .setName(senderTitle)
                .setKey("${posted.appId}:call:$uid")
                .setUri("ios://${posted.appId}")
                .setIcon(Icon.createWithBitmap(avatarOrAppIcon))
                .setImportant(true)
                .build()
            val decline = AncsTapIntent.make(context, posted.key, AncsProtocol.ACTION_ID_NEGATIVE, confirm = false)
            val accept = AncsTapIntent.make(context, posted.key, AncsProtocol.ACTION_ID_POSITIVE, confirm = false)
            builder.setCategory(Notification.CATEGORY_CALL).setOngoing(true)
            if (posted.dismissible && posted.canAnswer && !quiet && !posted.quietRevision && useCallStyle && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val openApp = PendingIntent.getActivity(
                    context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
                )
                builder.setFullScreenIntent(openApp, true)
                    .setStyle(Notification.CallStyle.forIncomingCall(caller, decline, accept))
            } else {
                if (posted.dismissible) {
                    builder.addAction(
                        Notification.Action.Builder(
                            null,
                            context.getStringOrFallback(R.string.ancs_action_decline, "Decline"),
                            decline
                        ).build()
                    )
                }
                if (posted.canAnswer) {
                    builder.addAction(
                        Notification.Action.Builder(
                            null,
                            context.getStringOrFallback(R.string.ancs_action_accept, "Accept"),
                            accept
                        ).build()
                    )
                }
            }
            return builder.build()
        }
        val user = Person.Builder().setName(context.getStringOrFallback(R.string.ancs_person_you, "You")).setImportant(true).build()
        val personKey = if (posted.thread != null) {
            "${posted.appId}:${posted.thread.sender}"
        } else {
            "${posted.appId}:${posted.notificationId}"
        }
        val sender = Person.Builder()
            .setName(contentTitle)
            .setKey(personKey)
            .setUri("ios://${posted.appId}")
            .setIcon(Icon.createWithBitmap(avatarOrAppIcon))
            .build()
        val style = Notification.MessagingStyle(user)
            .setGroupConversation(posted.isGroupChat)
            .setConversationTitle(if (posted.isGroupChat) senderTitle else null)
        if (posted.thread != null) {
            val effective = history.ifEmpty {
                listOf(Bubble(uid, posted.message.ifEmpty { senderTitle }, posted.timestamp, if (posted.isGroupChat) subtitle else ""))
            }
            val historyLimit = maxBubbles(posted.appId) - if (posted.failure == null) 0 else 1
            val bubbles = effective.takeLast(historyLimit)
            bubbles.forEach { bubble ->
                val bubblePerson = when {
                    bubble.uid == null -> null
                    posted.isGroupChat && bubble.senderName.isNotBlank() -> Person.Builder()
                        .setName(bubble.senderName)
                        .setKey("${personKey}:${bubble.senderName}")
                        .setUri("ios://${posted.appId}")
                        .build()
                    else -> sender
                }
                style.addMessage(bubble.text, bubble.time, bubblePerson)
            }
            posted.failure?.let {
                style.addMessage(
                    it,
                    System.currentTimeMillis(),
                    Person.Builder()
                        .setName(displayName)
                        .setKey("${posted.appId}:system")
                        .setUri("ios://${posted.appId}")
                        .setIcon(Icon.createWithBitmap(appIcon))
                        .build()
                )
            }
        } else {
            val body = posted.failure ?: posted.message.ifEmpty { contentTitle }
            style.addMessage(body, posted.timestamp, sender)
        }
        builder.setStyle(style)
        // A grouped card must not silently apply an action to an arbitrary underlying UID.
        if (posted.thread == null) {
            listOf(AncsProtocol.ACTION_ID_POSITIVE to posted.positiveLabel,
                   AncsProtocol.ACTION_ID_NEGATIVE to posted.negativeLabel).forEach { (kind, label) ->
                if (label != null) builder.addAction(Notification.Action.Builder(null, label,
                    AncsTapIntent.make(context, posted.key, kind, confirm = true)).build())
            }
        }
        if (posted.appId == IMESSAGE && !posted.isGroupChat) {
            builder.addAction(replyAction(uid, posted, displayName, channel, delegated))
        }
        return builder.build()
    }

    private fun replyAction(
        uid: Long, posted: PostedNotification, displayName: String, channel: String, delegated: Boolean
    ): Notification.Action {
        val actionId = UUID.randomUUID().toString()
        val intent = Intent(context, ImessageReplyReceiver::class.java)
            .setAction(ImessageReplyReceiver.ACTION_IMESSAGE_REPLY)
            .setIdentifier(posted.token)
            .setData(android.net.Uri.fromParts("gw7-reply", actionId, null))
            .putExtra(ImessageReplyReceiver.EXTRA_ACTION_ID, actionId)
            .putExtra("notification_id", posted.notificationId)
            .putExtra("notification_tag", TAG)
            .putExtra(ImessageReplyReceiver.EXTRA_UID, uid)
            .putExtra("bundle_id", posted.appId)
            .putExtra("app_display_name", displayName)
            .putExtra("sender_title", posted.title)
            .putExtra("message_snippet", posted.message)
            .putExtra("channel_id", channel)
            .putExtra("delegated", delegated)
        when (val recipient = posted.recipient) {
            is RecipientHandle.Phone -> intent.putExtra("recipient_type", "phone").putExtra("recipient_value", recipient.number)
            is RecipientHandle.Email -> intent.putExtra("recipient_type", "email").putExtra("recipient_value", recipient.address)
            null -> Unit
        }
        val pending = PendingIntent.getBroadcast(
            context, posted.notificationId, intent, PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE
        )
        val replyLabel = context.getStringOrFallback(R.string.ancs_action_reply, "Reply")
        val input = RemoteInput.Builder(ImessageReplyReceiver.KEY_REPLY).setLabel(replyLabel).build()
        return Notification.Action.Builder(replyIcon, replyLabel, pending)
            .addRemoteInput(input)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .setAllowGeneratedReplies(false)
            .build()
    }

    private fun glyph(reply: Boolean): Bitmap {
        val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val path = Path()
        if (reply) {
            path.moveTo(6f, 21f)
            path.lineTo(22f, 7f)
            path.lineTo(22f, 16f)
            path.cubicTo(37f, 16f, 42f, 24f, 42f, 40f)
            path.cubicTo(37f, 31f, 32f, 27f, 22f, 27f)
            path.lineTo(22f, 35f)
        } else {
            canvas.drawRoundRect(6f, 8f, 42f, 34f, 8f, 8f, paint)
            path.moveTo(12f, 30f)
            path.lineTo(12f, 41f)
            path.lineTo(24f, 32f)
        }
        path.close()
        canvas.drawPath(path, paint)
        return bitmap
    }

    private fun String.validActionLabel() = isNotBlank() && none(Character::isISOControl)

    data class Offered(val appId: String, val category: Int, val label: String?, val call: Boolean, val flags: AncsEventFlags)
    @Synchronized fun offered(tap: AncsTap): Offered? {
        val p = activeUids[tap.key.uid]?.takeIf { it.key == tap.key } ?: return null
        val call = p.categoryId == AncsCategoryId.INCOMING_CALL.id
        if (tap.kind == AncsTap.LOCAL) {
            if (p.thread != null && activeUids.values.lastOrNull { it.thread == p.thread }?.key != p.key) return null
            return Offered(p.appId, p.categoryId, null, call, p.flags)
        }
        if (p.thread != null) return null
        val label = when (tap.kind) {
            AncsProtocol.ACTION_ID_POSITIVE -> if (call && p.canAnswer) "" else p.positiveLabel
            AncsProtocol.ACTION_ID_NEGATIVE -> if (call && p.dismissible) "" else p.negativeLabel
            else -> null
        } ?: return null
        return Offered(p.appId, p.categoryId, label, call, p.flags)
    }

    // The card can contain several independent ANCS revisions. Never infer one member's
    // action from its neighbor; snapshot only what iOS offered for that member.
    data class SwipeMember(val key: AncsActionKey, val appId: String, val category: Int,
                           val flags: AncsEventFlags, val negativeLabel: String?)

    private fun PostedNotification.swipeMember() =
        SwipeMember(key, appId, categoryId, flags, negativeLabel.takeIf { dismissible })

    @Synchronized
    fun onUserDismissedAll(uid: Long): List<SwipeMember> {
        val dismissed = activeUids[uid] ?: return emptyList()
        val thread = dismissed.thread
        if (thread == null) {
            cancel(uid)
            return listOf(dismissed.swipeMember())
        }
        val threadEntries = activeUids.entries.filter { it.value.thread == thread }.map { it.key to it.value }
        threadEntries.forEach { (id, _) -> activeUids.remove(id) }
        removeMirrorEntries(threadEntries.map { it.first })
        threads.remove(thread)
        cancelPostedId(dismissed.notificationId)
        updateSummary(dismissed.appId, dismissed.delegated, cancelledNotificationId = dismissed.notificationId)
        return threadEntries.map { (_, posted) -> posted.swipeMember() }
    }

    @Synchronized
    fun onCallAccepted(uid: Long): Boolean {
        if (activeUids[uid]?.canAnswer != true) return false
        cancel(uid)
        return true
    }

    @Synchronized
    fun invalidateRevision(uid: Long) {
        val previous = activeUids[uid] ?: return
        cancel(uid)
        revisionChannels[uid] = previous.appId to previous.channelId
    }

    @Synchronized
    fun cancel(uid: Long) {
        revisionChannels.remove(uid)
        ensureMirrorLoaded()
        val removed = activeUids.remove(uid)
        if (removed == null) {
            val stale = persistedMirror[uid]
            if (stale != null) {
                removeMirrorEntries(listOf(uid))
                val (staleNotifId, staleAppId) = stale
                val notifStillUsed = activeUids.values.any { it.notificationId == staleNotifId } ||
                    persistedMirror.values.any { it.first == staleNotifId }
                if (!notifStillUsed) cancelPostedId(staleNotifId)
                val appStillUsed = activeUids.values.any { it.appId == staleAppId } ||
                    persistedMirror.values.any { it.second == staleAppId }
                if (!appStillUsed && visibleGroup(staleAppId).none { it.tag == TAG && it.id != staleNotifId }) {
                    cancelSummary(staleAppId)
                }
            } else {
                val visibleMatch = try {
                    manager?.activeNotifications.orEmpty().firstOrNull { it.tag == TAG && it.id == uid.toInt() }
                } catch (_: SecurityException) {
                    null
                }
                cancelPostedId(uid.toInt())
                val groupKey = visibleMatch?.notification?.group
                if (!groupKey.isNullOrBlank() && groupKey.startsWith("ios_app_")) {
                    val staleAppId = groupKey.removePrefix("ios_app_")
                    val others = try {
                        manager?.activeNotifications.orEmpty().any {
                            it.tag == TAG && it.notification.group == groupKey && it.id != uid.toInt()
                        }
                    } catch (_: SecurityException) {
                        true
                    }
                    if (!others) cancelSummary(staleAppId)
                }
            }
            return
        }
        removeMirrorEntries(listOf(uid))
        val thread = removed.thread
        if (thread != null) {
            val remainingBubbles = threads[thread].orEmpty().filterNot { it.uid == uid }
            val remainingInThread = activeUids.values.filter { it.thread == thread }
            if (remainingInThread.isNotEmpty()) {
                threads[thread] = remainingBubbles
                val latest = remainingInThread.last()
                if (latest.delegated || latest.notificationId in showingIds()) {
                    notify(latest.uid, latest, remainingBubbles)?.let {
                        activeUids[latest.uid] = it
                        persistMirrorEntry(latest.uid, it.notificationId, it.appId)
                    }
                }
                updateSummary(removed.appId, removed.delegated, cancelledNotificationId = removed.notificationId)
                return
            }
            threads.remove(thread)
        }
        val notifStillUsed = activeUids.values.any { it.notificationId == removed.notificationId } ||
            persistedMirror.values.any { it.first == removed.notificationId }
        if (!notifStillUsed) cancelPostedId(removed.notificationId)
        updateSummary(removed.appId, removed.delegated, cancelledNotificationId = removed.notificationId)
    }

    @Synchronized
    fun cancelAllForSession() {
        ensureMirrorLoaded()
        val notifIds = (activeUids.values.map { it.notificationId } + persistedMirror.values.map { it.first }).distinct()
        val appIds = (activeUids.values.map { it.appId } + persistedMirror.values.map { it.second }).distinct()
        notifIds.forEach(::cancelPostedId)
        appIds.forEach { cancelSummary(it) }
        activeUids.clear()
        revisionChannels.clear()
        threads.clear()
        clearMirrorEntries()
    }

    private fun updateSummary(appId: String, delegated: Boolean, cancelledNotificationId: Int? = null) {
        val children = activeUids.values.filter { it.appId == appId }
        if (children.isEmpty()) {
            // Exclude the just-cancelled id in case manager.activeNotifications lags asynchronously.
            if (visibleGroup(appId).none { it.tag == TAG && it.id != cancelledNotificationId }) cancelSummary(appId)
            return
        }
        val routed = children.filter { it.delegated == delegated }
        val child = routed.lastOrNull()
        if (child == null) {
            cancelSummary(appId, delegated)
            return
        }
        val displayName = child.displayName()
        val artwork = child.artwork ?: createMonogramIcon(displayName, appId)
        val count = routed.map { it.notificationId }.distinct().size
        val quiet = FeatureSuite.get(context).quiet.state.value.quietEnabled
        try {
            val builder = Notification.Builder(if (delegated) shellContext else context, child.channel(delegated, quiet))
                .setSmallIcon(smallIcon)
                .setLargeIcon(Icon.createWithBitmap(artwork))
                .setContentTitle(displayName)
                .setGroup(groupKey(appId))
                .setGroupSummary(true)
                .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
                .setOnlyAlertOnce(true)
                .setLocalOnly(true)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addExtras(panelExtras(appId, SUMMARY_TAG, appId.hashCode()))
                .addExtras(Bundle().apply { putString("android.substName", displayName) })
                .setStyle(
                    Notification.InboxStyle()
                        .setBigContentTitle(displayName)
                        .setSummaryText(context.getStringOrFallback(R.string.ancs_summary_notifications, "Notifications (%1\$d)", count))
                )
            if (quiet) silence(builder)
            if (appId.isNotBlank()) builder.setLocusId(LocusId(appId))
            if (delegated) builder.extend(Notification.WearableExtender().setBridgeTag(appId))
            val notification = builder.build()
            if (delegated) manager?.notifyAsPackage(SHELL, SUMMARY_TAG, appId.hashCode(), notification)
            else manager?.notify(SUMMARY_TAG, appId.hashCode(), notification)
        } catch (_: SecurityException) {
        }
    }

    private fun cancelSummary(appId: String, delegated: Boolean? = null) {
        if (delegated != false) {
            try {
                manager?.cancelAsPackage(SHELL, SUMMARY_TAG, appId.hashCode())
            } catch (_: RuntimeException) {
            }
        }
        if (delegated != true) {
            try {
                manager?.cancel(SUMMARY_TAG, appId.hashCode())
            } catch (_: RuntimeException) {
            }
        }
    }

    private fun PostedNotification.displayName() = appName.ifBlank { if (appId == IMESSAGE) "iMessage" else "iPhone" }

    private fun PostedNotification.channel(delegated: Boolean, quiet: Boolean) = when {
        delegated -> delegatedChannel(appId)
        quiet -> SILENT_CHANNEL
        else -> channelId
    }

    @Suppress("DEPRECATION")
    private fun silence(builder: Notification.Builder) {
        builder.setSound(null).setVibrate(null).setDefaults(0)
    }

    private fun groupKey(appId: String) = "ios_app_$appId"

    private fun visibleGroup(appId: String) = manager?.activeNotifications.orEmpty().filter {
        (it.tag == TAG || it.tag == SUMMARY_TAG) && it.notification.group == groupKey(appId)
    }

    private fun panelExtras(appId: String, tag: String, id: Int) = Bundle().apply {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return@apply
        val display = Bundle().apply {
            // Samsung uses the large icon as the header without drawing a corner badge.
            putBoolean("showLargeIconOnly", true)
        }
        putBundle("customDisplayBundle", display)
        if (appId.isBlank()) return@apply
        val groupKey = groupKey(appId)
        val group = if (groupKey in legacyGroups) visibleGroup(appId) else emptyList()
        // Updating a posted key's Samsung panel can leave the old panel row behind.
        // Preserve that key's panel. New siblings follow the group's summary until it clears.
        val previous = group.firstOrNull { it.tag == tag && it.id == id }
            ?: group.firstOrNull { it.tag == SUMMARY_TAG }
            ?: group.firstOrNull()
        val panel = if (previous == null) {
            legacyGroups.remove(groupKey)
            "com.gw7.netbridge.ancs:${android.os.Process.myUid()}:$appId"
        } else {
            previous.notification.extras.getBundle("customDisplayBundle")?.getString("customPanel")
        }
        if (panel != null) display.putString("customPanel", panel)
    }

    private fun cancelPostedId(notificationId: Int) {
        cancelDelegatedId(notificationId)
        cancelLocalId(notificationId)
    }

    private fun cancelDelegatedId(notificationId: Int) {
        try {
            manager?.cancelAsPackage(SHELL, TAG, notificationId)
        } catch (_: RuntimeException) {
        }
    }

    private fun cancelLocalId(notificationId: Int) {
        try {
            manager?.cancel(TAG, notificationId)
        } catch (_: RuntimeException) {
        }
    }

    private fun ensureMirrorLoaded() {
        if (mirrorLoaded) return
        mirrorLoaded = true
        runCatching {
            for ((key, raw) in mirrorPrefs.all) {
                val uid = key.toLongOrNull() ?: continue
                val str = raw as? String ?: continue
                val sep = str.indexOf('|')
                if (sep <= 0) continue
                val notifId = str.substring(0, sep).toIntOrNull() ?: continue
                persistedMirror[uid] = notifId to str.substring(sep + 1)
            }
        }
    }

    private fun persistMirrorEntry(uid: Long, notifId: Int, appId: String) {
        ensureMirrorLoaded()
        persistedMirror[uid] = notifId to appId
        runCatching { mirrorPrefs.edit().putString(uid.toString(), "$notifId|$appId").apply() }
    }

    private fun removeMirrorEntries(uids: Iterable<Long>) {
        ensureMirrorLoaded()
        val removed = uids.filter { persistedMirror.remove(it) != null }
        if (removed.isNotEmpty()) {
            runCatching {
                mirrorPrefs.edit().apply {
                    removed.forEach { remove(it.toString()) }
                }.apply()
            }
        }
    }

    private fun clearMirrorEntries() {
        ensureMirrorLoaded()
        persistedMirror.clear()
        runCatching { mirrorPrefs.edit().clear().apply() }
    }

    private fun ensureChannels(manager: NotificationManager) {
        if (channelsReady) return
        manager.createNotificationChannel(
            NotificationChannel(ALERTS_CHANNEL, context.getStringOrFallback(R.string.wear_ancs, "iPhone notifications"), NotificationManager.IMPORTANCE_HIGH)
                .apply {
                    if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) enableVibration(true)
                }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                SILENT_CHANNEL,
                context.getStringOrFallback(R.string.ancs_channel_silent, "iPhone notifications (silent)"),
                NotificationManager.IMPORTANCE_LOW
            )
                .apply {
                    setSound(null, null)
                    enableVibration(false)
                }
        )
        channelsReady = true
    }

    companion object {
        private const val TAG = "gw7_ancs"
        private const val SUMMARY_TAG = "gw7_ancs_summary"
        private const val SHELL = "com.android.shell"
        private const val MIRROR_PREFS = "ancs_mirror_state"
        private const val ALERTS_CHANNEL = "gw7_ancs_alerts"
        private const val SILENT_CHANNEL = "gw7_ancs_silent"
        const val IMESSAGE = "com.apple.MobileSMS"
        private const val GENERAL_CHANNEL = "ios_general"
        private fun maxBubbles(appId: String) =
            if (appId == IMESSAGE) Notification.MessagingStyle.MAXIMUM_RETAINED_MESSAGES else 5
        internal const val MAX_ACTIVE = 47
        private val messengerIds = setOf(
            "org.telegram.messenger", "ph.telegra.telegraph", "net.whatsapp.whatsapp",
            "net.whatsapp.whatsappsmb", "org.whispersystems.signal", "com.viber.voip",
            "com.facebook.messenger", "com.hammerandchisel.discord", "com.tinyspeck.chatlyio",
            "jp.naver.line.android", "com.burbn.instagram", "com.toyopagroup.picaboo",
            "com.tencent.xin", "com.microsoft.skype.teams"
        )
        private val messengerTokens = Regex("telegram|whatsapp|viber|discord|snapchat|wechat|slack|instagram|\\.signal(?:\\.|$)")

        fun delegatedChannel(bundleId: String): String = when (val id = bundleId.lowercase()) {
            "com.apple.mobilesms" -> "ios_imessage"
            in messengerIds -> "ios_messengers"
            else -> if (messengerTokens.containsMatchIn(id)) "ios_messengers" else GENERAL_CHANNEL
        }

        fun senderThreadKey(title: String, appDisplayName: String = "", appId: String = "", uid: Long = 0L): String =
            PbapContactStore.normalizeName(title).ifEmpty {
                title.trim().ifEmpty { appDisplayName.trim().ifEmpty { appId.ifEmpty { "#$uid" } } }
            }

        fun threadNotificationId(appId: String, sender: String): Int =
            "$appId:${PbapContactStore.normalizeName(sender).ifEmpty { sender.trim() }}".hashCode()

        fun canPostNotifications(context: Context): Boolean =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
}
