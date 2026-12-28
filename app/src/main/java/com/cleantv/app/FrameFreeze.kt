package com.cleantv.app

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView

/**
 * Makes the switch between the Live TV preview and full screen seamless. Just before the player
 * moves, the picture on screen is copied; the other screen shows that still picture straight away,
 * and fades it out once the moved player is drawing again. No black gap in between.
 */
object FrameFreeze {
    private var frame: Bitmap? = null
    private val main = Handler(Looper.getMainLooper())

    /** Copies the picture currently on the video surface inside [root], then calls [done]. */
    fun capture(root: View, done: () -> Unit) {
        frame = null
        var finished = false
        val finish = {
            if (!finished) {
                finished = true
                done()
            }
        }
        val texture = find(root) { it is TextureView } as TextureView?
        if (texture != null) {
            frame = runCatching { texture.bitmap }.getOrNull()
            finish(); return
        }
        val surface = find(root) { it is SurfaceView } as SurfaceView?
        // Copying a SurfaceView needs Android 7 or later; older boxes simply skip the still picture.
        if (surface == null || Build.VERSION.SDK_INT < 24 || surface.width <= 0 || surface.height <= 0) {
            finish(); return
        }
        try {
            val bmp = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
            PixelCopy.request(surface, bmp, { result ->
                if (result == PixelCopy.SUCCESS) frame = bmp
                finish()
            }, main)
            main.postDelayed({ finish() }, 300)
        } catch (e: Throwable) {
            finish()
        }
    }

    /**
     * Shows the copied picture on [cover] and hides it once [engine] has drawn a few new pictures
     * (or after a short while, if the engine can't say).
     */
    fun showUntilPlaying(cover: ImageView, engine: LiveEngine) {
        val f = frame
        frame = null
        if (f == null) {
            cover.visibility = View.GONE
            return
        }
        cover.animate().cancel()
        cover.setImageBitmap(f)
        cover.alpha = 1f
        cover.visibility = View.VISIBLE
        val base = runCatching { engine.framesShown() }.getOrDefault(-1)
        val started = SystemClock.elapsedRealtime()
        val check = object : Runnable {
            override fun run() {
                if (cover.visibility != View.VISIBLE || cover.drawable == null) return
                val waited = SystemClock.elapsedRealtime() - started
                val frames = runCatching { engine.framesShown() }.getOrDefault(-1)
                val drawing = base >= 0 && frames >= base + 3
                if (drawing || waited > 3_000 || (base < 0 && waited > 900)) {
                    cover.animate().alpha(0f).setDuration(160).withEndAction {
                        cover.visibility = View.GONE
                        cover.setImageDrawable(null)
                    }.start()
                } else main.postDelayed(this, 80)
            }
        }
        main.postDelayed(check, 80)
    }

    /** Clears a still picture that's showing, e.g. when another channel starts. */
    fun clear(cover: ImageView) {
        cover.animate().cancel()
        cover.visibility = View.GONE
        cover.setImageDrawable(null)
    }

    /** First visible view under [v] (in layout order) that matches. */
    private fun find(v: View, match: (View) -> Boolean): View? {
        if (v.visibility != View.VISIBLE) return null
        if (match(v)) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i), match)?.let { return it }
        return null
    }
}
