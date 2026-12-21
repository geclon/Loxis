package com.gw7.netbridge.ancs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import androidx.core.content.FileProvider
import androidx.core.graphics.PathParser
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

private const val ICON_SIZE = 96

internal class AncsAppIconStore(
    private val context: Context,
    private val download: (URL, Int) -> ByteArray = ::downloadIconBytes,
    private val executor: Executor = ThreadPoolExecutor(
        2, 2, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(128),
        ThreadFactory { task -> Thread(task, "ANCS app icons").apply { isDaemon = true } }
    )
) {
    private val cacheDir = File(context.cacheDir, "ancs_icons")
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val memory = object : LinkedHashMap<String, Bitmap>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean = size > 48
    }
    private data class IconMiss(val expiresAt: Long, val transient: Boolean)

    private val negative = object : LinkedHashMap<String, IconMiss>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IconMiss>?): Boolean = size > 256
    }
    private val inFlight = mutableMapOf<String, MutableList<(Bitmap?, Boolean) -> Unit>>()

    // Called under lock so concurrent callers share the same bitmap.
    private fun memoryOrBuiltin(appId: String): Bitmap? =
        memory[appId] ?: createBuiltinIosAppIcon(appId)?.also { memory[appId] = it }

    fun getCachedIcon(appId: String): Bitmap? {
        synchronized(lock) { memoryOrBuiltin(appId) }?.let { return it }
        if (appId.isBlank() || Looper.myLooper() == mainHandler.looper) return null
        val bitmap = runCatching {
            cacheFile(appId).openRead().use { BitmapFactory.decodeStream(it) }
        }.getOrNull() ?: return null
        return bitmap.also { synchronized(lock) { memory[appId] = it } }
    }

    fun cachedIconUri(appId: String): Uri? {
        if (appId.isBlank()) return null
        val file = cacheFile(appId).baseFile
        if (!file.isFile) return null
        return FileProvider.getUriForFile(context, "${context.packageName}.appicons.fileprovider", file)
    }

    fun fetchIconAsync(appId: String, onReady: (Bitmap) -> Unit) =
        fetchIconAsync(appId, retryTransientFailure = false) { bitmap, _ -> bitmap?.let(onReady) }

    fun fetchIconAsync(appId: String, retryTransientFailure: Boolean, onResult: (Bitmap?, Boolean) -> Unit) {
        if (appId.isBlank() || appId.lowercase(Locale.ROOT) in NON_STORE_BUILTIN_BUNDLE_IDS) {
            mainHandler.post { onResult(null, false) }
            return
        }
        synchronized(lock) {
            memoryOrBuiltin(appId)?.let { bitmap ->
                mainHandler.post { onResult(bitmap, false) }
                return
            }
            val now = SystemClock.elapsedRealtime()
            negative.entries.removeAll { it.value.expiresAt <= now }
            inFlight[appId]?.let { callbacks ->
                callbacks.add(onResult)
                return
            }
            negative[appId]?.let { miss ->
                if (!retryTransientFailure || !miss.transient) {
                    mainHandler.post { onResult(null, miss.transient) }
                    return
                }
            }
            inFlight[appId] = mutableListOf(onResult)
        }
        try {
            executor.execute {
                val result = runCatching { getCachedIcon(appId) ?: downloadIcon(appId) }
                val bitmap = result.getOrNull()
                val callbacks = synchronized(lock) {
                    if (bitmap == null) {
                        val ttl = if (result.isFailure) TRANSIENT_NEGATIVE_TTL_MS else NEGATIVE_TTL_MS
                        negative[appId] = IconMiss(SystemClock.elapsedRealtime() + ttl, result.isFailure)
                    } else {
                        negative.remove(appId)
                        memory[appId] = bitmap
                    }
                    inFlight.remove(appId).orEmpty()
                }
                mainHandler.post { callbacks.forEach { it(bitmap, result.isFailure) } }
            }
        } catch (_: RejectedExecutionException) {
            val callbacks = synchronized(lock) { inFlight.remove(appId).orEmpty() }
            mainHandler.post { callbacks.forEach { it(null, true) } }
        }
    }

    fun warmDiskCacheAsync(appIds: Collection<String>) {
        val uncached = synchronized(lock) {
            appIds.distinct().filter { id ->
                id.isNotBlank() && id.lowercase(Locale.ROOT) !in NON_STORE_BUILTIN_BUNDLE_IDS &&
                    memoryOrBuiltin(id) == null
            }
        }
        if (uncached.isEmpty()) return
        try {
            executor.execute { uncached.forEach { getCachedIcon(it) } }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun downloadIcon(appId: String): Bitmap? {
        val artwork = lookupUrls(appId).firstNotNullOfOrNull { lookupUrl ->
            val json = download(lookupUrl, 1024 * 1024).toString(Charsets.UTF_8)
            extractItunesArtworkUrl(json)
        } ?: return null
        val url = URL(artwork)
        if (url.protocol != "https") return null
        val bytes = download(url, 512 * 1024)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..1024 || bounds.outHeight !in 1..1024) return null
        val source = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val bitmap = roundIcon(source)
        runCatching { writeIcon(appId, bitmap) }
        return bitmap
    }

    private fun cacheFile(appId: String): AtomicFile {
        val hash = MessageDigest.getInstance("SHA-256").digest(appId.encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return AtomicFile(File(cacheDir, "$hash.png"))
    }

    private fun writeIcon(appId: String, bitmap: Bitmap) {
        val file = cacheFile(appId)
        val output = file.startWrite()
        try {
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException()
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun roundIcon(source: Bitmap): Bitmap {
        val size = ICON_SIZE.toFloat()
        val scale = size / minOf(source.width, source.height)
        val transform = Matrix().apply {
            setScale(scale, scale)
            postTranslate((size - source.width * scale) / 2, (size - source.height * scale) / 2)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                .apply { setLocalMatrix(transform) }
        }
        val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawRoundRect(0f, 0f, size, size, 22f, 22f, paint)
        return bitmap
    }

    companion object {
        private const val TRANSIENT_NEGATIVE_TTL_MS = 5 * 60 * 1000L
        private const val NEGATIVE_TTL_MS = 6 * 60 * 60 * 1000L
        private val NON_STORE_BUILTIN_BUNDLE_IDS = setOf("com.apple.mobilesafari")
        private var instance: AncsAppIconStore? = null

        @Synchronized
        fun get(context: Context): AncsAppIconStore =
            instance ?: AncsAppIconStore(context.applicationContext).also { instance = it }
    }
}

private fun downloadIconBytes(url: URL, maxBytes: Int): ByteArray {
    val connection = url.openConnection() as HttpURLConnection
    connection.connectTimeout = 2500
    connection.readTimeout = 2500
    connection.instanceFollowRedirects = false
    try {
        if (connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException()
        return connection.inputStream.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var count = input.read(buffer)
            while (count != -1) {
                if (count > maxBytes - output.size()) throw IOException()
                output.write(buffer, 0, count)
                count = input.read(buffer)
            }
            output.toByteArray()
        }
    } finally {
        connection.disconnect()
    }
}

internal fun lookupCountries(deviceCountry: String = Locale.getDefault().country): List<String> =
    listOf(deviceCountry.lowercase(Locale.ROOT)).filter { it.isNotEmpty() && it != "us" }

internal fun lookupUrls(appId: String, deviceCountry: String = Locale.getDefault().country): List<URL> {
    val bundleId = URLEncoder.encode(appId, Charsets.UTF_8.name())
    val base = "https://itunes.apple.com/lookup?bundleId=$bundleId"
    return listOf(URL(base)) + lookupCountries(deviceCountry).map { URL("$base&country=$it") }
}

internal fun createBuiltinIosAppIcon(appId: String): Bitmap? {
    val id = appId.lowercase(Locale.ROOT)
    val background = when (id) {
        "com.apple.preferences" -> "#A6ABB2"
        "com.apple.mobilesms", "com.apple.mobilephone", "com.apple.facetime" -> "#35C759"
        "com.apple.mobiletimer" -> "#161619"
        "com.apple.mobilemail", "com.apple.appstore", "com.apple.weather" -> "#1487ED"
        "com.apple.passbook" -> "#29292C"
        "com.apple.shortcuts" -> "#242B49"
        "com.apple.mobilecal", "com.apple.reminders", "com.apple.health", "com.apple.home",
        "com.apple.mobileslideshow", "com.apple.findmy", "com.apple.mobilenotes" -> "#FAFAFA"
        else -> return null
    }
    val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.scale(ICON_SIZE / 24f, ICON_SIZE / 24f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor(background)
        strokeCap = Paint.Cap.ROUND
    }
    canvas.drawRoundRect(0f, 0f, 24f, 24f, 5.5f, 5.5f, paint)

    fun path(data: String, color: Int) {
        paint.color = color
        canvas.drawPath(PathParser.createPathFromPathData(data)!!, paint)
    }
    fun circle(x: Float, y: Float, radius: Float, color: Int) {
        paint.color = color
        canvas.drawCircle(x, y, radius, paint)
    }
    fun line(x: Float, y: Float, endX: Float, endY: Float, width: Float, color: Int) {
        paint.color = color
        paint.strokeWidth = width
        canvas.drawLine(x, y, endX, endY, paint)
    }
    val white = Color.WHITE
    val dark = Color.rgb(63, 68, 76)
    val blue = Color.rgb(40, 151, 244)
    val red = Color.rgb(244, 71, 88)
    val gold = Color.rgb(255, 185, 38)
    when (id) {
        "com.apple.preferences" -> {
            repeat(12) {
                line(12f, 3.3f, 12f, 6f, 2f, dark)
                canvas.rotate(30f, 12f, 12f)
            }
            circle(12f, 12f, 7.6f, dark)
            circle(12f, 12f, 5.2f, Color.LTGRAY)
            circle(12f, 12f, 3.6f, dark)
        }
        "com.apple.mobilesms" ->
            path("M12,5 C23,5 23,18 12,18 Q10,18 9,17.8 L5,20 L6,16 Q3,14 3,11.5 Q3,5 12,5Z", white)
        "com.apple.mobilephone" ->
            path("M6,4 Q4,4 4,7 C4,14 12,20 17,20 Q20,20 20,17 L16,14 L14,16 Q10,14 8,10 L10,8 L7,4Z", white)
        "com.apple.facetime" -> {
            paint.color = white
            canvas.drawRoundRect(3f, 7f, 15f, 17f, 2.5f, 2.5f, paint)
            path("M16,10 L21,7 L21,17 L16,14Z", white)
        }
        "com.apple.mobiletimer" -> {
            circle(12f, 12f, 10f, white)
            repeat(12) {
                line(12f, 3.4f, 12f, 4.3f, 0.6f, dark)
                canvas.rotate(30f, 12f, 12f)
            }
            line(12f, 12f, 8f, 9f, 1.2f, dark)
            line(12f, 12f, 17f, 7f, 0.9f, dark)
            line(12f, 12f, 12f, 19f, 0.45f, red)
        }
        "com.apple.mobilemail" -> {
            path("M3,6 H21 V18 H3Z", white)
            line(3f, 7f, 12f, 13f, 0.9f, blue)
            line(12f, 13f, 21f, 7f, 0.9f, blue)
        }
        "com.apple.mobilecal" -> {
            line(5f, 5.5f, 19f, 5.5f, 3f, red)
            for (row in 0..1) for (column in 0..2) {
                circle(6.5f + column * 5.5f, 11f + row * 5.5f, 1.35f, dark)
            }
        }
        "com.apple.reminders" -> listOf(blue, red, gold).forEachIndexed { index, color ->
            val y = 6f + index * 6f
            circle(5f, y, 1.6f, color)
            line(9f, y, 20f, y, 0.8f, Color.LTGRAY)
        }
        "com.apple.health" ->
            path("M12,20 C9,17 3,13 3,9 C3,4 9,3 12,7 C15,3 21,4 21,9 C21,13 15,18 12,20Z", red)
        "com.apple.passbook" -> {
            paint.color = white
            canvas.drawRoundRect(3f, 6f, 21f, 18f, 2f, 2f, paint)
            path("M3,9 H21 V11.5 H3Z", dark)
            line(6f, 15f, 8f, 15f, 2f, gold)
        }
        "com.apple.home" -> path("M2,12 L12,3 L22,12 H19 V20 H14 V14 H10 V20 H5 V12Z", gold)
        "com.apple.weather" -> {
            circle(15.5f, 8.5f, 4.5f, gold)
            path("M6,18 C1,18 2,12 6,12 C6,6 15,6 16,12 C21,11 22,18 17,18Z", white)
        }
        "com.apple.mobileslideshow" -> {
            paint.color = Color.rgb(98, 170, 192)
            canvas.drawRoundRect(3f, 4f, 21f, 20f, 2f, 2f, paint)
            circle(16f, 8.5f, 2f, gold)
            path("M4,18 L10,10 L14,15 L16,13 L20,18Z", white)
        }
        "com.apple.findmy" -> {
            circle(12f, 12f, 9f, Color.rgb(219, 234, 233))
            path("M12,20 Q5.5,13 5.5,10 A6.5,6.5 0,0 1,18.5 10 Q18.5,13 12,20Z", dark)
            circle(12f, 10f, 2.3f, white)
        }
        "com.apple.appstore" -> {
            path("M5,9 H19 L20,20 H4Z", white)
            path("M8,9 V8 A4,4 0,0 1,16 8 V9 H14 V8 A2,2 0,0 0,10 8 V9Z", white)
        }
        "com.apple.mobilenotes" -> {
            path("M0,6 Q0,0 6,0 H18 Q24,0 24,6 V7 H0Z", gold)
            for (y in listOf(11f, 15f, 19f)) line(3f, y, 21f, y, 0.45f, Color.LTGRAY)
        }
        "com.apple.shortcuts" -> {
            path("M14,2 L5,14 H11 L10,22 L19,10 H13Z", white)
        }
    }
    return bitmap
}

internal fun createMonogramIcon(appName: String, appId: String): Bitmap {
    val label = appName.trim().ifBlank { appId.substringAfterLast('.') }.ifBlank { "iPhone" }
    val letter = label.substring(0, label.offsetByCodePoints(0, 1)).uppercase(Locale.ROOT)
    val hue = Math.floorMod(appId.ifBlank { label }.hashCode(), 360).toFloat()
    val center = ICON_SIZE / 2f
    val bitmap = Bitmap.createBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.HSVToColor(floatArrayOf(hue, 0.7f, 0.52f))
    }
    canvas.drawCircle(center, center, center, paint)
    paint.apply {
        color = Color.WHITE
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        textAlign = Paint.Align.CENTER
        textSize = center
    }
    canvas.drawText(letter, center, center - (paint.ascent() + paint.descent()) / 2, paint)
    return bitmap
}
