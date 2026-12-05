package com.iris.gallery.ui

import android.content.Context
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Fills the thumbnail disk cache ahead of time, from the newest photo to the oldest, and stops when
 * the cache reaches its size limit. It works from [ThumbnailPlan], so each thumbnail is made at the
 * size the grid will actually ask for. Thumbnails already on disk are skipped, which makes it safe to
 * run again or to resume after a cancel.
 *
 * It never fills the in-memory cache and does not use the dropping write queue of
 * [ThumbnailDiskCache.write]; it stores each thumbnail itself, so the work paces itself.
 *
 * Photos whose decoding killed the process earlier are skipped, see [ThumbnailQuarantine].
 */
internal object ThumbnailPreloader {
    enum class State { IDLE, RUNNING, DONE, LIMIT_REACHED, CANCELLED, NO_PLAN }

    data class Progress(
        val state: State = State.IDLE,
        val processed: Int = 0,
        val total: Int = 0,
        val cachedBytes: Long = 0L,
    )

    private const val WORKERS = 3
    private const val PROGRESS_EVERY = 20
    private const val UI_WAIT_POLL_MS = 100L

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    // Own threads, slightly below normal priority (but not in the system's background group, which
    // starves them), so scrolling stays smooth while this runs.
    private val dispatcher: CoroutineDispatcher = Executors.newFixedThreadPool(WORKERS) { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND - 1)
            runnable.run()
        }, "iris-thumb-preload").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    /** Lets the screen report that there is nothing to preload yet, without starting the service. */
    fun reportNoPlan() {
        _progress.value = Progress(State.NO_PLAN)
    }

    suspend fun run(context: Context, plan: List<ThumbnailPlan.Entry>) {
        val appContext = context.applicationContext
        // Must come before the filter below and before any marker is opened.
        ThumbnailQuarantine.recoverAfterCrash(appContext, WORKERS)
        val items = plan
            .filter { ThumbnailDiskCache.isEligible(appContext, it.image) }
            .filter { !ThumbnailQuarantine.contains(appContext, it.image.id) }
            .sortedByDescending { it.image.dateModified }
        if (items.isEmpty()) {
            _progress.value = Progress(State.NO_PLAN)
            return
        }

        // totalBytes() goes first: it loads the saved size limit the first time the cache is touched.
        val bytes = AtomicLong(ThumbnailDiskCache.totalBytes(appContext))
        val limit = ThumbnailDiskCache.maxBytes
        val next = AtomicInteger(0)
        val processed = AtomicInteger(0)
        val limitHit = AtomicBoolean(false)
        _progress.value = Progress(State.RUNNING, 0, items.size, bytes.get())

        try {
            coroutineScope {
                repeat(WORKERS) { worker ->
                    launch(dispatcher) {
                        // Records which photo this worker is decoding, to find out who to blame if
                        // the native decoder ever takes the whole process down.
                        ThumbnailQuarantine.Marker(appContext, worker).use { marker ->
                            while (true) {
                                ensureActive()
                                // The grid's own thumbnails come first: wait before claiming an item.
                                while (ThumbnailLoadActivity.isBusy()) delay(UI_WAIT_POLL_MS)
                                if (bytes.get() >= limit) {
                                    limitHit.set(true)
                                    break
                                }
                                val index = next.getAndIncrement()
                                if (index >= items.size) break
                                val entry = items[index]
                                if (!ThumbnailDiskCache.contains(appContext, entry.image, entry.targetPx)) {
                                    marker.begin(entry.image.id)
                                    val bitmap = runCatching {
                                        decodeThumbnail(appContext, entry.image, entry.targetPx)
                                    }.getOrNull()
                                    if (bitmap != null) {
                                        bytes.addAndGet(ThumbnailDiskCache.store(appContext, entry.image, entry.targetPx, bitmap))
                                        // Not shared with any cache, so it can be released right away.
                                        bitmap.recycle()
                                    }
                                    marker.end()
                                }
                                val done = processed.incrementAndGet()
                                if (done % PROGRESS_EVERY == 0) {
                                    _progress.value = Progress(State.RUNNING, done, items.size, bytes.get())
                                }
                            }
                        }
                    }
                }
            }
            val end = if (limitHit.get()) State.LIMIT_REACHED else State.DONE
            _progress.value = Progress(end, processed.get(), items.size, bytes.get())
        } catch (e: CancellationException) {
            _progress.value = Progress(State.CANCELLED, processed.get(), items.size, bytes.get())
            throw e
        }
    }
}

/**
 * Tells the preloader when the grid is loading its own thumbnails, so the preload can step aside
 * instead of competing for threads and disk. [track] wraps the real work of a grid load (it is not
 * counted while the request is still waiting for a slot, or after it was cancelled), and [isBusy] stays
 * true for a short grace period afterwards to avoid starting and stopping on every single tile.
 */
internal object ThumbnailLoadActivity {
    private const val GRACE_MS = 300L

    private val active = AtomicInteger(0)

    @Volatile
    private var lastEnd = 0L

    fun <T> track(block: () -> T): T {
        active.incrementAndGet()
        try {
            return block()
        } finally {
            lastEnd = SystemClock.uptimeMillis()
            active.decrementAndGet()
        }
    }

    fun isBusy(): Boolean =
        active.get() > 0 || SystemClock.uptimeMillis() - lastEnd < GRACE_MS
}
