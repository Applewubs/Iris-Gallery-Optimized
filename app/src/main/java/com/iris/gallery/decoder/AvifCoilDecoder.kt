package com.iris.gallery.decoder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import coil3.ImageLoader
import coil3.asImage
import coil3.decode.DecodeResult
import coil3.decode.Decoder
import coil3.decode.ImageSource
import coil3.fetch.SourceFetchResult
import coil3.request.Options
import coil3.size.pxOrElse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.aomedia.avif.android.AvifDecoder
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

class AvifCoilDecoder(
    private val source: ImageSource,
    private val options: Options
) : Decoder {

    override suspend fun decode(): DecodeResult? {
        val bytes = source.source().readByteArray()
        if (bytes.isEmpty()) return null

        val byteBuffer = ByteBuffer.allocateDirect(bytes.size).apply {
            put(bytes)
            flip()
        }

        if (!AvifDecoder.isAvifImage(byteBuffer)) {
            return null
        }

        val info = AvifDecoder.Info()
        if (!AvifDecoder.getInfo(byteBuffer, bytes.size, info)) {
            return null
        }
        if (info.width <= 0 || info.height <= 0) {
            return null
        }

        val requestedWidth = options.size.width.pxOrElse { info.width }
        val requestedHeight = options.size.height.pxOrElse { info.height }
        val needsScale = requestedWidth < info.width || requestedHeight < info.height
        val ratio = if (needsScale) {
            min(requestedWidth.toFloat() / info.width, requestedHeight.toFloat() / info.height)
        } else {
            1f
        }
        val targetWidth = (info.width * ratio).roundToInt().coerceIn(1, info.width)
        val targetHeight = (info.height * ratio).roundToInt().coerceIn(1, info.height)
        val isSampled = targetWidth != info.width || targetHeight != info.height

        byteBuffer.rewind()
        val nativeDecoder = runCatching { AvifDecoder.create(byteBuffer) }.getOrNull()
        if (nativeDecoder != null) {
            try {
                val frameCount = nativeDecoder.frameCount
                if (frameCount > 1) {
                    val rawDurations = nativeDecoder.frameDurations ?: DoubleArray(frameCount) { 0.1 }
                    val durationsMs = LongArray(frameCount) { index ->
                        val sec = rawDurations.getOrElse(index) { 0.1 }
                        if (sec.isFinite() && sec > 0.0) {
                            (sec * 1000.0).roundToLong().coerceIn(16L, 10_000L)
                        } else {
                            100L
                        }
                    }
                    val repetitionCount = nativeDecoder.repetitionCount
                    val firstFrame = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                    val firstResult = nativeDecoder.nthFrame(0, firstFrame)
                    if (firstResult != 0) {
                        firstFrame.recycle()
                        return null
                    }
                    val drawable = AnimatedAvifDrawable(
                        encodedBuffer = byteBuffer.asReadOnlyBuffer(),
                        frameWidth = targetWidth,
                        frameHeight = targetHeight,
                        frameCount = frameCount,
                        frameDurationsMs = durationsMs,
                        repetitionCount = repetitionCount,
                        initialFrame = firstFrame,
                    )
                    return DecodeResult(
                        image = drawable.asImage(shareable = false),
                        isSampled = isSampled,
                    )
                }
            } finally {
                nativeDecoder.release()
            }
        }

        byteBuffer.rewind()
        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        if (!AvifDecoder.decode(byteBuffer, bytes.size, bitmap)) {
            bitmap.recycle()
            return null
        }

        return DecodeResult(
            image = bitmap.asImage(),
            isSampled = isSampled,
        )
    }

    class Factory : Decoder.Factory {
        override fun create(
            result: SourceFetchResult,
            options: Options,
            imageLoader: ImageLoader
        ): Decoder? {
            val mimeType = result.mimeType
            if (mimeType != null && (mimeType.equals("image/avif", ignoreCase = true) ||
                    mimeType.equals("image/avif-sequence", ignoreCase = true))) {
                return AvifCoilDecoder(result.source, options)
            }
            val source = result.source.source()
            if (!source.request(16)) return null
            val head = source.buffer.peek()
            val boxSize = head.readInt()
            if (head.readByteString(4).utf8() != "ftyp") return null
            val ftypSize = boxSize.coerceIn(16, 128)
            if (!source.request(ftypSize.toLong())) return null
            val ftyp = source.buffer.peek().readByteString(ftypSize.toLong())
            var offset = 8
            while (offset + 4 <= ftyp.size) {
                val brand = ftyp.substring(offset, offset + 4).utf8()
                if (brand == "avif" || brand == "avis") {
                    return AvifCoilDecoder(result.source, options)
                }
                offset += 4
            }
            return null
        }
    }
}

// libavif decodes on a single thread unless told otherwise, which is too slow for large animations.
// More threads than fast cores hurt: on big.LITTLE phones the extra ones land on slow cores and the
// decoder waits for them (Poco M5, 2 fast + 6 slow cores: 4 threads were ~50% slower than 2).
private val PLAYBACK_DECODE_THREADS = playbackDecodeThreads()

private fun playbackDecodeThreads(): Int {
    val cores = Runtime.getRuntime().availableProcessors()
    val capacities = IntArray(cores) { cpu ->
        runCatching { File("/sys/devices/system/cpu/cpu$cpu/cpu_capacity").readText().trim().toInt() }.getOrDefault(0)
    }
    val readable = capacities.filter { it > 0 }
    // Without readable capacities, keep the previous heuristic.
    if (readable.isEmpty()) return cores.coerceIn(1, 4)
    val strongest = readable.maxOrNull() ?: return cores.coerceIn(1, 4)
    // Cores within 75% of the strongest one count as fast.
    val fast = readable.count { it * 4 >= strongest * 3 }
    return fast.coerceIn(1, 4)
}

// Memory allowed for all the bitmaps of one playback (shown + decoding + retired + queued).
private const val PLAYBACK_BITMAP_BUDGET_BYTES = 48L * 1024 * 1024
private const val MAX_LOOKAHEAD_FRAMES = 4

private class DecodedFrame(val bitmap: Bitmap, val index: Int)

// Playback decoding is latency sensitive, so it runs on threads with a more favourable priority.
// The decoder's own worker threads inherit the priority of the thread that creates them.
private val PLAYBACK_DISPATCHER = Executors.newCachedThreadPool { runnable ->
    Thread {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        runnable.run()
    }.apply {
        name = "iris-avif-playback"
        isDaemon = true
    }
}.asCoroutineDispatcher()

private class AnimatedAvifDrawable(
    private val encodedBuffer: ByteBuffer,
    private val frameWidth: Int,
    private val frameHeight: Int,
    private val frameCount: Int,
    private val frameDurationsMs: LongArray,
    private val repetitionCount: Int,
    initialFrame: Bitmap,
) : Drawable(), Animatable {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameLock = Any()

    private var frontBitmap: Bitmap = initialFrame
    private var playbackJob: Job? = null
    @Volatile
    private var running: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + PLAYBACK_DISPATCHER)

    override fun draw(canvas: Canvas) {
        synchronized(frameLock) {
            if (!frontBitmap.isRecycled) {
                canvas.drawBitmap(frontBitmap, null, bounds, paint)
            }
        }
    }

    override fun getIntrinsicWidth(): Int = frameWidth

    override fun getIntrinsicHeight(): Int = frameHeight

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Android API 29", ReplaceWith("PixelFormat.TRANSLUCENT"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun isRunning(): Boolean = running

    override fun start() {
        if (running || frameCount <= 1) return
        running = true
        playbackJob?.cancel()
        playbackJob = scope.launch {
            val bufferCopy = encodedBuffer.duplicate().apply { rewind() }
            val decoder = runCatching { AvifDecoder.create(bufferCopy, PLAYBACK_DECODE_THREADS) }.getOrNull()
            if (decoder == null) {
                running = false
                return@launch
            }
            try {
                // libavif uses negative repetitionCount (-1 unknown, -2 infinite) for endless looping.
                val infinite = repetitionCount < 0
                val maxLoops = if (infinite) Int.MAX_VALUE else (repetitionCount + 1).coerceAtLeast(1)
                // The decoder runs ahead of the display clock through a small queue of decoded frames.
                // Key and reference frames cost several times the average; the queue absorbs those
                // spikes instead of delaying the display. Its depth is bounded by a bitmap memory budget.
                val frameBytes = frameWidth.toLong() * frameHeight * 4
                val lookahead = (PLAYBACK_BITMAP_BUDGET_BYTES / frameBytes - 3).toInt().coerceIn(1, MAX_LOOKAHEAD_FRAMES)
                // Bitmaps travel free -> decoder -> ready -> front -> retired -> free. A bitmap that has
                // just left the screen is reused only after the next swap, so HWUI never reads one that
                // is being rewritten (the cause of the repeated frames fixed in PR #263).
                val free = Channel<Bitmap>(Channel.UNLIMITED)
                repeat(lookahead + 2) { free.trySend(Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)) }
                val ready = Channel<DecodedFrame>(lookahead)

                coroutineScope {
                    val producer = launch {
                        var index = 0
                        var completedLoops = 0
                        // A fresh decoder's first nextFrame() returns frame 0 again (not 1), which repeated
                        // frame 0 and skipped the last frame on the first loop. Seek explicitly once.
                        var needsSeek = true
                        try {
                            while (isActive) {
                                val nextIndex = (index + 1) % frameCount
                                if (nextIndex == 0) {
                                    completedLoops++
                                    if (!infinite && completedLoops >= maxLoops) break
                                }
                                val target = free.receive()
                                val status = if (nextIndex == 0 || needsSeek) {
                                    needsSeek = false
                                    decoder.nthFrame(nextIndex, target)
                                } else {
                                    val seqStatus = decoder.nextFrame(target)
                                    if (seqStatus == 0) 0 else decoder.nthFrame(nextIndex, target)
                                }
                                if (status != 0) break
                                ready.send(DecodedFrame(target, nextIndex))
                                index = nextIndex
                            }
                        } finally {
                            ready.close()
                        }
                    }

                    // Display clock: frame 0 is already on screen; each following frame is due after the
                    // duration of the one shown, or as soon as it is decoded if that is later.
                    var shown = 0
                    var swapAt = SystemClock.uptimeMillis()
                    var retired: Bitmap? = null
                    while (isActive && running) {
                        val dueAt = swapAt + frameDurationsMs.getOrElse(shown) { 100L }
                        val wait = dueAt - SystemClock.uptimeMillis()
                        if (wait > 0L) delay(wait)
                        val frame = ready.receiveCatching().getOrNull() ?: break
                        if (!isActive || !running) break
                        val now = SystemClock.uptimeMillis()
                        val lateBy = now - dueAt
                        synchronized(frameLock) {
                            val previous = frontBitmap
                            frontBitmap = frame.bitmap
                            retired?.let { free.trySend(it) }
                            retired = previous
                        }
                        shown = frame.index
                        // Timer jitter keeps the timeline; a real stall restarts it (slows down, never skips).
                        swapAt = if (lateBy < 10L) dueAt else now
                        mainHandler.post {
                            if (running) invalidateSelf()
                        }
                    }
                    producer.cancel()
                }
            } finally {
                decoder.release()
                // A job cancelled by stop() must not clear the flag of a newer job started right
                // after it (the animation gate pauses and resumes pages often).
                if (playbackJob === coroutineContext[Job]) running = false
            }
        }
    }

    override fun stop() {
        running = false
        playbackJob?.cancel()
        playbackJob = null
    }

    override fun mutate(): Drawable {
        val copiedInitial = synchronized(frameLock) {
            if (!frontBitmap.isRecycled) {
                frontBitmap.copy(Bitmap.Config.ARGB_8888, true)
            } else {
                Bitmap.createBitmap(frameWidth, frameHeight, Bitmap.Config.ARGB_8888)
            }
        }
        return AnimatedAvifDrawable(
            encodedBuffer = encodedBuffer.duplicate(),
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            frameCount = frameCount,
            frameDurationsMs = frameDurationsMs,
            repetitionCount = repetitionCount,
            initialFrame = copiedInitial,
        )
    }
}
