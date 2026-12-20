package com.eoslink.app.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import com.eoslink.app.R
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Loads camera thumbnails with a bounded in-memory LRU cache and a small concurrency limit,
 * so a grid of 100 photos does not flood the camera's Wi-Fi connection.
 */
class ThumbnailLoader(private val repository: CameraRepository) {

    private val cache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(cacheSizeKb()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }
    private val failed: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val semaphore = Semaphore(4)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun load(item: ContentItem, imageView: ImageView, targetPx: Int = 320) {
        val key = item.locator
        imageView.setTag(R.id.tag_thumb_key, key)
        val cached = cache.get(key)
        if (cached != null) {
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
            imageView.setImageBitmap(cached)
            return
        }
        imageView.scaleType = ImageView.ScaleType.CENTER_INSIDE
        imageView.setImageResource(if (item.isVideo) R.drawable.placeholder_video else R.drawable.placeholder_photo)
        if (failed.contains(key)) return
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) {
                semaphore.withPermit {
                    try {
                        val client = repository.client ?: return@withPermit null
                        decodeSampled(client.fetchBytes(item, "thumbnail"), targetPx)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            if (bitmap != null) {
                cache.put(key, bitmap)
            } else {
                failed.add(key)
            }
            if (imageView.getTag(R.id.tag_thumb_key) == key && bitmap != null) {
                imageView.scaleType = ImageView.ScaleType.CENTER_CROP
                imageView.setImageBitmap(bitmap)
            }
        }
    }

    /** Clears caches when the camera session changes. */
    fun clear() {
        cache.evictAll()
        failed.clear()
    }

    private fun decodeSampled(bytes: ByteArray, targetPx: Int): Bitmap? {
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx || bounds.outHeight / (sample * 2) >= targetPx) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    companion object {
        private fun cacheSizeKb(): Int {
            val maxKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
            return (maxKb / 8).coerceAtLeast(8 * 1024)
        }
    }
}