package com.pragon.mobile

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.core.content.ContextCompat

/**
 * v38: Mirror (for a DIY projector). Shows the phone's picture flipped left-right and/or up-down, full screen, over
 * everything. VIEW ONLY: touches go to the real, unflipped screen underneath.
 *
 * How: the screen is captured with MediaProjection straight into a TextureView (GPU, no bitmap copies) and the
 * TextureView is flipped with scaleX / scaleY = -1. The TextureView sits in a full-screen, untouchable overlay window.
 *
 * IMPORTANT (feedback): if "Entire screen" is captured, the capture also contains this overlay, so the picture feeds
 * back into itself and freezes. Android 14+ lets the user pick "A single app" in its own prompt: then only that app is
 * captured, never the overlay, and the mirror works. So: choose "A single app" and pick the app to project.
 *
 * The permission prompt must be accepted every time Mirror starts (Android rule), so Mirror is never restored on its
 * own. When Mirror stops, or the prompt is cancelled, both flips go back to off, so the buttons always show the truth.
 */
class MirrorService : Service() {

    companion object {
        const val ACTION_STOP = "com.pragon.mobile.MIRROR_STOP"
        @Volatile var running = false
        @Volatile private var instance: MirrorService? = null
        private val main = Handler(Looper.getMainLooper())

        private fun sp(c: Context) = c.applicationContext.getSharedPreferences("pragon", Context.MODE_PRIVATE)
        fun flipH(c: Context) = sp(c).getBoolean("mirror_h", false)
        fun flipV(c: Context) = sp(c).getBoolean("mirror_v", false)

        /** "h=1;v=0;run=1" for the Tools screen. */
        fun state(c: Context) = "h=${if (flipH(c)) 1 else 0};v=${if (flipV(c)) 1 else 0};run=${if (running) 1 else 0}"

        /**
         * Switches one flip on or off ("h" = left-right, "v" = up-down). With neither flip left, Mirror stops.
         * With a flip on and Mirror not running, Android's capture prompt opens. Returns the message to show.
         */
        fun toggle(c: Context, which: String): String {
            val app = c.applicationContext
            var h = flipH(app); var v = flipV(app)
            if (which == "h") h = !h else if (which == "v") v = !v else return "Unknown mirror option."
            if (!h && !v) {
                sp(app).edit().putBoolean("mirror_h", false).putBoolean("mirror_v", false).apply()
                stop()
                return "Mirror off."
            }
            if (!running && PragonAccessibilityService.instance == null && !Settings.canDrawOverlays(app))
                return "Allow \"Display over other apps\" for Pragon (or switch on its accessibility service) to use Mirror."
            sp(app).edit().putBoolean("mirror_h", h).putBoolean("mirror_v", v).apply()
            val what = (if (h) "left-right" else "") + (if (h && v) " and " else "") + (if (v) "up-down" else "")
            return if (running) {
                main.post { instance?.applyFlip() }
                "Mirror: $what."
            } else {
                main.post {
                    try {
                        app.startActivity(Intent(app, MirrorConsentActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) { }
                }
                "Mirror: $what. In Android's prompt choose \"A single app\" and pick the app to project."
            }
        }

        fun stop() { main.post { instance?.stopAll() } }

        fun clear(c: Context) { sp(c).edit().putBoolean("mirror_h", false).putBoolean("mirror_v", false).apply() }
    }

    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var wm: WindowManager? = null
    private var tv: TextureView? = null
    private var surface: Surface? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopAll(); return START_NOT_STICKY }
        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        try { startInForeground() } catch (_: Exception) { }
        if (data == null || running) { if (!running) stopAll(); return START_NOT_STICKY }
        try { begin(code, data) } catch (e: Throwable) { stopAll() }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("pragon_mirror", "Mirror", NotificationManager.IMPORTANCE_LOW))
        val stopIntent = PendingIntent.getService(
            this, 3, Intent(this, MirrorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, "pragon_mirror")
            .setContentTitle("Mirror is on")
            .setContentText("Tap to stop")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(stopIntent)
            .setOngoing(true)
            .build()
        startForeground(4, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun begin(code: Int, data: Intent) {
        val a11y = PragonAccessibilityService.instance
        val useA11y = a11y != null
        if (!useA11y && !Settings.canDrawOverlays(this)) { stopAll(); return }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(code, data)
        projection = proj
        // Android 14+ needs a callback registered before capturing. onStop also fires when the user ends it from the status bar.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { main.post { stopAll() } }
        }, main)

        val manager = (a11y ?: this).getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        val view = TextureView(a11y ?: this)
        tv = view
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (display != null) return
                st.setDefaultBufferSize(w, h)
                val s = Surface(st)
                surface = s
                try {
                    display = proj.createVirtualDisplay(
                        "pragon-mirror", w, h, resources.displayMetrics.densityDpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, main
                    )
                } catch (e: Throwable) { stopAll() }
            }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                // the phone was rotated (the orientation lock or the sensor): follow the new size
                try { st.setDefaultBufferSize(w, h); display?.resize(w, h, resources.displayMetrics.densityDpi) } catch (_: Throwable) { }
            }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        applyFlip()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            if (useA11y) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        instance = this
        running = true
        try { manager.addView(view, lp) } catch (e: Throwable) { stopAll() }
    }

    /** Reads the saved flips and applies them to the picture (live, no restart). */
    private fun applyFlip() {
        val v = tv ?: return
        v.scaleX = if (flipH(this)) -1f else 1f
        v.scaleY = if (flipV(this)) -1f else 1f
    }

    private fun stopAll() {
        if (stopping) return
        stopping = true
        running = false
        instance = null
        clear(this)
        try { display?.release() } catch (_: Throwable) { }
        try { surface?.release() } catch (_: Throwable) { }
        try { tv?.let { wm?.removeView(it) } } catch (_: Throwable) { }
        try { projection?.stop() } catch (_: Throwable) { }
        tv = null; display = null; surface = null; projection = null
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { }
        stopSelf()
    }

    override fun onDestroy() {
        stopAll()
        super.onDestroy()
    }
}

/** Invisible activity that shows Android's screen-capture prompt for Mirror, then starts [MirrorService]. */
class MirrorConsentActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        // Android 14+: let the person choose "A single app" (the only mode where the mirror cannot see itself)
        val i = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
                else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(i, 4712)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 4712 && resultCode == RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this, Intent(this, MirrorService::class.java).putExtra("code", resultCode).putExtra("data", data)
            )
        } else MirrorService.clear(this)   // cancelled: do not leave a flip lit while nothing is mirrored
        finish()
    }
}
