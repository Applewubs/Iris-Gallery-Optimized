package com.iris.gallery.ui

import com.iris.gallery.data.MediaImage

/**
 * What the main photo grid will ask for: every photo with the thumbnail size its tile uses at the
 * current screen width and grid size. The grid publishes it each time its layout is recalculated, so
 * the preloader can warm the disk cache with exactly those sizes instead of guessing them (in the
 * mosaic the size depends on the row a photo ends up in, which only the layout knows).
 */
internal object ThumbnailPlan {
    class Entry(val image: MediaImage, val targetPx: Int)

    @Volatile
    var entries: List<Entry> = emptyList()
        private set

    fun publish(plan: List<Entry>) {
        entries = plan
    }
}
