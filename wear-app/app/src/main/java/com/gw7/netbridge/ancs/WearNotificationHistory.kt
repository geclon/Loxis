package com.gw7.netbridge.ancs

import android.content.Context
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Metadata on the watch only. No cloud sync, notification contents, restored action handles
 * or default opt-in. All peers share one encrypted slot; only its consented owner may read.
 * Callers pass the selected bonded iPhone, not an address supplied by an untrusted intent.
 */
internal object WearNotificationHistory {
    private val version = MutableStateFlow(0L)
    val changes = version.asStateFlow()
    private var ledger: HistoryLedger? = null

    @Synchronized private fun acquire(context: Context): HistoryLedger? {
        val app = context.applicationContext
        if (app.getSystemService(UserManager::class.java)?.isUserUnlocked != true) return null
        return ledger ?: HistoryLedger(
            backend = SealedHistoryFile(app),
            now = System::currentTimeMillis,
            elapsed = SystemClock::elapsedRealtime,
            boot = { Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1) },
            onExpiry = { HistoryExpiryScheduler.schedule(app, it) },
            onChanged = { version.value = version.value + 1L }
        ).also { ledger = it }
    }

    fun snapshot(context: Context, peer: String): HistorySnapshot =
        acquire(context)?.snapshot(peer) ?: HistorySnapshot(available = false)
    fun selectedPeer(context: Context): String? = acquire(context)?.selectedPeer()
    fun isEnabled(context: Context, peer: String): Boolean = acquire(context)?.isEnabled(peer) == true
    fun consentToken(context: Context, peer: String): String? = acquire(context)?.consentToken(peer)
    fun setEnabled(context: Context, peer: String, enabled: Boolean): Boolean =
        acquire(context)?.setEnabled(peer, enabled) == true
    fun clear(context: Context, peer: String): Boolean = acquire(context)?.clear(peer) == true
    fun forget(context: Context, peer: String): Boolean = acquire(context)?.forget(peer) == true
    fun selectPeer(context: Context, peer: String?): Boolean = acquire(context)?.selectPeer(peer) == true
    fun record(context: Context, peer: String, eventId: String, appId: String, category: Int,
               receivedAtMillis: Long, flags: Int = 0, consentToken: String? = null): Boolean =
        acquire(context)?.record(peer, eventId, appId, category, receivedAtMillis, flags, consentToken) == true
    fun remove(context: Context, peer: String, eventId: String): Boolean =
        acquire(context)?.remove(peer, eventId) == true
    fun prunePolicy(context: Context, peer: String, allow: (String, Int, Int) -> Boolean): Boolean =
        acquire(context)?.prunePolicy(peer, allow) == true
    fun reconcile(context: Context) { acquire(context)?.reconcile() }
}

/** The Android Keystore owns this app-private AES key; backups exclude both key and file. */
private class SealedHistoryFile(private val context: Context) : HistoryBackend {
    private val path: File get() = File(context.noBackupFilesDir, "watch-notification-history.bin")
    private val file: AtomicFile get() = AtomicFile(path)
    private fun keyStore(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun existing(): SecretKey? = keyStore().getKey(ALIAS, null) as? SecretKey
    private fun keyForWrite(): SecretKey = existing() ?: KeyGenerator.getInstance(
        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
    ).run {
        init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        generateKey()
    }

    private fun envelope(): ByteArray? {
        val input = try { file.openRead() } catch (e: FileNotFoundException) {
            if (path.exists() || File(path.path + ".bak").exists()) throw e
            return null
        }
        return input.use {
            val size = it.channel.size()
            require(size in MIN_SIZE.toLong()..(HistoryLedger.MAX_BYTES + MIN_SIZE).toLong())
            val bytes = ByteArray(size.toInt())
            java.io.DataInputStream(it).readFully(bytes)
            bytes
        }
    }

    override fun read(): ByteArray? {
        val sealed = envelope() ?: return null
        require(sealed[0] == VERSION)
        // Never generate a replacement key when reading a lost/corrupt state.
        val key = checkNotNull(existing())
        return Cipher.getInstance(TRANSFORMATION).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 1, IV))
            updateAAD(AAD)
            doFinal(sealed, 1 + IV, sealed.size - 1 - IV)
        }
    }

    override fun write(plaintext: ByteArray) {
        require(plaintext.size <= HistoryLedger.MAX_BYTES)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, keyForWrite())
            updateAAD(AAD)
        }
        val iv = cipher.iv
        check(iv.size == IV)
        val sealed = byteArrayOf(VERSION) + iv + cipher.doFinal(plaintext)
        val atomic = file
        val stream = atomic.startWrite()
        try {
            stream.write(sealed)
            stream.fd.sync()
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            atomic.failWrite(stream)
            throw e
        }
        // Framework AtomicFile can log rename failure instead of throwing.
        check(envelope()?.contentEquals(sealed) == true)
    }

    override fun erase() {
        // Even if one independent operation fails, try the other before signalling failure.
        var failure: Exception? = null
        try {
            val ks = keyStore()
            if (ks.containsAlias(ALIAS)) ks.deleteEntry(ALIAS)
        } catch (e: Exception) { failure = e }
        try {
            file.delete()
            check(!path.exists() && !File(path.path + ".bak").exists() && !File(path.path + ".new").exists())
        } catch (e: Exception) { if (failure == null) failure = e }
        failure?.let { throw it }
    }

    private companion object {
        const val ALIAS = "loxis.watch.notification-history.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val VERSION: Byte = 1
        const val IV = 12
        const val MIN_SIZE = 1 + IV + 16
        val AAD = "loxis.wear.notification-history:1".toByteArray(Charsets.US_ASCII)
    }
}
