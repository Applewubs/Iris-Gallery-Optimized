package com.iris.gallery.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Process
import com.iris.gallery.data.MediaImage
import java.io.File
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Persistent thumbnail cache for regular gallery items, so a thumbnail is decoded from the original
 * file only once. It sits behind the in-memory [ThumbnailCache]: the viewer and the grid still get
 * the same [Bitmap] they always did, they just no longer care where it came from.
 *
 * Opaque thumbnails, which is nearly all of them, are stored as JPEG at quality 75: on a few hundred
 * samples it was about 20 times faster to encode than WebP at a similar file size. Thumbnails with real
 * transparency are stored as WebP so the alpha is kept and nothing depends on the current theme. Items
 * stored inside the app (vault and trash) are never written here, so no readable copy of protected
 * content is left in the cache folder.
 */
internal object ThumbnailDiskCache {
    private const val DIR_NAME = "thumbs"
    private const val PREFS_NAME = "thumbnail_cache"
    private const val PREF_MAX_BYTES = "max_bytes"
    private const val DEFAULT_MAX_BYTES = 384L * 1024 * 1024
    private const val TRIM_EVERY_WRITES = 200
    private const val STALE_TMP_MS = 10L * 60 * 1000
    private const val JPEG_QUALITY = 75
    private const val WEBP_QUALITY = 85

    @Volatile
    private var dir: File? = null

    // Size limit of the cache; the settings screen can change it.
    @Volatile
    var maxBytes: Long = DEFAULT_MAX_BYTES

    // Ids of deleted items; their files are removed at the next trim and are never served meanwhile.
    private val removedIds = ConcurrentHashMap.newKeySet<Long>()

    // Starts one short of the limit so the first write after launch also trims.
    private val writesSinceTrim = AtomicInteger(TRIM_EVERY_WRITES - 1)

    private val trimming = AtomicBoolean(false)

    // Bounded on purpose: during a fast scroll extra writes are dropped instead of piling up bitmaps.
    private val writer = ThreadPoolExecutor(
        2, 2, 30, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(32),
        { runnable ->
            Thread({
                // Slightly below normal priority, but not low enough for the system to move the thread to
                // its background group: there it gets so little CPU that most writes end up dropped.
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND - 1)
                runnable.run()
            }, "iris-thumb-writer").apply { isDaemon = true }
        },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    fun isEligible(context: Context, image: MediaImage): Boolean =
        image.id > 0 &&
            image.uri.scheme != "file" &&
            !image.path.startsWith(context.filesDir.absolutePath)

    fun read(context: Context, image: MediaImage, targetSizePx: Int): Bitmap? {
        if (image.id in removedIds) return null
        val file = fileFor(context, image, targetSizePx)
        val bitmap = if (file.isFile) runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull() else null
        if (bitmap == null) {
            if (file.isFile) file.delete()
            return null
        }
        return bitmap
    }

    fun write(context: Context, image: MediaImage, targetSizePx: Int, bitmap: Bitmap) {
        val appContext = context.applicationContext
        val target = fileFor(appContext, image, targetSizePx)
        writer.execute {
            runCatching { writeFile(target, bitmap) }
            if (writesSinceTrim.incrementAndGet() >= TRIM_EVERY_WRITES && trimming.compareAndSet(false, true)) {
                writesSinceTrim.set(0)
                try {
                    runCatching { trim(appContext) }
                } finally {
                    trimming.set(false)
                }
            }
        }
    }

    fun remove(id: Long) {
        removedIds.add(id)
    }

    /** True when this thumbnail is already stored, so bulk jobs can skip it. */
    fun contains(context: Context, image: MediaImage, targetSizePx: Int): Boolean =
        image.id !in removedIds && fileFor(context, image, targetSizePx).isFile

    /**
     * Stores a thumbnail on the calling thread. Unlike [write] it never drops the request and does not
     * count towards the periodic trim, so a bulk job can stop at the size limit instead of fighting it.
     * Returns the bytes written, or 0 when nothing was stored.
     */
    fun store(context: Context, image: MediaImage, targetSizePx: Int, bitmap: Bitmap): Long {
        val target = fileFor(context, image, targetSizePx)
        return runCatching { writeFile(target, bitmap) }.getOrDefault(0L)
    }

    private fun writeFile(target: File, bitmap: Bitmap): Long {
        if (bitmap.isRecycled || target.exists()) return 0L
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.outputStream().buffered().use { out -> compress(bitmap, out) }
        if (!tmp.renameTo(target)) {
            tmp.delete()
            return 0L
        }
        return target.length()
    }

    private fun compress(bitmap: Bitmap, out: OutputStream) {
        when {
            !hasTransparentPixels(bitmap) -> bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, WEBP_QUALITY, out)
            // Before Android 11 the generic WEBP format is lossless only at quality 100, which is the
            // safe way to keep the alpha channel there.
            else -> @Suppress("DEPRECATION") bitmap.compress(Bitmap.CompressFormat.WEBP, 100, out)
        }
    }

    // hasAlpha() just says the bitmap has an alpha channel, and decoders such as the AVIF one set it on
    // fully opaque pictures too, so look for a really transparent pixel.
    private fun hasTransparentPixels(bitmap: Bitmap): Boolean {
        if (!bitmap.hasAlpha()) return false
        val width = bitmap.width
        val row = IntArray(width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, width, 0, y, width, 1)
            for (pixel in row) {
                if ((pixel ushr 24) != 0xFF) return true
            }
        }
        return false
    }

    private fun directory(context: Context): File {
        dir?.let { return it }
        val appContext = context.applicationContext
        maxBytes = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(PREF_MAX_BYTES, DEFAULT_MAX_BYTES)
        return File(appContext.cacheDir, DIR_NAME).apply { mkdirs() }.also { dir = it }
    }

    // Everything that identifies the thumbnail is in the name, so an edited or replaced file never
    // matches an old entry. The extension is generic because the decoder sniffs the real format.
    private fun fileFor(context: Context, image: MediaImage, targetSizePx: Int): File =
        File(directory(context), "${image.id}_${targetSizePx}_${image.dateModified}_${image.sizeBytes}.img")

    /** Current size of the stored thumbnails in bytes. */
    fun totalBytes(context: Context): Long =
        directory(context).listFiles()?.filter { !it.name.endsWith(".tmp") }?.sumOf { it.length() } ?: 0L

    fun fileCount(context: Context): Int =
        directory(context).listFiles()?.count { it.name.endsWith(".img") } ?: 0

    /** Changes the size limit, keeps it across launches and trims right away if the cache is now over it. */
    fun setMaxBytes(context: Context, bytes: Long) {
        val appContext = context.applicationContext
        directory(appContext)
        maxBytes = bytes
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putLong(PREF_MAX_BYTES, bytes).apply()
        writer.execute {
            if (trimming.compareAndSet(false, true)) {
                try {
                    runCatching { trim(appContext) }
                } finally {
                    trimming.set(false)
                }
            }
        }
    }

    fun clear(context: Context) {
        directory(context).listFiles()?.forEach { it.delete() }
    }

    // File name format: id_target_dateModified_size.img
    private fun photoDate(file: File): Long =
        file.name.removeSuffix(".img").split('_').getOrNull(2)?.toLongOrNull() ?: 0L

    private fun trim(context: Context) {
        val files = directory(context).listFiles() ?: return
        val removed = removedIds.toList()
        removedIds.removeAll(removed.toSet())
        val removedSet = removed.toSet()
        val now = System.currentTimeMillis()

        var total = 0L
        val live = ArrayList<Pair<File, Long>>(files.size)
        for (file in files) {
            val modified = file.lastModified()
            if (file.name.endsWith(".tmp")) {
                if (now - modified > STALE_TMP_MS) file.delete()
                continue
            }
            val id = file.name.substringBefore('_').toLongOrNull()
            if (id != null && id in removedSet) {
                file.delete()
                continue
            }
            total += file.length()
            live.add(file to photoDate(file))
        }
        val limit = maxBytes
        if (total <= limit) return

        // Oldest photos first (by their modification date), down to 90% of the limit so the next
        // writes do not trim again right away.
        val goal = (limit * 0.9).toLong()
        for ((file, _) in live.sortedBy { it.second }) {
            if (total <= goal) break
            val length = file.length()
            if (file.delete()) total -= length
        }
    }
}
