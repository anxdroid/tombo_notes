package com.anxdroid.tombonotes.core.media

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream

/** Ridimensionamento + JPEG 85 delle immagini inline (stesse regole in editor e condivisione verso Tombo). */
object ImageCompress {
    const val MAX_SIDE = 2048

    fun jpeg(resolver: ContentResolver, uri: Uri, maxSide: Int = MAX_SIDE): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > maxSide * 2 || bounds.outHeight / sample > maxSide * 2) sample *= 2
        val decoded = resolver.openInputStream(uri)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: error("Formato immagine non supportato")
        val ratio = minOf(1f, maxSide.toFloat() / maxOf(decoded.width, decoded.height))
        val scaled = if (ratio < 1f) Bitmap.createScaledBitmap(decoded, (decoded.width * ratio).toInt(), (decoded.height * ratio).toInt(), true) else decoded
        return ByteArrayOutputStream().also { scaled.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }
}
