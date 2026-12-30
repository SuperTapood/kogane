package eu.kanade.tachiyomi.util.storage

import android.graphics.BitmapFactory
import kotlin.math.abs
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8

private val riff = "RIFF".encodeUtf8()
private val webp = "WEBP".encodeUtf8()

/** The RIFF size excludes the first eight bytes. Inspect the data, since some sources use .jpg URLs. */
internal fun BufferedSource.webPFileSize(): Long? {
    if (!rangeEquals(0, riff) || !rangeEquals(8, webp)) return null
    return peek().use {
        it.skip(4)
        (it.readIntLe().toLong() and 0xffffffffL) + 8
    }
}

// BatCave sometimes returns a complete, decodable gray stripe pattern instead of a page.
// Narrow the check to the observed host, size and dimensions before decoding anything.
internal fun BufferedSource.isStripedPlaceholder(imageUrl: String, size: Long?): Boolean {
    if (size == null || size !in 32L..98304L) return false
    if (!imageUrl.startsWith("https://img.batcave.biz/") && !imageUrl.startsWith("alternate:")) return false
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    peek().use { BitmapFactory.decodeStream(it.inputStream(), null, bounds) }
    if (bounds.outWidth != 1000 || bounds.outHeight != 1500) return false
    val bitmap = peek().use { BitmapFactory.decodeStream(it.inputStream()) } ?: return true
    return try {
        hasHorizontalNoise(bitmap::getPixel)
    } finally {
        bitmap.recycle()
    }
}

// The placeholder changes intensity almost exclusively between rows. Ordinary panels,
// solid fills and black-and-white art should all pass through.
internal fun hasHorizontalNoise(pixel: (Int, Int) -> Int): Boolean {
    var across = 0
    var down = 0
    var samples = 0
    for (y in 10 until 1499 step 29) {
        for (x in 10 until 999 step 31) {
            val color = pixel(x, y)
            val value = color and 255
            if (abs((color shr 16 and 255) - value) > 4 || abs((color shr 8 and 255) - value) > 4) return false
            across += abs(value - (pixel(x + 1, y) and 255))
            down += abs(value - (pixel(x, y + 1) and 255))
            samples++
        }
    }
    return down > 4 * samples && across < samples && down > 10 * across
}
