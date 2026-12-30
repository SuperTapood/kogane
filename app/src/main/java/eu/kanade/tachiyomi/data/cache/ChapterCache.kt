package eu.kanade.tachiyomi.data.cache

import android.content.Context
import android.graphics.BitmapFactory
import android.text.format.Formatter
import co.touchlab.kermit.Logger
import com.jakewharton.disklrucache.DiskLruCache
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.storage.DiskUtil
import eu.kanade.tachiyomi.util.storage.isStripedPlaceholder
import eu.kanade.tachiyomi.util.storage.webPFileSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.sink
import okio.source
import uy.kohesive.injekt.injectLazy
import java.io.File
import java.io.IOException
import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Class used to create chapter cache
 * For each image in a chapter a file is created
 * For each chapter a Json list is created and converted to a file.
 * The files are in format *md5key*.0
 *
 * @param context the application context.
 * @constructor creates an instance of the chapter cache.
 */
class ChapterCache(private val context: Context) {

    companion object {
        /** Name of cache directory.  */
        const val PARAMETER_CACHE_DIRECTORY = "chapter_disk_cache"

        /** Application cache version.  */
        const val PARAMETER_APP_VERSION = 1

        /** The number of values per cache entry. Must be positive.  */
        const val PARAMETER_VALUE_COUNT = 1

        /** The maximum number of bytes this cache should use to store.  */
        const val PARAMETER_CACHE_SIZE = 50L * 1024 * 1024
    }

    /** Google Json class used for parsing JSON files.  */
    private val json: Json by injectLazy()

    private val preferences: PreferencesHelper by injectLazy()

    private val scope = CoroutineScope(Job() + Dispatchers.IO)

    /** Cache class used for cache management.  */
    private val diskCache = DiskLruCache.open(
        File(context.cacheDir, PARAMETER_CACHE_DIRECTORY),
        PARAMETER_APP_VERSION,
        PARAMETER_VALUE_COUNT,
        maxCacheSize(preferences.preloadSize().get()),
    )

    /**
     * Returns directory of cache.
     */
    val cacheDir: File
        get() = diskCache.directory

    /**
     * Returns real size of directory.
     */
    private val realSize: Long
        get() = DiskUtil.getDirectorySize(cacheDir)

    /**
     * Returns real size of directory in human readable format.
     */
    val readableSize: String
        get() = Formatter.formatFileSize(context, realSize)

    init {
        preferences.preloadSize().changes()
            .drop(1)
            .onEach {
                // Keep one journal and preserve in-flight readers and editors.
                diskCache.maxSize = maxCacheSize(it)
            }
            .launchIn(scope)
    }

    private fun maxCacheSize(preload: Int): Long =
        (PARAMETER_CACHE_SIZE * preload.coerceAtLeast(1).toFloat().pow(0.6f)).roundToLong()

    /**
     * Remove file from cache.
     *
     * @param file name of file "md5.0".
     * @return status of deletion for the file.
     */
    private fun removeFileFromCache(file: String): Boolean {
        // Make sure we don't delete the journal file (keeps track of cache).
        if (file == "journal" || file.startsWith("journal.")) {
            return false
        }

        return try {
            // Remove the extension from the file to get the key of the cache
            val key = file.substringBeforeLast(".")
            // Remove file from cache.
            diskCache.remove(key)
        } catch (e: Exception) {
            Logger.w(e) { "Failed to remove file from cache" }
            false
        }
    }

    /**
     * Get page list from cache.
     *
     * @param chapter the chapter.
     * @return the list of pages.
     */
    fun getPageListFromCache(chapter: Chapter): List<Page> {
        // Get the key for the chapter.
        val key = DiskUtil.hashKeyForDisk(getKey(chapter))

        // Convert JSON string to list of objects. Throws an exception if snapshot is null
        return diskCache.get(key).use {
            json.decodeFromString(it.getString(0))
        }
    }

    /**
     * Add page list to disk cache.
     *
     * @param chapter the chapter.
     * @param pages list of pages.
     */
    fun putPageListToCache(chapter: Chapter, pages: List<Page>) {
        // Convert list of pages to json string.
        val cachedValue = json.encodeToString(pages)

        // Initialize the editor (edits the values for an entry).
        var editor: DiskLruCache.Editor? = null

        try {
            // Get editor from md5 key.
            val key = DiskUtil.hashKeyForDisk(getKey(chapter))
            editor = diskCache.edit(key) ?: return

            // Write chapter urls to cache.
            editor.newOutputStream(0).sink().buffer().use {
                it.write(cachedValue.toByteArray())
                it.flush()
            }

            diskCache.flush()
            editor.commit()
            editor.abortUnlessCommitted()
        } catch (e: Exception) {
            Logger.w(e) { "Failed to put page list to cache" }
            // Ignore.
        } finally {
            editor?.abortUnlessCommitted()
        }
    }

    /**
     * Returns true if image is in cache.
     *
     * @param imageUrl url of image.
     * @return true if in cache otherwise false.
     */
    fun isImageInCache(imageUrl: String): Boolean {
        return try {
            val file = getImageFile(imageUrl)
            diskCache.get(file.nameWithoutExtension)?.use { snapshot ->
                val size = file.length()
                if (size < 12 || size != snapshot.getLength(0)) return false
                val source = snapshot.getInputStream(0).source().buffer()
                val expected = source.webPFileSize()
                (expected == null || size >= expected) && !source.isStripedPlaceholder(imageUrl, expected)
            } ?: false
        } catch (e: IOException) {
            false
        }
    }

    /**
     * Get image file from url.
     *
     * @param imageUrl url of image.
     * @return path of image.
     */
    fun getImageFile(imageUrl: String): File {
        // Get file from md5 key.
        val imageName = DiskUtil.hashKeyForDisk(imageUrl) + ".0"
        return File(diskCache.directory, imageName)
    }

    /**
     * Add image to cache.
     *
     * @param imageUrl url of image.
     * @param response http response from page.
     * @throws IOException image error.
     */
    @Throws(IOException::class)
    fun putImageToCache(imageUrl: String, response: Response) = cacheBody(imageUrl, response.body)

    internal fun putWebsiteImageToCache(imageUrl: String, bytes: ByteArray) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 1 || bounds.outHeight <= 1) throw PlaceholderImageException()
        val sample = BitmapFactory.Options().apply {
            inSampleSize = Integer.highestOneBit(maxOf(bounds.outWidth, bounds.outHeight) / 256).coerceAtLeast(1)
        }
        val preview = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample) ?: throw PlaceholderImageException()
        preview.recycle()
        cacheBody(imageUrl, bytes.toResponseBody())
    }

    private fun cacheBody(imageUrl: String, body: ResponseBody) {
        // Initialize editor (edits the values for an entry).
        var editor: DiskLruCache.Editor? = null

        try {
            // Get editor from md5 key.
            val key = DiskUtil.hashKeyForDisk(imageUrl)
            editor = diskCache.edit(key) ?: throw IOException("Unable to edit key")

            // Get OutputStream and write image with Okio.
            val source = body.source()
            val expected = source.webPFileSize()
            if (source.isStripedPlaceholder(imageUrl, expected)) {
                throw PlaceholderImageException()
            }
            val written = editor.newOutputStream(0).sink().buffer().use { it.writeAll(source) }
            if (written < 12 || (expected != null && written < expected)) {
                throw IOException("Incomplete page image")
            }

            diskCache.flush()
            editor.commit()
        } finally {
            body.close()
            editor?.abortUnlessCommitted()
        }
    }

    fun clear(): Int {
        val files = cacheDir.listFiles() ?: return 0
        var deletedFiles = 0
        files.forEach { file ->
            if (removeFileFromCache(file.name)) {
                deletedFiles++
            }
        }
        return deletedFiles
    }

    private fun getKey(chapter: Chapter): String {
        return "${chapter.manga_id}${chapter.url}"
    }
}

internal class PlaceholderImageException : IOException("Source returned a placeholder instead of a page")
