package com.example.nasbrowser.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.LruCache
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Tiny in-memory thumbnail cache + JPEG/PNG decoder. No third-party image library.
 *
 * v4.1 fix for "大图标视图图片预览不全": the SMB layer now reads the *whole* image (see
 * SmbQueryOps.readHead), and local files are decoded from their path with inSampleSize instead of
 * being loaded as a truncated byte-array prefix. Bitmaps are kept at ~320 px so a large-icon
 * tile can be center-cropped without losing detail.
 */
object ThumbnailLoader {

    private val cache = object : LruCache<String, Bitmap>(32 * 1024) {
        // values are measured in KB
        override fun sizeOf(key: String, value: Bitmap): Int =
            (value.byteCount / 1024).coerceAtLeast(1)
    }

    /** Concurrent SMB reads must not fill the 4-connection pool during a fast fling. */
    private val slots = Semaphore(3)
    private val inflight = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private var diskDir: File? = null
    private var writesSinceTrim = 0

    /** Call once from the Activity so decoded thumbnails survive an app/activity restart. */
    fun init(ctx: Context) {
        if (diskDir != null) return
        val dir = File(ctx.applicationContext.cacheDir, "thumbs")
        try { if (!dir.exists()) dir.mkdirs() } catch (_: Exception) {}
        diskDir = dir
    }

    private fun fileFor(key: String): File? =
        diskDir?.let { File(it, "${Integer.toHexString(key.hashCode())}.png") }

    /** Memory-only lookup; safe on the main thread (used by onBindViewHolder). */
    fun peek(key: String): Bitmap? = cache.get(key)

    /** Memory then disk lookup. Call from an IO coroutine. */
    fun get(key: String): Bitmap? {
        cache.get(key)?.let { return it }
        val f = fileFor(key) ?: return null
        return try {
            if (!f.exists()) null
            else BitmapFactory.decodeFile(f.absolutePath)?.also { cache.put(key, it) }
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * One request per key plus a global SMB slot limit. Returns null when the same thumbnail is
     * already being fetched, so recycled views never queue duplicate network reads.
     */
    suspend fun <T> withSlot(key: String, block: suspend () -> T): T? {
        if (!inflight.add(key)) return null
        return try {
            slots.withPermit { block() }
        } finally {
            inflight.remove(key)
        }
    }

    fun put(key: String, b: Bitmap) {
        try { cache.put(key, b) } catch (_: Exception) { }
        val f = fileFor(key) ?: return
        try {
            FileOutputStream(f).use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (++writesSinceTrim >= 24) {
                writesSinceTrim = 0
                val files = diskDir?.listFiles { p -> p.isFile && p.name.endsWith(".png") }
                if (files != null && files.size > 240) {
                    files.sortedBy { it.lastModified() }
                        .take(files.size - 240)
                        .forEach { try { it.delete() } catch (_: Exception) {} }
                }
            }
        } catch (_: Exception) {
        }
    }

    fun clear() {
        cache.evictAll()
        try {
            diskDir?.listFiles { p -> p.isFile && p.name.endsWith(".png") }
                ?.forEach { try { it.delete() } catch (_: Exception) {} }
        } catch (_: Exception) {}
    }

    /** Decode a complete image byte array into a bitmap roughly [req] px wide. */
    fun decode(bytes: ByteArray, req: Int = 320): Bitmap? {
        if (bytes.size < 12) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            var w = bounds.outWidth
            while (w / 2 >= req && sample < 32) { w /= 2; sample *= 2 }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    /**
     * Decode a LOCAL image from its path. Reading through BitmapFactory (rather than the first
     * 384 KB of a FileInputStream) is what makes a large-icon tile show the whole picture.
     */
    fun decodeFile(path: String, req: Int = 320): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
        else {
            var sample = 1
            var w = bounds.outWidth
            while (w / 2 >= req && sample < 32) { w /= 2; sample *= 2 }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(path, opts)
        }
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    /**
     * Grab a representative frame from a LOCAL video file. MediaMetadataRetriever is part of
     * Android (no third-party decoder); OPTION_CLOSEST_SYNC avoids decoding a distant keyframe
     * on long videos. Frame is downscaled to [req] px before it enters the thumbnail cache.
     */
    fun decodeVideo(path: String, req: Int = 320): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(path)
            val frame = try {
                retriever.getFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } catch (_: Exception) {
                null
            } ?: retriever.getFrameAtTime()
            if (frame == null) null else downscale(frame, req)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    private fun downscale(src: Bitmap, req: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= 0 || h <= 0) return src
        val scale = minOf(1f, req.toFloat() / maxOf(w, h))
        if (scale >= 1f) return src
        val out = Bitmap.createScaledBitmap(
            src, maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), true
        )
        if (out !== src) try { src.recycle() } catch (_: Exception) {}
        return out
    }

    /** Local media: images decode directly, videos go through the platform frame grabber. */
    fun decodeMedia(path: String, req: Int = 320): Bitmap? =
        if (isVideo(path)) decodeVideo(path, req) else decodeFile(path, req)

    fun isImage(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTS
    }

    fun isVideo(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTS
    }

    /** Anything the list can show a thumbnail for, including MP4 and friends. */
    fun isThumbnailable(name: String): Boolean = isImage(name) || isVideo(name)

    private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic")
    private val VIDEO_EXTS = setOf(
        "mp4", "m4v", "mkv", "mov", "avi", "wmv", "flv", "webm", "3gp", "ts", "mpeg", "mpg"
    )
}
