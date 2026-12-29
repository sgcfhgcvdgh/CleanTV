package com.cleantv.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** Opens the real Live TV screen at TV size with made-up channels, and works it with the remote. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w960dp-h540dp-land-xhdpi")
class LiveScreenTest {
    private val min = 60_000L

    private fun prepare() {
        val app = RuntimeEnvironment.getApplication()
        Prefs(app).apply { server = "http://127.0.0.1:9"; username = "u"; password = "p" }
        val names = listOf(
            "One HD", "Two FHD", "Three HD", "News 24", "Sports Main Event Football and Cricket Extra Channel", "Movies Premiere",
            "Drama", "Comedy Central Extra +1", "Documentary World", "Kids", "Music Hits", "Arts",
        )
        val cats = listOf(Category("1", "Entertainment"), Category("2", "Entertainment HD"))
        val lib = ChannelGrouper.group(cats, names.mapIndexed { i, n -> Stream(i + 1, n, if (i == 4) "2" else "1", "http://127.0.0.1:9/$i.png", i) })
        ChannelCache.write(lib)
        val now = System.currentTimeMillis()
        val base = GuideModel.floorHalfHour(now)
        val lengths = listOf(30, 60, 45, 90, 15, 120)
        val root = org.json.JSONObject()
        names.indices.filter { it != 6 }.forEach { i ->
            var t = base - (i % 3) * 10 * min
            val arr = org.json.JSONArray()
            repeat(10) { n ->
                val end = t + lengths[(i + n) % lengths.size] * min
                arr.put(org.json.JSONArray().put("Programme ${'A' + n} on ${names[i]}").put("What happens in this one, told in a sentence or two so the panel has something to show.").put(t).put(end))
                t = end
            }
            root.put("${i + 1}", org.json.JSONObject().put("t", now).put("p", arr))
        }
        Net.file("epg_snapshot.json")!!.writeText(root.toString())
    }

    private fun settle() = repeat(12) {
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
        Thread.sleep(40)
    }

    @Test
    fun guideWorksWithTheRemote() {
        prepare()
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        val a = Robolectric.buildActivity(LiveActivity::class.java).setup().get()
        fun press(code: Int) {
            // On a TV the system moves the focus when the screen doesn't use an arrow itself.
            if (!a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))) {
                val way = when (code) {
                    KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
                    KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
                    KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                    KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                    else -> 0
                }
                if (way != 0) a.window.currentFocus?.focusSearch(way)?.requestFocus(way)
            }
            a.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
            settle()
        }
        fun shot(name: String) {
            val v = a.window.decorView
            val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(b))
            File("build/screens").apply { mkdirs() }.resolve("$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        fun title() = a.findViewById<TextView>(R.id.infoTitle).text.toString()
        val grid = a.findViewById<RecyclerView>(R.id.grid)
        fun row() = a.window.currentFocus?.let { grid.findContainingViewHolder(it) }?.bindingAdapterPosition ?: -1

        settle()
        shot("1-categories")
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("▶ goes into the guide, not ${a.window.currentFocus} of ${grid.childCount} rows, touch ${grid.isInTouchMode}", 0, row())
        val first = title()
        shot("2-now")
        press(KeyEvent.KEYCODE_DPAD_UP)
        assertEquals("▲ stays on the first channel", 0, row())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertNotEquals("▶ moves to the next programme", first, title())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals(1, row())
        shot("3-later")
        press(KeyEvent.KEYCODE_BACK)
        assertTrue("Back returns to now without leaving", !a.isFinishing && row() == 1)
        repeat(3) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        val name = a.window.currentFocus!!.findViewById<TextView>(R.id.name)
        assertTrue("long names are never cut", (0 until name.lineCount).all { name.layout.getEllipsisCount(it) == 0 } && name.height >= name.layout.height)
        shot("4-long-name")
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertEquals("◀ from now goes to the categories", -1, row())
        assertTrue(a.findViewById<View>(R.id.categories).hasFocus())
    }
}
