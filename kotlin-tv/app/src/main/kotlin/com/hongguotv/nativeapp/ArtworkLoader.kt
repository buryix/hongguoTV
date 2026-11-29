// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 封面加载协调：在列表界面中加载并展示图片。

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import com.aliyun.libheif.HeifNative
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.ref.WeakReference
import java.util.PriorityQueue
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Page-owned artwork requests. Public methods are called on the UI thread; decoding stays on
 * workers.
 */
class ArtworkLoader(context: Context) {
    companion object {
        const val PRIORITY_FOCUSED = 0
        const val PRIORITY_VISIBLE = 1
        const val PRIORITY_PREFETCH = 2
        private const val MAX_PENDING = 24
        private const val MAX_BYTES = 4 * 1024 * 1024
        private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")
        private val HEIF_LOCK = Any()

        private fun u16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

        private fun u32(bytes: ByteArray, offset: Int): Long =
            ((bytes[offset].toLong() and 0xFFL) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFFL) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFFL) shl 8) or
                (bytes[offset + 3].toLong() and 0xFFL)

        private inline fun scanBoxes(bytes: ByteArray, start: Int, end: Int, block: (String, Int, Int) -> Unit) {
            var pos = start
            while (pos + 8 <= end) {
                var size = u32(bytes, pos)
                val type = fourcc(bytes, pos + 4)
                var header = 8
                if (size == 1L) {
                    if (pos + 16 > end) break
                    val hi = u32(bytes, pos + 8)
                    val lo = u32(bytes, pos + 12)
                    if (hi != 0L) break
                    size = lo
                    header = 16
                } else if (size == 0L) {
                    size = (end - pos).toLong()
                }
                if (size < header || pos + size > end) break
                block(type, pos + header, (pos + size).toInt())
                pos = (pos + size).toInt()
            }
        }

        /**
         * Parses primary HEIF/HEIC dimensions in pure Kotlin (`meta` -> `pitm`/`iprp`/`ipco`/`ipma`)
         * so we never invoke `HeifNative.getInfo` (whose JNI leaks `GetByteArrayElements` on success).
         */
        internal fun parseHeifDimensions(bytes: ByteArray): Pair<Int, Int>? {
            var primaryId: Long? = null
            val ispeProps = mutableMapOf<Int, Pair<Int, Int>>()
            val irotProps = mutableMapOf<Int, Int>()
            val itemProps = mutableMapOf<Long, List<Int>>()
            scanBoxes(bytes, 0, bytes.size) { type, start, end ->
                if (type == "meta" && start + 4 <= end) {
                    scanBoxes(bytes, start + 4, end) { metaType, mStart, mEnd ->
                        when (metaType) {
                            "pitm" -> if (mStart + 6 <= mEnd) {
                                val version = bytes[mStart].toInt() and 0xFF
                                primaryId = if (version == 0) u16(bytes, mStart + 4).toLong()
                                else if (mStart + 8 <= mEnd) u32(bytes, mStart + 4) else null
                            }
                            "iprp" -> scanBoxes(bytes, mStart, mEnd) { iprpType, pStart, pEnd ->
                                when (iprpType) {
                                    "ipco" -> {
                                        var propIndex = 1
                                        scanBoxes(bytes, pStart, pEnd) { propType, bStart, bEnd ->
                                            if (propType == "ispe" && bStart + 12 <= bEnd) {
                                                val w = u32(bytes, bStart + 4)
                                                val h = u32(bytes, bStart + 8)
                                                if (w in 1L..32768L && h in 1L..32768L) {
                                                    ispeProps[propIndex] = w.toInt() to h.toInt()
                                                }
                                            } else if (propType == "irot" && bStart < bEnd) {
                                                irotProps[propIndex] = bytes[bStart].toInt() and 0x03
                                            }
                                            propIndex++
                                        }
                                    }
                                    "ipma" -> if (pStart + 8 <= pEnd) {
                                        val version = bytes[pStart].toInt() and 0xFF
                                        val flags = ((bytes[pStart + 1].toInt() and 0xFF) shl 16) or u16(bytes, pStart + 2)
                                        val entryCount = u32(bytes, pStart + 4).toInt().coerceAtMost(256)
                                        var off = pStart + 8
                                        val wideIndex = (flags and 1) != 0
                                        for (e in 0 until entryCount) {
                                            val itemId = if (version < 1) {
                                                if (off + 2 > pEnd) break
                                                u16(bytes, off).toLong().also { off += 2 }
                                            } else {
                                                if (off + 4 > pEnd) break
                                                u32(bytes, off).also { off += 4 }
                                            }
                                            if (off >= pEnd) break
                                            val assocCount = bytes[off++].toInt() and 0xFF
                                            val indices = ArrayList<Int>(assocCount)
                                            for (a in 0 until assocCount) {
                                                if (wideIndex) {
                                                    if (off + 2 > pEnd) break
                                                    indices += u16(bytes, off) and 0x7FFF
                                                    off += 2
                                                } else {
                                                    if (off >= pEnd) break
                                                    indices += bytes[off++].toInt() and 0x7F
                                                }
                                            }
                                            itemProps[itemId] = indices
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val linked = primaryId?.let { itemProps[it] }.orEmpty()
            val dims = linked.firstNotNullOfOrNull { ispeProps[it] } ?: ispeProps.values.firstOrNull() ?: return null
            val rot = linked.firstNotNullOfOrNull { irotProps[it] } ?: 0
            return if (rot == 1 || rot == 3) dims.second to dims.first else dims
        }

        private fun fourcc(bytes: ByteArray, offset: Int): String =
            String(bytes, offset, 4, Charsets.US_ASCII)

        private fun isHeifContainer(bytes: ByteArray): Boolean {
            if (bytes.size < 16) return false
            if (fourcc(bytes, 4) != "ftyp") return false
            val boxSize =
                ((bytes[0].toInt() and 0xFF) shl 24) or
                    ((bytes[1].toInt() and 0xFF) shl 16) or
                    ((bytes[2].toInt() and 0xFF) shl 8) or
                    (bytes[3].toInt() and 0xFF)
            val limit = min(bytes.size, if (boxSize in 16..256) boxSize else 64)
            if (fourcc(bytes, 8) in HEIF_BRANDS) return true
            var pos = 16
            while (pos + 4 <= limit) {
                if (fourcc(bytes, pos) in HEIF_BRANDS) return true
                pos += 4
            }
            return false
        }
    }

    private data class Key(
        val url: String,
        val width: Int,
        val height: Int,
        val crop: Boolean = false,
    )

    private class Binding(
        view: ImageView,
        val owner: Long,
        val url: String,
        var priority: Int,
        val width: Int,
        val height: Int,
    ) {
        val view = WeakReference(view)
        var key: Key? = null
        var applied: Key? = null
        var failed: Key? = null
        lateinit var layout: View.OnLayoutChangeListener
        lateinit var attach: View.OnAttachStateChangeListener
    }

    private class Job(val key: Key, val owner: Long, var priority: Int, val order: Long) {
        val listeners = linkedSetOf<Binding>()
        @Volatile var cancelled = false
        @Volatile var call: Call? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val lowRam =
        (context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.isLowRamDevice ==
            true
    private val cacheBytes = (if (lowRam) 4 else 8) * 1024 * 1024
    private val cache =
        object : LruCache<Key, Bitmap>(cacheBytes) {
            override fun sizeOf(key: Key, value: Bitmap) = value.allocationByteCount
        }
    private val disk = ArtworkCache(File(context.applicationContext.cacheDir, "artwork-v1"))
    // This client owns its dispatcher and pool; cancelling artwork never cancels video or catalog
    // calls.
    private val http =
        OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    private val workers =
        Executors.newFixedThreadPool(if (lowRam) 1 else 2) { runnable ->
            Thread(runnable, "hongguotv-artwork").apply { priority = Thread.NORM_PRIORITY - 1 }
        }
    private val signal = Object()
    private val pending = PriorityQueue<Job>(11, compareBy<Job> { it.priority }.thenBy { it.order })
    private val jobs = mutableMapOf<Key, Job>()
    private val bindings = WeakHashMap<ImageView, Binding>()
    private var owner = 0L
    private var order = 0L
    @Volatile private var closed = false

    init {
        repeat(if (lowRam) 1 else 2) { workers.execute(::work) }
    }

    /**
     * Size defaults to the laid-out content bounds, including the detail page's portrait artwork.
     */
    fun load(
        view: ImageView,
        url: String,
        priority: Int = PRIORITY_VISIBLE,
        widthPx: Int = 0,
        heightPx: Int = 0,
    ) {
        if (closed) return
        val previous = bindings[view]
        if (
            previous != null &&
                previous.owner == owner &&
                previous.url == url &&
                previous.width == widthPx &&
                previous.height == heightPx
        ) {
            previous.priority = priority.coerceIn(PRIORITY_FOCUSED, PRIORITY_PREFETCH)
            previous.failed = null
            request(previous)
            return
        }
        if (previous != null) unbind(previous)
        view.setImageDrawable(null)
        if (url.isBlank()) return
        val binding =
            Binding(
                view,
                owner,
                url,
                priority.coerceIn(PRIORITY_FOCUSED, PRIORITY_PREFETCH),
                widthPx,
                heightPx,
            )
        binding.layout =
            View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> request(binding) }
        binding.attach =
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    request(binding)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    unbind(binding)
                }
            }
        bindings[view] = binding
        view.addOnLayoutChangeListener(binding.layout)
        view.addOnAttachStateChangeListener(binding.attach)
        request(binding)
    }

    private fun request(binding: Binding) {
        val view = binding.view.get() ?: return
        if (closed || binding.owner != owner || bindings[view] !== binding) return
        val width =
            if (binding.width > 0) binding.width
            else view.width - view.paddingLeft - view.paddingRight
        val height =
            if (binding.height > 0) binding.height
            else view.height - view.paddingTop - view.paddingBottom
        if (width <= 0 || height <= 0) return
        // A malformed layout cannot ask an old TV to allocate a full-screen, multi-megapixel
        // thumbnail.
        val scale = min(1.0, 1024.0 / max(width, height))
        val crop = view.scaleType == ImageView.ScaleType.CENTER_CROP
        val key =
            Key(
                binding.url,
                max(1, (width * scale).toInt()),
                max(1, (height * scale).toInt()),
                crop,
            )
        if (binding.key != key) {
            detachJob(binding)
            binding.key = key
            binding.failed = null
        }
        if (binding.applied == key || binding.failed == key) return
        cache.get(key)?.let { bitmap ->
            view.setImageBitmap(bitmap)
            binding.applied = key
            return
        }
        var cancelled: Job? = null
        synchronized(signal) {
            jobs[key]?.let { job ->
                job.listeners += binding
                if (binding.priority < job.priority) {
                    val queued = pending.remove(job)
                    job.priority = binding.priority
                    if (queued) pending.add(job)
                }
                return
            }
            if (pending.size >= MAX_PENDING) {
                val worst =
                    pending.maxWithOrNull(compareBy<Job> { it.priority }.thenBy { -it.order })!!
                if (worst.priority < binding.priority) return
                cancelLocked(worst)
                cancelled = worst
            }
            val job = Job(key, owner, binding.priority, ++order)
            job.listeners += binding
            jobs[key] = job
            pending += job
            signal.notifyAll()
        }
        cancelled?.call?.cancel()
    }

    private fun cancelLocked(job: Job) {
        job.cancelled = true
        pending.remove(job)
        if (jobs[job.key] === job) jobs.remove(job.key)
        job.listeners.clear()
    }

    private fun detachJob(binding: Binding) {
        val key = binding.key ?: return
        val cancelled =
            synchronized(signal) {
                jobs[key]
                    ?.takeIf { it.owner == binding.owner }
                    ?.let { job ->
                        job.listeners.remove(binding)
                        if (job.listeners.isEmpty()) {
                            cancelLocked(job)
                            job
                        } else null
                    }
            }
        cancelled?.call?.cancel()
    }

    private fun unbind(binding: Binding) {
        binding.view.get()?.let { view ->
            view.removeOnLayoutChangeListener(binding.layout)
            view.removeOnAttachStateChangeListener(binding.attach)
            if (bindings[view] === binding) bindings.remove(view)
        }
        detachJob(binding)
        binding.view.clear()
    }

    /**
     * Release every old-page listener and bitmap binding, including queued and in-flight requests.
     */
    fun cancelPage(clearMemory: Boolean = false) {
        owner++
        val old = bindings.values.toList()
        old.forEach { binding ->
            binding.view.get()?.setImageDrawable(null)
            unbind(binding)
        }
        val cancelled =
            synchronized(signal) {
                jobs.values.toList().also { list ->
                    list.forEach(::cancelLocked)
                    signal.notifyAll()
                }
            }
        cancelled.forEach { it.call?.cancel() }
        if (clearMemory) cache.evictAll()
    }

    /** Disk-only warming on the gradual worker: no bitmap allocation on startup. */
    internal fun warm(url: String) {
        if (closed || !url.startsWith("https://") || disk.get(url) != null) return
        synchronized(signal) { if (jobs.isNotEmpty()) return }
        com.hongguotv.core.RequestScope.execute(http.newCall(Request.Builder().url(url).build())) { response ->
            if (!response.isSuccessful) return@execute
            val body = response.body ?: return@execute
            if (body.contentLength() > MAX_BYTES) return@execute
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (true) {
                    com.hongguotv.core.RequestScope.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (bytes.size() + n > MAX_BYTES) return@execute
                    bytes.write(buffer, 0, n)
                }
            }
            com.hongguotv.core.RequestScope.ensureActive()
            if (bytes.size() > 0) disk.put(url, bytes.toByteArray())
        }
    }

    fun cancelAll(clearMemory: Boolean = false) = cancelPage(clearMemory)

    @Suppress("DEPRECATION") // Android 8 devices still report the running-memory pressure levels.
    fun trimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> cache.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> cache.trimToSize(cacheBytes / 2)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        cancelPage(clearMemory = true)
        synchronized(signal) { signal.notifyAll() }
        workers.shutdownNow()
        // TLS socket pool disposal can block and must not happen on the UI thread.
        Thread(
                {
                    http.dispatcher.cancelAll()
                    http.connectionPool.evictAll()
                    http.dispatcher.executorService.shutdown()
                },
                "hongguotv-artwork-cleanup",
            )
            .start()
    }

    private fun work() {
        while (!closed) {
            val job =
                try {
                    synchronized(signal) {
                        while (pending.isEmpty() && !closed) signal.wait()
                        if (closed) null else pending.poll()
                    }
                } catch (_: InterruptedException) {
                    return
                } ?: return
            val bitmap =
                try {
                    if (job.cancelled) null else cache.get(job.key) ?: fetch(job)
                } catch (_: Exception) {
                    null
                } catch (_: OutOfMemoryError) {
                    cache.evictAll()
                    null
                }
            val listeners =
                synchronized(signal) {
                    if (jobs[job.key] === job) jobs.remove(job.key)
                    if (!job.cancelled && !closed && bitmap != null) cache.put(job.key, bitmap)
                    job.listeners.toList().also { job.listeners.clear() }
                }
            if (!job.cancelled && !closed)
                main.post {
                    if (job.owner == owner && !closed) {
                        listeners.forEach { binding ->
                            val view = binding.view.get()
                            if (
                                view != null && bindings[view] === binding && binding.key == job.key
                            ) {
                                if (bitmap != null) {
                                    view.setImageBitmap(bitmap)
                                    binding.applied = job.key
                                } else binding.failed = job.key
                            }
                        }
                        refillVisible()
                    }
                }
        }
    }

    // Dropped preloads must not leave a visible card blank when a queue slot becomes free.
    private fun refillVisible() {
        val visible = Rect()
        bindings.values
            .toList()
            .filter { binding ->
                binding.applied != binding.key &&
                    binding.failed != binding.key &&
                    binding.view.get()?.getGlobalVisibleRect(visible) == true
            }
            .sortedBy { it.priority }
            .take(MAX_PENDING)
            .forEach(::request)
    }

    private fun fetch(job: Job): Bitmap? {
        val bytes =
            disk.get(job.key.url)
                ?: run {
                    if (job.cancelled) return null
                    val call = http.newCall(Request.Builder().url(job.key.url).build())
                    job.call = call
                    if (job.cancelled) {
                        call.cancel()
                        return null
                    }
                    call.execute().use { response ->
                        val body = response.body ?: return null
                        if (!response.isSuccessful || body.contentLength() > MAX_BYTES) return null
                        val out = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        body.byteStream().use { input ->
                            while (!job.cancelled) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (out.size() + count > MAX_BYTES) return null
                                out.write(buffer, 0, count)
                            }
                        }
                        if (job.cancelled) return null
                        out.toByteArray().also { disk.put(job.key.url, it) }
                    }
                }
        if (job.cancelled) return null
        if (isHeifContainer(bytes)) {
            decodeHeifSoftware(bytes, job)?.let { return it }
            if (job.cancelled) return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth !in 1..32768 || bounds.outHeight !in 1..32768) return null
        // Fit or cover the measured target without decode-time cropping; ImageView applies
        // CENTER_CROP / FIT_CENTER framing cleanly at render time.
        val targetScale =
            if (job.key.crop)
                max(
                    job.key.width.toDouble() / bounds.outWidth,
                    job.key.height.toDouble() / bounds.outHeight,
                )
            else
                min(
                    job.key.width.toDouble() / bounds.outWidth,
                    job.key.height.toDouble() / bounds.outHeight,
                )
        val maxEdge = max(1024, max(job.key.width, job.key.height) * 2)
        val fit =
            min(
                1.0,
                min(targetScale, maxEdge.toDouble() / max(bounds.outWidth, bounds.outHeight)),
            )
        val width = max(1, (bounds.outWidth * fit).toInt())
        val height = max(1, (bounds.outHeight * fit).toInt())
        var sample = 1
        while (
            bounds.outWidth / (sample * 2) >= width && bounds.outHeight / (sample * 2) >= height
        ) sample *= 2
        if (
            (bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) >
                (if (lowRam) 2 else 4) * 1024 * 1024
        )
            return null
        val options =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        if (job.cancelled) {
            decoded.recycle()
            return null
        }
        val result =
            try {
                Bitmap.createScaledBitmap(decoded, width, height, true)
            } catch (problem: Throwable) {
                decoded.recycle()
                throw problem
            }
        if (result !== decoded) decoded.recycle()
        if (job.cancelled) {
            result.recycle()
            return null
        }
        return result
    }

    private fun decodeHeifSoftware(bytes: ByteArray, job: Job): Bitmap? {
        return try {
            val (outW, outH) = parseHeifDimensions(bytes) ?: return null
            if (outW !in 1..4096 || outH !in 1..4096) return null
            if (outW.toLong() * outH > (if (lowRam) 2 else 4) * 1024 * 1024) return null
            val targetScale =
                if (job.key.crop)
                    max(job.key.width.toDouble() / outW, job.key.height.toDouble() / outH)
                else
                    min(job.key.width.toDouble() / outW, job.key.height.toDouble() / outH)
            val maxEdge = max(1024, max(job.key.width, job.key.height) * 2)
            val fit = min(1.0, min(targetScale, maxEdge.toDouble() / max(outW, outH)))
            val width = max(1, (outW * fit).toInt())
            val height = max(1, (outH * fit).toInt())
            val decoded = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val ok =
                try {
                    synchronized(HEIF_LOCK) {
                        if (job.cancelled) false else HeifNative.toRgba(bytes.size.toLong(), bytes, decoded)
                    }
                } catch (problem: Throwable) {
                    decoded.recycle()
                    throw problem
                }
            if (!ok) {
                decoded.recycle()
                return null
            }
            if (job.cancelled) {
                decoded.recycle()
                return null
            }
            val result =
                try {
                    if (decoded.width == width && decoded.height == height) decoded
                    else Bitmap.createScaledBitmap(decoded, width, height, true)
                } catch (problem: Throwable) {
                    decoded.recycle()
                    throw problem
                }
            if (result !== decoded) decoded.recycle()
            if (job.cancelled) {
                result.recycle()
                return null
            }
            result
        } catch (_: Throwable) {
            null
        }
    }
}
