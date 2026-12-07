package com.pragon.mobile

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowManager

/**
 * v38: Screen Orientation Controller.
 *
 * Forces the screen orientation for EVERY app, until the user switches it off. Android has no "lock rotation" API for
 * a normal app, so this uses the same trick the rotation-control apps use: a 1x1 invisible, untouchable overlay window
 * whose `screenOrientation` the system obeys for whatever is in front. Remove the window = back to the phone's normal
 * auto-rotate. Nothing else on the phone is changed (the system auto-rotate switch is not touched).
 *
 * Modes (one at a time; the "both" and "all four" modes are the combinations Android can express):
 *   portrait, portrait_rev (upside down), land_left, land_right,
 *   portrait_any (portrait + upside down, follows the sensor), land_any (both landscapes, follows the sensor),
 *   all (all four, follows the sensor)
 *
 * Window type: an accessibility overlay when Pragon's accessibility service is on (needs no extra permission),
 * otherwise the normal "display over other apps" overlay (the same permission the sidebar already uses).
 * The chosen mode is saved, and [reapply] puts it back when the sidebar or the accessibility service starts, so it
 * stays on until the user turns it off.
 */
object OrientationLock {

    class Mode(val id: String, val label: String, val short: String, val flag: Int)

    val MODES: List<Mode> = listOf(
        Mode("portrait", "Portrait (up)", "⬆ Portrait", ActivityInfo.SCREEN_ORIENTATION_PORTRAIT),
        Mode("portrait_rev", "Reverse portrait (down)", "⬇ Reverse portrait", ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT),
        Mode("land_left", "Landscape left", "⬅ Landscape left", ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE),
        Mode("land_right", "Landscape right (reverse landscape)", "➡ Landscape right", ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE),
        Mode("portrait_any", "Portrait, both ways", "↕ Both portraits", ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT),
        Mode("land_any", "Landscape, both ways", "↔ Both landscapes", ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE),
        Mode("all", "All four directions", "🔄 All four", ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR),
    )

    private const val KEY = "orient_lock"
    private val main = Handler(Looper.getMainLooper())

    private var view: View? = null
    private var wm: WindowManager? = null
    private var viaA11y = false

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("pragon", Context.MODE_PRIVATE)

    fun byId(id: String): Mode? = MODES.firstOrNull { it.id == id }

    /** The saved mode id, or "off". */
    fun current(c: Context): String {
        val v = sp(c).getString(KEY, "off") ?: "off"
        return if (byId(v) != null) v else "off"
    }

    fun isOn(c: Context): Boolean = current(c) != "off"

    fun label(c: Context): String = byId(current(c))?.label ?: "Off (auto-rotate)"

    class Result(val ok: Boolean, val msg: String)

    /** Locks the screen to [id]. Turns the lock on if it was off; changes it if it was already on. */
    fun set(c: Context, id: String): Result {
        val mode = byId(id) ?: return Result(false, "Unknown orientation.")
        val app = c.applicationContext
        val a11y = PragonAccessibilityService.instance
        if (a11y == null && !Settings.canDrawOverlays(app))
            return Result(false, "Allow \"Display over other apps\" for Pragon (or switch on its accessibility service) to control the orientation.")
        sp(app).edit().putString(KEY, id).apply()
        val err = onMainWait { place(app, mode) }
        if (err != null) {
            sp(app).edit().putString(KEY, "off").apply()
            return Result(false, "Could not lock the orientation (${err.javaClass.simpleName}).")
        }
        return Result(true, "Orientation locked: ${mode.label}. It stays until you turn it off.")
    }

    /** Back to the phone's own auto-rotate. */
    fun off(c: Context): Result {
        sp(c.applicationContext).edit().putString(KEY, "off").apply()
        onMainWait { remove() }
        return Result(true, "Orientation lock off. The phone rotates by itself again.")
    }

    /** Tapping the active mode again switches the lock off; tapping another one switches to it. */
    fun toggle(c: Context, id: String): Result = if (current(c) == id) off(c) else set(c, id)

    /** Called when Pragon's sidebar / accessibility service starts: puts a saved lock back (the window dies with the process). */
    fun reapply(c: Context) {
        val app = c.applicationContext
        val mode = byId(current(app)) ?: return
        // never throws: a refused window must not crash the service that called us
        if (Looper.myLooper() == Looper.getMainLooper()) { try { place(app, mode) } catch (_: Throwable) { } }
        else main.post { try { place(app, mode) } catch (_: Throwable) { } }
    }

    // ── window handling (main thread) ──

    /** Runs [r] on the main thread and waits for it (max 2 s), so the caller learns whether the window was really added. Returns the error, or null. */
    private fun onMainWait(r: () -> Unit): Throwable? {
        if (Looper.myLooper() == Looper.getMainLooper()) return try { r(); null } catch (e: Throwable) { e }
        val latch = java.util.concurrent.CountDownLatch(1)
        var err: Throwable? = null
        main.post { try { r() } catch (e: Throwable) { err = e } finally { latch.countDown() } }
        if (!latch.await(2, java.util.concurrent.TimeUnit.SECONDS)) return IllegalStateException("timeout")
        return err
    }

    private fun place(app: Context, mode: Mode) {
        val a11y = PragonAccessibilityService.instance
        val wantA11y = a11y != null
        val existing = view
        // same window type and still attached: only the orientation changes
        if (existing != null && wm != null && viaA11y == wantA11y && existing.isAttachedToWindow) {
            val lp = existing.layoutParams as WindowManager.LayoutParams
            lp.screenOrientation = mode.flag
            wm!!.updateViewLayout(existing, lp)
            return
        }
        remove()
        val manager = (a11y ?: app).getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = View(a11y ?: app)
        val type = if (wantA11y) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val lp = WindowManager.LayoutParams(
            1, 1, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { screenOrientation = mode.flag; gravity = android.view.Gravity.TOP or android.view.Gravity.START }
        try {
            manager.addView(v, lp)
        } catch (e: Throwable) {
            // the accessibility overlay can be refused on some phones: fall back to the normal overlay if it is allowed
            if (wantA11y && Settings.canDrawOverlays(app)) {
                val m2 = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val v2 = View(app)
                lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                m2.addView(v2, lp)
                view = v2; wm = m2; viaA11y = false
                return
            }
            throw e
        }
        view = v; wm = manager; viaA11y = wantA11y
    }

    private fun remove() {
        val v = view
        val m = wm
        view = null; wm = null
        if (v != null && m != null) try { m.removeView(v) } catch (_: Throwable) { }
    }
}
