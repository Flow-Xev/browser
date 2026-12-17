package com.bansify.browser.browser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Standard browser favicon cache (memory + disk) keyed by normalized hostname so tabs,
 * restored sessions, bookmarks, and Home screen shortcuts always render crisp real favicons
 * without artificial padding or distorted crops.
 */
object FaviconCache {

    private val cache = object : LruCache<String, Bitmap>(256) {}
    private val inFlight = Collections.synchronizedSet(mutableSetOf<String>())
    private val failedUntilMs = ConcurrentHashMap<String, Long>()
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile
    private var appCacheDir: File? = null

    fun init(context: Context) {
        if (appCacheDir == null) {
            appCacheDir = File(context.applicationContext.cacheDir, "favicons").apply {
                if (!exists()) mkdirs()
            }
        }
    }

    fun hostKey(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val clean = url.trim()
        if (clean.startsWith("bansify://") || clean.startsWith("about:")) return ""
        return runCatching {
            val withScheme = if (clean.contains("://")) clean else "https://$clean"
            Uri.parse(withScheme).host?.lowercase()?.removePrefix("www.").orEmpty()
        }.getOrDefault("")
    }

    private fun canonicalFaviconLookupHost(hostKey: String): String =
        when (hostKey) {
            "m.youtube.com", "youtu.be" -> "youtube.com"
            "m.facebook.com" -> "facebook.com"
            "mobile.twitter.com", "mobile.x.com" -> "x.com"
            else -> hostKey
        }

    fun get(url: String?): Bitmap? {
        val key = hostKey(url)
        if (key.isEmpty()) return null
        return synchronized(cache) { cache.get(key) }?.takeIf { !it.isRecycled }
    }

    fun put(url: String?, bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val key = hostKey(url)
        if (key.isEmpty()) return
        val prepared = trimExcessPadding(bitmap)
        synchronized(cache) {
            cache.put(key, prepared)
        }
        failedUntilMs.remove(key)
        _revision.update { it + 1 }
    }

    private fun isPrivateOrLocalHost(host: String): Boolean {
        val h = host.trim().lowercase().trimEnd('.')
        if (h.isBlank() || !h.contains('.')) return true
        if (h == "localhost" ||
            h.endsWith(".localhost") ||
            h.endsWith(".local") ||
            h.endsWith(".lan") ||
            h.endsWith(".internal") ||
            h.endsWith(".home") ||
            h.endsWith(".arpa")
        ) {
            return true
        }
        if (h.startsWith("[") || h.contains(':')) return true // IPv6 literal
        val ipv4Parts = h.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { part -> part.toIntOrNull()?.let { it in 0..255 } == true }) {
            val a = ipv4Parts[0].toInt()
            val b = ipv4Parts[1].toInt()
            return a == 10 ||
                a == 127 ||
                a == 0 ||
                (a == 169 && b == 254) ||
                (a == 192 && b == 168) ||
                (a == 172 && b in 16..31) ||
                (a == 100 && b in 64..127)
        }
        return false
    }

    private const val MAX_FAVICON_BYTES = 512 * 1024
    private const val MAX_FAVICON_REDIRECTS = 4
    private const val MAX_FAVICON_DIM_PX = 192
    private const val FAILED_COOLDOWN_MS = 5 * 60 * 1000L

    suspend fun loadOrFetch(
        url: String?,
        explicitIconUrl: String? = null,
        context: Context? = null
    ): Bitmap? {
        if (context != null) init(context)
        val key = hostKey(url)
        if (key.isEmpty()) return null
        get(url)?.let { return it }

        val retryAfter = failedUntilMs[key]
        if (retryAfter != null && System.currentTimeMillis() < retryAfter) {
            return null
        }

        if (!inFlight.add(key)) return null

        return try {
            withContext(Dispatchers.IO) {
                readFromDisk(key)?.let { diskBmp ->
                    val prepared = trimExcessPadding(diskBmp)
                    synchronized(cache) { cache.put(key, prepared) }
                    _revision.update { it + 1 }
                    return@withContext prepared
                }

                val parsedScheme = runCatching {
                    val trimmed = url?.trim().orEmpty()
                    val withScheme = if (trimmed.contains("://")) trimmed else "https://$trimmed"
                    Uri.parse(withScheme).scheme?.lowercase()
                }.getOrNull()?.takeIf { it == "http" || it == "https" } ?: "https"

                val originIsPrivate = isPrivateOrLocalHost(key)
                val lookupHost = canonicalFaviconLookupHost(key)
                val encodedSiteUrl = Uri.encode("$parsedScheme://$lookupHost")
                val encodedHost = Uri.encode(lookupHost)

                val candidates = buildList {
                    if (!explicitIconUrl.isNullOrBlank() &&
                        (explicitIconUrl.startsWith("https://", ignoreCase = true) ||
                            explicitIconUrl.startsWith("http://", ignoreCase = true))
                    ) {
                        val explicitHost = runCatching { Uri.parse(explicitIconUrl).host }.getOrNull().orEmpty()
                        if (originIsPrivate || !isPrivateOrLocalHost(explicitHost)) {
                            add(explicitIconUrl)
                        }
                    }

                    if (!originIsPrivate) {
                        add("https://t2.gstatic.com/faviconV2?client=SOCIAL&type=FAVICON&fallback_opts=TYPE,SIZE,URL&url=$encodedSiteUrl&size=128")
                        add("https://icons.duckduckgo.com/ip3/$encodedHost.ico")
                        add("https://$lookupHost/apple-touch-icon.png")
                        add("$parsedScheme://$lookupHost/favicon.ico")
                        add("https://www.$lookupHost/favicon.ico")
                        add("https://www.google.com/s2/favicons?domain=$encodedHost&sz=128")
                    } else {
                        add("$parsedScheme://$key/favicon.ico")
                        add("https://$key/apple-touch-icon.png")
                    }
                }

                for (candidate in candidates) {
                    val bmp = downloadBitmap(candidate, allowPrivateTargets = originIsPrivate)
                    if (bmp != null) {
                        val prepared = trimExcessPadding(bmp)
                        synchronized(cache) { cache.put(key, prepared) }
                        writeToDisk(key, prepared)
                        failedUntilMs.remove(key)
                        _revision.update { it + 1 }
                        return@withContext prepared
                    }
                }
                failedUntilMs[key] = System.currentTimeMillis() + FAILED_COOLDOWN_MS
                null
            }
        } finally {
            inFlight.remove(key)
        }
    }

    private fun diskFileFor(hostKey: String): File? {
        val dir = appCacheDir ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("v2_$hostKey".toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$digest.png")
    }

    private fun readFromDisk(hostKey: String): Bitmap? = runCatching {
        val file = diskFileFor(hostKey) ?: return null
        if (!file.exists() || file.length() <= 0L) return null
        BitmapFactory.decodeFile(file.absolutePath)?.takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
    }.getOrNull()

    private fun writeToDisk(hostKey: String, bitmap: Bitmap) {
        runCatching {
            val file = diskFileFor(hostKey) ?: return
            file.outputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
        }
    }

    /**
     * Trims excessive transparent OR uniform-solid-color padding around square favicons
     * (such as Google's `G` centered inside a large white square) while preserving a clean
     * square aspect ratio and never slicing non-square/edge-to-edge logos.
     */
    private fun trimExcessPadding(src: Bitmap): Bitmap {
        if (src.isRecycled || src.width < 16 || src.height < 16) return src
        return runCatching {
            val w = src.width
            val h = src.height
            val bgPixel = src.getPixel(0, 0)
            val bgAlpha = Color.alpha(bgPixel)
            val cornersMatch = listOf(
                src.getPixel(w - 1, 0),
                src.getPixel(0, h - 1),
                src.getPixel(w - 1, h - 1)
            ).all { p ->
                if (bgAlpha < 20) Color.alpha(p) < 20
                else Color.alpha(p) > 235 && pixelsClose(bgPixel, p, 14)
            }
            if (!cornersMatch) return@runCatching src

            var minX = w
            var minY = h
            var maxX = -1
            var maxY = -1
            val row = IntArray(w)

            for (y in 0 until h) {
                src.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) {
                    val p = row[x]
                    val isContent = if (bgAlpha < 20) {
                        Color.alpha(p) > 24
                    } else {
                        !pixelsClose(bgPixel, p, 18)
                    }
                    if (isContent) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }

            if (maxX <= minX || maxY <= minY) return@runCatching src
            val cropW = maxX - minX + 1
            val cropH = maxY - minY + 1
            if (cropW < 10 || cropH < 10) return@runCatching src
            // Only trim when there is meaningful (>14%) empty border around the emblem.
            if (cropW >= w * 0.86f && cropH >= h * 0.86f) return@runCatching src

            val baseSide = maxOf(cropW, cropH)
            val smallPad = if (bgAlpha < 20) 0 else (baseSide * 0.08f).toInt()
            val side = (baseSide + smallPad * 2).coerceAtMost(minOf(w, h))
            val centerX = (minX + maxX) / 2
            val centerY = (minY + maxY) / 2
            val left = (centerX - side / 2).coerceIn(0, (w - side).coerceAtLeast(0))
            val top = (centerY - side / 2).coerceIn(0, (h - side).coerceAtLeast(0))
            val clampedSide = minOf(side, w - left, h - top)
            if (clampedSide < 10) return@runCatching src
            Bitmap.createBitmap(src, left, top, clampedSide, clampedSide)
        }.getOrDefault(src)
    }

    private fun pixelsClose(a: Int, b: Int, tolerance: Int): Boolean {
        return abs(Color.alpha(a) - Color.alpha(b)) <= tolerance &&
            abs(Color.red(a) - Color.red(b)) <= tolerance &&
            abs(Color.green(a) - Color.green(b)) <= tolerance &&
            abs(Color.blue(a) - Color.blue(b)) <= tolerance
    }

    private fun downloadBitmap(iconUrl: String, allowPrivateTargets: Boolean): Bitmap? = runCatching {
        var currentUrl = iconUrl
        var redirects = 0
        while (redirects <= MAX_FAVICON_REDIRECTS) {
            val parsed = URL(currentUrl)
            val protocol = parsed.protocol.lowercase()
            if (protocol != "http" && protocol != "https") return null
            if (!allowPrivateTargets && isPrivateOrLocalHost(parsed.host.orEmpty())) return null

            val conn = (parsed.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_500
                readTimeout = 4_500
                instanceFollowRedirects = false
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                )
                setRequestProperty("Accept", "image/png,image/webp,image/*,*/*;q=0.8")
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")?.trim().orEmpty()
                    if (location.isBlank() || redirects >= MAX_FAVICON_REDIRECTS) return null
                    currentUrl = URL(parsed, location).toString()
                    redirects++
                    continue
                }
                if (code !in 200..299) return null
                val contentLength = conn.contentLengthLong
                if (contentLength > MAX_FAVICON_BYTES) return null

                val bytes = readBoundedBytes(conn.inputStream, MAX_FAVICON_BYTES) ?: return null
                return decodeBoundedBitmap(bytes, MAX_FAVICON_DIM_PX)
            } finally {
                conn.disconnect()
            }
        }
        null
    }.getOrNull()

    private fun readBoundedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray? {
        stream.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
            return out.toByteArray().takeIf { it.isNotEmpty() }
        }
    }

    private fun decodeBoundedBitmap(bytes: ByteArray, maxDimPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while ((bounds.outWidth / sample) > maxDimPx * 2 || (bounds.outHeight / sample) > maxDimPx * 2) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }
}
