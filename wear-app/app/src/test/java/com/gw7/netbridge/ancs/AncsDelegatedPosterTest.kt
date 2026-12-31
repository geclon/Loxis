package com.gw7.netbridge.ancs

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.LocusId
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowNotificationManager
import org.robolectric.shadows.ShadowBuild

private const val SHELL = "com.android.shell"
private const val TAG = "gw7_ancs"
private const val SUMMARY = "gw7_ancs_summary"
private const val IMESSAGE = "com.apple.MobileSMS"
private const val FITNESS = "com.apple.Fitness"
private const val VIBER = "com.viber.voip"

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], shadows = [DelegationShadow::class])
class AncsDelegatedPosterTest {
    private val app = RuntimeEnvironment.getApplication()
    private val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
    private val shadow = Shadow.extract<DelegationShadow>(manager)
    private val packageContexts = mutableListOf<String>()
    private val contactPhotos = mutableMapOf<String, Bitmap>()
    private val context = object : ContextWrapper(app) {
        override fun createPackageContext(packageName: String, flags: Int): Context {
            packageContexts += packageName
            val requestedPackage = packageName
            return object : ContextWrapper(app) {
                override fun getPackageName() = requestedPackage
                override fun getApplicationInfo() = ApplicationInfo(app.applicationInfo).apply {
                    this.packageName = requestedPackage
                }
            }
        }
    }
    private val poster = AncsNotificationPoster(context) { sender, _ -> contactPhotos[sender] }
    private val originalManufacturer = Build.MANUFACTURER

    @Before
    fun setUp() {
        ShadowBuild.setManufacturer("Samsung")
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadow.setCanNotifyAsPackage(SHELL, true)
    }

    @After
    fun restoreManufacturer() {
        ShadowBuild.setManufacturer(originalManufacturer)
    }

    @Test
    @Config(sdk = [30])
    fun wearOs3PostsLocallyWithReplyAndVibratingAlertChannel() {
        ShadowBuild.setManufacturer("Mobvoi")
        shadow.setCanNotifyAsPackage(SHELL, false)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertTrue(post(sender = "+12025550103", text = "Hello"))
        val notification = manager.activeNotifications.single { it.tag == TAG }.notification
        assertNull(notification.extras.getBundle("customDisplayBundle"))
        assertEquals("Hello", messages(notification).single().text.toString())
        assertEquals("key_imessage_reply", notification.actions.single().remoteInputs.single().resultKey)
        assertTrue(notification.deleteIntent != null)
        val channel = manager.getNotificationChannel(notification.channelId)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertTrue(channel.shouldVibrate())
    }

    @Test
    fun classifiesMessagesMessengersAndGeneralNotifications() {
        assertEquals("ios_imessage", AncsNotificationPoster.delegatedChannel("com.apple.MobileSMS"))
        for (bundle in listOf("ph.telegra.Telegraph", "net.whatsapp.WhatsAppSMB", "com.facebook.Messenger",
            "org.telegram.messenger.beta", "com.tencent.xin", "com.burbn.instagram", "com.viber.voip")) {
            assertEquals("ios_messengers", AncsNotificationPoster.delegatedChannel(bundle))
        }
        assertEquals("ios_general", AncsNotificationPoster.delegatedChannel("com.apple.Fitness"))
    }

    @Test
    fun postsFromShellContextWithBitmapIconsAndMutableRemoteInput() {
        val expectedId = AncsNotificationPoster.threadNotificationId(IMESSAGE, "+12025550103")
        assertTrue(post())
        val (post, notification) = checkNotNull(shadow.delegatedPost)
        assertEquals(Triple(SHELL, TAG, expectedId), post)
        assertEquals(listOf(SHELL), packageContexts)
        @Suppress("DEPRECATION")
        val builderInfo = notification.extras.getParcelable<ApplicationInfo>("android.appInfo")
        assertEquals(SHELL, builderInfo?.packageName)
        assertEquals("ios_imessage", notification.channelId)
        assertEquals("Повідомлення", notification.extras.getString("android.substName"))
        assertEquals("ios_app_$IMESSAGE", notification.group)
        assertEquals(Icon.TYPE_BITMAP, checkNotNull(notification.smallIcon).type)
        assertEquals(Icon.TYPE_BITMAP, checkNotNull(notification.getLargeIcon()).type)
        val reply = checkNotNull(notification.actions).single()
        assertEquals("key_imessage_reply", checkNotNull(reply.remoteInputs).single().resultKey)
        assertEquals(Icon.TYPE_BITMAP, checkNotNull(reply.getIcon()).type)
        assertFalse(checkNotNull(reply.actionIntent).isImmutable)
        assertTrue(checkNotNull(notification.deleteIntent).isImmutable)
        assertEquals(listOf("Привіт"), messages(notification).map { it.text.toString() })

        poster.cancel(42)
        assertEquals(
            listOf(Triple(SHELL, TAG, expectedId), Triple(SHELL, SUMMARY, IMESSAGE.hashCode())),
            shadow.delegatedCancels
        )
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test
    fun delegatesShortcutsOnTheGeneralChannelWithBuiltinArtwork() {
        val appId = "com.apple.shortcuts"
        val artwork = checkNotNull(AncsAppIconStore(context).getCachedIcon(appId))
        val event = AncsNotificationEvent(AncsEventId.ADDED, AncsEventFlags(0), AncsCategoryId.OTHER.id, 1, 46)

        assertTrue(poster.postOrUpdate(event, appId, "Shortcuts", "Automation", "Done", artwork))
        val (route, notification) = checkNotNull(shadow.delegatedPost)
        assertEquals(Triple(SHELL, TAG, 46), route)
        assertEquals("ios_general", notification.channelId)
        assertEquals("Shortcuts", notification.extras.getString("android.substName"))
        assertEquals(Icon.TYPE_BITMAP, checkNotNull(notification.smallIcon).type)
        val largeIcon = checkNotNull(notification.getLargeIcon())
        assertEquals(Icon.TYPE_BITMAP, largeIcon.type)
        val postedArtwork = checkNotNull(shadowOf(largeIcon).bitmap)
        assertTrue(postedArtwork.width in 1..artwork.width)
        assertTrue(postedArtwork.height in 1..artwork.height)
    }

    @Test
    fun fallsBackToLocalChannelsIfDelegatedPostIsRejected() {
        shadow.rejectDelegatedPost = true
        assertTrue(post())
        assertEquals(listOf(SHELL), packageContexts)
        assertNull(shadow.delegatedPost)
        val local = manager.activeNotifications.single { it.tag == TAG }.notification
        assertEquals("gw7_ancs_alerts", local.channelId)
        assertEquals("ios_app_$IMESSAGE", local.group)
        val panel = local.extras.getBundle("customDisplayBundle")?.getString("customPanel")
        assertTrue(panel?.endsWith(":$IMESSAGE") == true)
        assertNull(Notification.WearableExtender(local).bridgeTag)
        val summary = manager.activeNotifications.single { it.tag == SUMMARY }
        assertEquals(IMESSAGE.hashCode(), summary.id)
        assertEquals(local.channelId, summary.notification.channelId)
        assertEquals(panel, summary.notification.extras.getBundle("customDisplayBundle")?.getString("customPanel"))
        assertNull(Notification.WearableExtender(summary.notification).bridgeTag)
        poster.cancelAllForSession()
        assertTrue(manager.activeNotifications.isEmpty())
        val reply = checkNotNull(local.actions).single()
        assertEquals("key_imessage_reply", checkNotNull(reply.remoteInputs).single().resultKey)
    }

    @Test
    fun retainsLegacyPanelUntilSurvivingGroupClearsAfterUpgrade() {
        shadow.setCanNotifyAsPackage(SHELL, false)
        val group = "ios_app_$FITNESS"
        fun legacy(summary: Boolean) = Notification.Builder(context, "gw7_ancs_alerts")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setGroup(group)
            .setGroupSummary(summary)
            .build()
        manager.notify(TAG, 45, legacy(false))
        manager.notify(TAG, 46, legacy(false))
        manager.notify(SUMMARY, FITNESS.hashCode(), legacy(true))

        fun fitness(uid: Long) = post(uid = uid, appId = FITNESS, name = "Fitness", sender = "Fitness", text = "Activity")
        fun cards() = manager.activeNotifications.filter { it.notification.group == group }
        fun panel(notification: Notification) = notification.extras.getBundle("customDisplayBundle")?.getString("customPanel")

        assertTrue(fitness(45))
        assertTrue(fitness(47))
        assertTrue(post())
        assertTrue(cards().all { panel(it.notification) == null })
        assertTrue(manager.activeNotifications.filter { it.notification.group == "ios_app_$IMESSAGE" }
            .all { panel(it.notification) != null })
        poster.cancel(45)
        poster.cancel(47)
        assertEquals(setOf(46, FITNESS.hashCode()), cards().map { it.id }.toSet())
        assertTrue(fitness(46))
        poster.cancel(46)
        assertTrue(cards().isEmpty())
        assertTrue(fitness(48))
        assertEquals(2, cards().size)
        assertTrue(cards().all { panel(it.notification)?.endsWith(":$FITNESS") == true })
    }

    @Test
    fun delegatesAllAppsWithMessagingStyleRollingChatAndPerAppSummaries() {
        val imessageThreadId = AncsNotificationPoster.threadNotificationId(IMESSAGE, "+12025550103")
        val viberThreadId = AncsNotificationPoster.threadNotificationId(VIBER, "Костя")

        assertTrue(post(uid = 42, appId = IMESSAGE, name = "Повідомлення", sender = "+12025550103", text = "Перше"))
        assertTrue(post(uid = 43, appId = IMESSAGE, name = "Повідомлення", sender = "+12025550103", text = "Друге"))
        assertTrue(post(uid = 44, appId = VIBER, name = "Viber", sender = "Костя", text = "Photo message"))
        assertTrue(post(uid = 45, appId = FITNESS, name = "Fitness", sender = "Fitness", text = "270 calories"))

        val active = manager.activeNotifications
        val summaries = active.filter { it.tag == SUMMARY }.associateBy { it.id }
        assertEquals(setOf(IMESSAGE.hashCode(), VIBER.hashCode(), FITNESS.hashCode()), summaries.keys)

        val children = active.filter { it.tag == TAG }.associateBy { it.id }
        assertEquals(setOf(imessageThreadId, viberThreadId, 45), children.keys)
        for (card in children.values + summaries.values) {
            val notification = card.notification
            val display = checkNotNull(notification.extras.getBundle("customDisplayBundle"))
            assertTrue(display.getBoolean("showLargeIconOnly"))
            assertEquals(Icon.TYPE_BITMAP, checkNotNull(notification.getLargeIcon()).type)
        }
        val panels = mapOf(IMESSAGE to imessageThreadId, VIBER to viberThreadId, FITNESS to 45).map { (app, id) ->
            val panel = checkNotNull(children.getValue(id).notification.extras.getBundle("customDisplayBundle")?.getString("customPanel"))
            assertEquals(panel, summaries.getValue(app.hashCode()).notification.extras.getBundle("customDisplayBundle")?.getString("customPanel"))
            panel
        }
        assertEquals(3, panels.distinct().size)
        assertEquals(
            children.keys,
            shadow.delegatedPosts.filter { it.first == SHELL && it.second == TAG }.map { it.third }.toSet()
        )

        // iMessage rolling chat card has 2 bubbles in 1 card
        val imessageCard = children.getValue(imessageThreadId).notification
        assertEquals(listOf("Перше", "Друге"), messages(imessageCard).map { it.text.toString() })

        // Non-messenger (Fitness) uses MessagingStyle with null conversationTitle, unique Person.key, LocusId
        val fitnessCard = children.getValue(45).notification
        assertEquals("ios_general", fitnessCard.channelId)
        assertEquals("Fitness", fitnessCard.extras.getString("android.substName"))
        assertNull(fitnessCard.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))
        assertFalse(fitnessCard.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION))
        assertEquals(LocusId(FITNESS), fitnessCard.locusId)
        val fitnessMsg = messages(fitnessCard).single()
        assertEquals("$FITNESS:45", checkNotNull(fitnessMsg.senderPerson).key)

        // Swiping the iMessage thread card clears buffer and dismisses all accumulated UIDs (42 and 43)
        val dismissed = poster.onUserDismissedAll(43)
        assertEquals(listOf(42L, 43L), dismissed.map { it.key.uid })
        assertTrue(Triple(SHELL, SUMMARY, IMESSAGE.hashCode()) in shadow.delegatedCancels)
    }

    @Test
    fun capsRollingChatHistoryAtFiveBubblesAndUsesContactPhotoWhenAvailable() {
        val avatar = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        contactPhotos["Олена"] = avatar
        for (i in 1..6) {
            assertTrue(post(uid = i.toLong(), appId = VIBER, name = "Viber", sender = "Олена", text = "Msg $i"))
        }
        val threadId = AncsNotificationPoster.threadNotificationId(VIBER, "Олена")
        val card = manager.activeNotifications.single { it.tag == TAG && it.id == threadId }.notification
        assertTrue(checkNotNull(card.extras.getBundle("customDisplayBundle")).getBoolean("showLargeIconOnly"))
        assertEquals(Color.CYAN, shadowOf(checkNotNull(card.getLargeIcon())).bitmap.getPixel(0, 0))
        val history = messages(card)
        assertEquals(listOf("Msg 2", "Msg 3", "Msg 4", "Msg 5", "Msg 6"), history.map { it.text.toString() })
        val photoIcon = checkNotNull(history.last().senderPerson?.icon)
        assertEquals(Icon.TYPE_BITMAP, photoIcon.type)
        val postedPhoto = shadowOf(photoIcon).bitmap
        assertEquals(avatar.width, postedPhoto.width)
        assertEquals(avatar.height, postedPhoto.height)
        assertEquals(avatar.getPixel(0, 0), postedPhoto.getPixel(0, 0))
        assertEquals((1L..6L).toList(), poster.onUserDismissedAll(6).map { it.key.uid })
    }

    @Test
    fun retainsLatest25ImessagesIncludingReplyAndReservesOneSlotForFailure() {
        for (i in 1..27) {
            assertTrue(post(uid = i.toLong(), text = "Msg $i"))
        }
        val full = checkNotNull(shadow.delegatedPost).second
        assertEquals((3..27).map { "Msg $it" }, messages(full).map { it.text.toString() })

        val token = replyToken(full)
        poster.completeReply(token, "Reply", "Send failed")
        val failed = checkNotNull(shadow.delegatedPost).second
        assertEquals((4..27).map { "Msg $it" } + "Send failed", messages(failed).map { it.text.toString() })

        poster.completeReply(token, "Reply", null)
        val sent = messages(checkNotNull(shadow.delegatedPost).second)
        assertEquals((4..27).map { "Msg $it" } + "Reply", sent.map { it.text.toString() })
        assertNull(sent.last().senderPerson)

        assertTrue(post(uid = 28, text = "Msg 28"))
        val updated = messages(checkNotNull(shadow.delegatedPost).second)
        assertEquals((5..27).map { "Msg $it" } + listOf("Reply", "Msg 28"), updated.map { it.text.toString() })
    }

    @Test
    fun rendersIncomingCallWithNativeCallStyle() {
        assertTrue(postCall())
        val callNotif = checkNotNull(shadow.delegatedPost).second
        assertEquals(Notification.CATEGORY_CALL, callNotif.category)
        assertEquals(Notification.CallStyle::class.java.name, callNotif.extras.getString(Notification.EXTRA_TEMPLATE))
        assertTrue(callNotif.flags and Notification.FLAG_ONGOING_EVENT != 0)
        val fullScreen = checkNotNull(callNotif.fullScreenIntent)
        assertEquals("com.gw7.netbridge.MainActivity", shadowOf(fullScreen).savedIntent.component?.className)
        assertTrue(poster.onCallAccepted(99))
        assertFalse(poster.onCallAccepted(99))
    }

    @Test
    fun keepsDelegationAndCallActionsWhenAndroidRejectsCallStyle() {
        shadow.rejectCallStyle = true
        assertTrue(postCall())
        val (route, notification) = checkNotNull(shadow.delegatedPost)
        assertEquals(Triple(SHELL, TAG, 99), route)
        assertEquals(Notification.CATEGORY_CALL, notification.category)
        assertEquals(
            setOf(AncsDismissReceiver.ACTION_ACCEPT_NOTIFICATION, AncsDismissReceiver.ACTION_DISMISS_NOTIFICATION),
            notification.actions.map { shadowOf(it.actionIntent).savedIntent.action }.toSet()
        )
    }

    @Test
    fun offersReplyWithSenderAndSnippetBeforeRecipientIsResolved() {
        assertTrue(post(sender = "MAMA"))
        val notification = checkNotNull(shadow.delegatedPost).second
        val token = replyToken(notification)
        val target = checkNotNull(poster.replyTarget(42, token))
        assertEquals("MAMA", target.senderTitle)
        assertEquals("Привіт", target.messageSnippet)
        assertNull(target.recipient)
    }

    @Test
    fun preservesIncomingHistoryAndAppendsSentReplyAsSelf() {
        assertTrue(post())
        val original = checkNotNull(shadow.delegatedPost).second
        val token = replyToken(original)
        poster.completeReply(token, "Дякую", null)
        val updated = checkNotNull(shadow.delegatedPost).second
        val history = messages(updated)
        assertEquals(listOf("Привіт", "Дякую"), history.map { it.text.toString() })
        assertNull(history.last().senderPerson)
        assertTrue(updated.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
    }

    @Test
    fun displaysFailureWithoutAddingTheUnsentReplyToHistory() {
        assertTrue(post())
        val original = checkNotNull(shadow.delegatedPost).second
        val token = replyToken(original)
        poster.completeReply(token, "Дякую", "Не вдалося надіслати")
        val failed = checkNotNull(shadow.delegatedPost).second
        assertEquals(listOf("Привіт", "Не вдалося надіслати"), messages(failed).map { it.text.toString() })

        poster.completeReply(token, "Дякую", null)
        val retried = checkNotNull(shadow.delegatedPost).second
        assertEquals(listOf("Привіт", "Дякую"), messages(retried).map { it.text.toString() })
    }

    @Test
    fun hidesReplyActionAndSetsGroupTitleForImessageGroupChatSubtitle() {
        assertTrue(post(uid = 50, sender = "Сімʼя", subtitle = "Брат", text = "Всім привіт"))
        val groupNotif = checkNotNull(shadow.delegatedPost).second
        assertTrue(groupNotif.actions.isNullOrEmpty())
        assertTrue(groupNotif.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION))
        assertEquals("Сімʼя", groupNotif.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString())
        val msg = messages(groupNotif).single()
        assertEquals("Брат", msg.senderPerson?.name?.toString())
        assertTrue(poster.unresolvedSenders().isEmpty())
    }

    @Test
    fun cancelClearsThreadNotificationAndSummaryAcrossPosterRestart() {
        val threadId = AncsNotificationPoster.threadNotificationId(IMESSAGE, "+12025550103")
        assertTrue(post(uid = 101))
        assertTrue(manager.activeNotifications.any { it.tag == TAG && it.id == threadId })
        assertTrue(manager.activeNotifications.any { it.tag == SUMMARY && it.id == IMESSAGE.hashCode() })

        val restartedPoster = AncsNotificationPoster(context)
        restartedPoster.cancel(101)
        assertTrue(Triple(SHELL, TAG, threadId) in shadow.delegatedCancels)
        assertTrue(Triple(SHELL, SUMMARY, IMESSAGE.hashCode()) in shadow.delegatedCancels)
        assertTrue(manager.activeNotifications.isEmpty())
    }

    private fun post(
        uid: Long = 42,
        appId: String = IMESSAGE,
        name: String = "Повідомлення",
        sender: String = "+12025550103",
        text: String = "Привіт",
        subtitle: String = ""
    ) = poster.postOrUpdate(
        AncsNotificationEvent(
            AncsEventId.ADDED,
            AncsEventFlags(AncsEventFlags.NEGATIVE_ACTION),
            AncsCategoryId.SOCIAL.id,
            1,
            uid
        ),
        appId, name, sender, text, null, subtitle = subtitle
    )

    private fun replyToken(notification: Notification): String {
        val action = checkNotNull(notification.actions).single()
        val intent = checkNotNull(shadowOf(checkNotNull(action.actionIntent)).savedIntent)
        return checkNotNull(intent.identifier)
    }

    private fun postCall() = poster.postOrUpdate(
        AncsNotificationEvent(
            AncsEventId.ADDED,
            AncsEventFlags(AncsEventFlags.POSITIVE_ACTION or AncsEventFlags.NEGATIVE_ACTION),
            AncsCategoryId.INCOMING_CALL.id,
            1,
            99L
        ),
        VIBER, "Viber", "Олена", "Вхідний виклик", null
    )

    @Suppress("DEPRECATION")
    private fun messages(notification: Notification) = Notification.MessagingStyle.Message.getMessagesFromBundleArray(
        notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)
    )
}

@Implements(NotificationManager::class)
class DelegationShadow : ShadowNotificationManager() {
    var delegatedPost: Pair<Triple<String, String?, Int>, Notification>? = null
    val delegatedPosts = mutableListOf<Triple<String, String?, Int>>()
    val delegatedCancels = mutableListOf<Triple<String, String?, Int>>()
    var rejectDelegatedPost = false
    var rejectCallStyle = false

    @Implementation
    protected fun notifyAsPackage(pkg: String, tag: String?, id: Int, notification: Notification) {
        if (rejectDelegatedPost) throw SecurityException("Delegation revoked")
        if (rejectCallStyle &&
            notification.extras.getString(Notification.EXTRA_TEMPLATE) == Notification.CallStyle::class.java.name
        ) throw IllegalArgumentException("CallStyle requires a full-screen intent")
        val post = Triple(pkg, tag, id)
        delegatedPosts += post
        if (tag == TAG) delegatedPost = post to notification
        super.notify(tag, id, notification)
    }

    @Implementation
    protected fun cancelAsPackage(pkg: String, tag: String?, id: Int) {
        delegatedCancels += Triple(pkg, tag, id)
        super.cancel(tag, id)
    }
}
