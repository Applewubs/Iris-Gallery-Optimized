package com.iris.gallery.ui

import android.content.Context
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/**
 * Safety net for the preloader against files that crash the native image decoder. A native crash
 * kills the whole process and cannot be caught, so each preload worker writes the id of the photo it
 * is about to decode into a tiny file and clears it afterwards. If the process dies in between, the
 * leftover ids are the suspects: the next preload moves them to a persistent quarantine and skips them.
 *
 * It cannot prevent the first crash of a bad file, and up to one id per worker can be quarantined
 * unfairly after a crash (the workers that were decoding something else at that moment). Those photos
 * still get their thumbnails on demand from the grid, only the preload skips them.
 */
internal object ThumbnailQuarantine {
    private const val PREFS = "thumbnail_cache"
    private const val KEY = "quarantine_ids"
    private const val DIR = "preload_inflight"

    @Volatile
    private var ids: Set<Long>? = null

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(context: Context): Set<Long> = ids ?: synchronized(this) {
        ids ?: prefs(context).getStringSet(KEY, emptySet()).orEmpty()
            .mapNotNull { it.toLongOrNull() }.toSet().also { ids = it }
    }

    fun contains(context: Context, id: Long): Boolean = load(context).contains(id)

    fun count(context: Context): Int = load(context).size

    private fun add(context: Context, newIds: Collection<Long>) = synchronized(this) {
        val merged = load(context) + newIds
        ids = merged
        // commit(), not apply(): the process may die right after this.
        prefs(context).edit().putStringSet(KEY, merged.map { it.toString() }.toSet()).commit()
    }

    /** Empties the quarantine, so every photo is tried again by the next preload. */
    fun clear(context: Context) = synchronized(this) {
        ids = emptySet()
        prefs(context).edit().remove(KEY).commit()
    }

    private fun dir(context: Context) = File(context.applicationContext.cacheDir, DIR)

    /**
     * Looks for ids left behind by a process that died mid-decode and quarantines them. Call it once
     * before a preload starts, and before any [Marker] is opened.
     */
    fun recoverAfterCrash(context: Context, workers: Int) {
        val suspects = mutableSetOf<Long>()
        for (i in 0 until workers) {
            val file = File(dir(context), "worker$i")
            if (!file.isFile) continue
            if (file.length() >= 8) {
                val id = runCatching { RandomAccessFile(file, "r").use { it.readLong() } }.getOrDefault(0L)
                if (id > 0) suspects += id
            }
            file.delete()
        }
        if (suspects.isNotEmpty()) add(context, suspects)
    }

    /**
     * One per preload worker. [begin] and [end] are plain writes into the page cache, so they survive
     * the process being killed and cost almost nothing. Id 0 means "nothing in flight".
     */
    class Marker(context: Context, index: Int) : Closeable {
        private val file: RandomAccessFile

        init {
            val directory = dir(context)
            directory.mkdirs()
            file = RandomAccessFile(File(directory, "worker$index"), "rw")
        }

        fun begin(id: Long) {
            runCatching { file.seek(0); file.writeLong(id) }
        }

        fun end() {
            runCatching { file.seek(0); file.writeLong(0L) }
        }

        override fun close() {
            end()
            runCatching { file.close() }
        }
    }
}
