package com.smartmirror.sender

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import android.util.LruCache
import com.smartmirror.sender.rtc.PhotoChannel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Decodes the chosen photos, keeping the last few so that swiping back is instant. */
class PhotoLoader(private val resolver: ContentResolver, private val scope: CoroutineScope) {
    private val recent = LruCache<Uri, Deferred<Bitmap?>>(4)

    /** Null if the photo cannot be read. Upright, and in sRGB so the TV shows the right colours. */
    suspend fun bitmap(uri: Uri): Bitmap? {
        val loading = recent[uri]
            ?: scope.async(Dispatchers.IO) { decode(uri) }.also { recent.put(uri, it) }
        return loading.await()
    }

    suspend fun jpeg(uri: Uri, maxSide: Int): ByteArray? {
        val bitmap = bitmap(uri) ?: return null
        return withContext(Dispatchers.Default) {
            ByteArrayOutputStream().also { bitmap.within(maxSide).compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }.toByteArray()
        }
    }

    private fun Bitmap.within(maxSide: Int): Bitmap {
        val ratio = maxSide.toFloat() / maxOf(width, height)
        if (ratio >= 1f) return this
        return Bitmap.createScaledBitmap(
            this,
            (width * ratio).toInt().coerceAtLeast(1),
            (height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }

    private fun decode(uri: Uri): Bitmap? = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            val ratio = PhotoChannel.DEFAULT_MAX_SIDE.toFloat() / maxOf(info.size.width, info.size.height)
            if (ratio < 1f) {
                decoder.setTargetSize(
                    (info.size.width * ratio).toInt().coerceAtLeast(1),
                    (info.size.height * ratio).toInt().coerceAtLeast(1),
                )
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (exception: Exception) {
        // Deleted, not an image, or the gallery took the permission back.
        Log.w(TAG, "photo not readable", exception)
        null
    } catch (error: OutOfMemoryError) {
        Log.w(TAG, "photo too large", error)
        null
    }

    private companion object {
        const val TAG = "PhotoLoader"
        const val QUALITY = 90
    }
}
