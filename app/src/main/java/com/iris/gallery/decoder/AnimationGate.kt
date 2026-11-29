package com.iris.gallery.decoder

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import coil3.DrawableImage
import coil3.Extras
import coil3.asImage
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.SuccessResult
import java.util.Collections
import java.util.WeakHashMap

/**
 * Lets the UI decide when an animated image is allowed to play.
 *
 * The viewer pager composes the neighbouring pages so swipes feel instant, but their animated
 * images (AVIF, GIF, WebP, APNG) would otherwise decode and draw off screen. A request carries a
 * gate as an extra; while it is closed the image stays on its first frame, and it starts playing
 * as soon as the gate opens.
 */
internal class AnimationGate(open: Boolean) {

    fun interface Listener {
        fun onGateChanged(open: Boolean)
    }

    // Weak keys so a gate never keeps an abandoned drawable alive.
    private val listeners: MutableSet<Listener> =
        Collections.newSetFromMap(WeakHashMap<Listener, Boolean>())

    @Volatile
    var isOpen: Boolean = open
        private set

    fun setOpen(open: Boolean) {
        val toNotify = synchronized(listeners) {
            if (isOpen == open) return
            isOpen = open
            listeners.toList()
        }
        toNotify.forEach { it.onGateChanged(open) }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) { listeners.add(listener) }
    }
}

/** Request extra that carries the [AnimationGate] for an image request. */
internal val AnimationGateKey = Extras.Key<AnimationGate?>(default = null)

/**
 * Wraps any animated drawable so that `start()` only reaches it while the gate is open.
 * When the gate closes the animation is stopped, and it resumes on open if it was requested.
 */
internal class GatedAnimatableDrawable(
    private val inner: Drawable,
    private val gate: AnimationGate,
) : Drawable(), Animatable, Drawable.Callback, AnimationGate.Listener {

    private val animatable = inner as Animatable

    @Volatile
    private var wantsRunning = false

    init {
        inner.callback = this
        gate.addListener(this)
    }

    override fun start() {
        wantsRunning = true
        if (gate.isOpen) animatable.start()
    }

    override fun stop() {
        wantsRunning = false
        animatable.stop()
    }

    override fun isRunning(): Boolean = animatable.isRunning

    override fun onGateChanged(open: Boolean) {
        if (open) {
            if (wantsRunning) animatable.start()
        } else {
            animatable.stop()
        }
    }

    override fun draw(canvas: Canvas) {
        inner.draw(canvas)
    }

    override fun onBoundsChange(bounds: Rect) {
        inner.bounds = bounds
    }

    override fun getIntrinsicWidth(): Int = inner.intrinsicWidth

    override fun getIntrinsicHeight(): Int = inner.intrinsicHeight

    override fun setAlpha(alpha: Int) {
        inner.alpha = alpha
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        inner.colorFilter = colorFilter
    }

    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = inner.opacity

    override fun mutate(): Drawable {
        val mutated = inner.mutate()
        return if (mutated === inner) this else GatedAnimatableDrawable(mutated, gate)
    }

    override fun invalidateDrawable(who: Drawable) {
        invalidateSelf()
    }

    override fun scheduleDrawable(who: Drawable, what: Runnable, time: Long) {
        scheduleSelf(what, time)
    }

    override fun unscheduleDrawable(who: Drawable, what: Runnable) {
        unscheduleSelf(what)
    }
}

/**
 * Wraps the animated result of any request that carries an [AnimationGateKey] extra. Requests
 * without the extra, and static images, are returned untouched.
 */
internal class AnimationGateInterceptor : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val result = chain.proceed()
        val gate = chain.request.extras[AnimationGateKey] ?: return result
        if (result !is SuccessResult) return result
        val drawable = (result.image as? DrawableImage)?.drawable ?: return result
        if (drawable !is Animatable) return result
        val gated = GatedAnimatableDrawable(drawable, gate)
        return result.copy(image = gated.asImage(shareable = false))
    }
}
