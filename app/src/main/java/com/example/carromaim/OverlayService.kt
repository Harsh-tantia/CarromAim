package com.example.carromaim

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.hypot

class OverlayService : Service() {

    companion object {
        const val ACTION_STOP = "stop"
        private const val CHANNEL = "carrom_aim"
        private const val TAG = "CarromAim"
        private const val SCALE = 0.5f      // capture at half resolution for speed
        private const val INTERVAL_MS = 400L
        private const val HINT = "Tap Pick coin, then tap the coin you want to pot"
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vDisplay: VirtualDisplay? = null
    private var overlay: OverlayView? = null
    private var panel: View? = null
    private lateinit var overlayLp: WindowManager.LayoutParams
    private var thread: HandlerThread? = null
    private var bg: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenW = 0
    private var screenH = 0
    private var capW = 0
    private var capH = 0
    private var lastPx: IntArray? = null
    private var lastStride = 0
    private var grabBmp: Bitmap? = null

    @Volatile private var pick: PointF? = null
    @Volatile private var pickLocked = false
    private var started = false
    private var targets: Set<Int> = setOf(1, 2, 3)

    // auto-play
    @Volatile private var autoOn = false
    private val sliderPts = ArrayList<PointF>()
    @Volatile private var sliderA: PointF? = null
    @Volatile private var sliderB: PointF? = null
    private var lastScene: Scene? = null
    private var stableCount = 0
    private var nextAllowed = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (started) return START_NOT_STICKY

        val code = intent?.getIntExtra("code", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra("data", Intent::class.java) else intent?.getParcelableExtra("data")
        if (data == null) { stopSelf(); return START_NOT_STICKY }

        startAsForeground()
        started = true

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        if (prefs.getFloat("sx0", -1f) >= 0f) {
            sliderA = PointF(prefs.getFloat("sx0", 0f), prefs.getFloat("sy0", 0f))
            sliderB = PointF(prefs.getFloat("sx1", 0f), prefs.getFloat("sy1", 0f))
        }

        val mine = prefs.getInt("mine", 3)
        val base: Set<Int> = when (mine) {
            1 -> setOf(1)
            2 -> setOf(2)
            else -> setOf(1, 2)
        }
        targets = if (prefs.getBoolean("queen", true)) base + 3 else base

        val size = currentSize()
        screenW = size[0]
        screenH = size[1]
        capW = (screenW * SCALE).toInt()
        capH = (screenH * SCALE).toInt()

        thread = HandlerThread("carrom-analysis").also { it.start() }
        bg = Handler(thread!!.looper)

        try {
            setupCapture(code, data)
            setupOverlay()
            setupPanel()
        } catch (e: Exception) {
            Log.e(TAG, "setup failed", e)
            stopSelf()
            return START_NOT_STICKY
        }
        bg?.postDelayed(tick, 800)
        if (prefs.getFloat("l", -1f) < 0f) {
            bg?.postDelayed({ autoFindBoard(false) }, 2500)
        }
        return START_NOT_STICKY
    }

    // ---------------------------------------------------------------- setup

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Carrom Aim", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(
            this, 0, Intent(this, OverlayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Carrom Aim is running")
            .setContentText("Tap here to stop")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(stopPi)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(1, n)
    }

    @Suppress("DEPRECATION")
    private fun currentSize(): IntArray {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            intArrayOf(b.width(), b.height())
        } else {
            val dm = DisplayMetrics()
            wm.defaultDisplay.getRealMetrics(dm)
            intArrayOf(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun toastMain(msg: String) {
        mainHandler.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    private fun setupCapture(code: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, mainHandler)
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader = r
        vDisplay = p.createVirtualDisplay(
            "carrom-capture", capW, capH, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
    }

    private fun setupOverlay() {
        val v = OverlayView(this)
        v.configureMask(capW, capH, SCALE)
        val saved = prefs.getFloat("l", -1f)
        if (saved >= 0f) {
            v.rect.set(saved, prefs.getFloat("t", 0f), prefs.getFloat("r", 0f), prefs.getFloat("b", 0f))
        } else {
            val side = screenW * 0.9f
            val l = (screenW - side) / 2f
            val t = (screenH - side) / 2f
            v.rect.set(l, t, l + side, t + side)
        }
        v.mode = OverlayView.Mode.CALIBRATE

        overlayLp = WindowManager.LayoutParams(
            screenW, screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        overlay = v
        wm.addView(v, overlayLp)
    }

    private fun setTouchable(touchable: Boolean) {
        overlayLp.flags = if (touchable) overlayLp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        else overlayLp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        overlay?.let { wm.updateViewLayout(it, overlayLp) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setupPanel() {
        val navy = Color.rgb(10, 20, 120)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(navy)
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; x = 0; y = dp(60) }

        fun btn(label: String) = Button(this).apply {
            text = label; textSize = 11f; setTextColor(Color.rgb(255, 235, 0))
            setBackgroundColor(Color.rgb(40, 60, 170)); minWidth = 0; minimumWidth = 0
            minHeight = 0; minimumHeight = 0; setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        val handle = TextView(this).apply {
            text = "= drag ="; setTextColor(Color.rgb(255, 235, 0)); textSize = 11f
            gravity = Gravity.CENTER
        }
        var sx = 0f; var sy = 0f; var px0 = 0; var py0 = 0
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; px0 = lp.x; py0 = lp.y }
                MotionEvent.ACTION_MOVE -> {
                    lp.x = px0 + (e.rawX - sx).toInt(); lp.y = py0 + (e.rawY - sy).toInt()
                    wm.updateViewLayout(box, lp)
                }
            }
            true
        }

        val bCal = btn("Save")
        val bAuto = btn("Find board")
        val bPick = btn("Pick coin")
        val bClear = btn("Clear")
        val bStop = btn("Stop")
        val bSlider = btn("Set slider")
        val bShoot = btn("Shoot now")
        val bAutoPlay = btn("Auto: OFF")

        bCal.setOnClickListener {
            val o = overlay ?: return@setOnClickListener
            if (o.mode == OverlayView.Mode.CALIBRATE) {
                prefs.edit().putFloat("l", o.rect.left).putFloat("t", o.rect.top)
                    .putFloat("r", o.rect.right).putFloat("b", o.rect.bottom).apply()
                o.mode = OverlayView.Mode.RUN
                setTouchable(false)
                bCal.text = "Calibrate"
                o.setResult(emptyList(), emptyList(), HINT, null, null)
            } else {
                pick = null
                o.clearResult()
                o.mode = OverlayView.Mode.CALIBRATE
                setTouchable(true)
                bCal.text = "Save"
                bPick.text = "Pick coin"
            }
        }

        bAuto.setOnClickListener {
            val o = overlay ?: return@setOnClickListener
            if (o.mode != OverlayView.Mode.CALIBRATE) {
                Toast.makeText(this, "Tap Calibrate first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            bg?.post { autoFindBoard(true) }
        }

        bPick.setOnClickListener {
            val o = overlay ?: return@setOnClickListener
            if (o.mode == OverlayView.Mode.CALIBRATE) return@setOnClickListener
            if (o.mode == OverlayView.Mode.PICK) {
                o.mode = OverlayView.Mode.RUN
                setTouchable(false)
                bPick.text = "Pick coin"
                o.setResult(emptyList(), emptyList(), if (pick == null) HINT else "", null, null)
                bg?.post { runAnalysis() }
            } else {
                o.clearResult()
                o.mode = OverlayView.Mode.PICK
                setTouchable(true)
                bPick.text = "Cancel"
            }
        }

        bClear.setOnClickListener {
            val o = overlay ?: return@setOnClickListener
            pick = null
            pickLocked = false
            if (o.mode == OverlayView.Mode.PICK) {
                o.mode = OverlayView.Mode.RUN
                setTouchable(false)
                bPick.text = "Pick coin"
            }
            if (o.mode == OverlayView.Mode.RUN) o.setResult(emptyList(), emptyList(), HINT, null, null)
        }

        bSlider.setOnClickListener {
            val o = overlay ?: return@setOnClickListener
            if (o.mode == OverlayView.Mode.CALIBRATE) return@setOnClickListener
            sliderPts.clear()
            o.clearResult()
            o.mode = OverlayView.Mode.SLIDER
            setTouchable(true)
            o.setSliderState("Tap the LEFT end of the striker slider", ArrayList(sliderPts))
        }

        bShoot.setOnClickListener {
            bg?.post { toastMain(autoShoot()) }
        }

        bAutoPlay.setOnClickListener {
            autoOn = !autoOn
            bAutoPlay.text = if (autoOn) "Auto: ON" else "Auto: OFF"
            stableCount = 0
            lastScene = null
            nextAllowed = 0L
            if (autoOn && AutoPlayService.instance == null) {
                Toast.makeText(this, "Turn on Carrom Aim in Accessibility settings first", Toast.LENGTH_LONG).show()
            }
        }

        bStop.setOnClickListener { stopSelf() }

        overlay?.onPick = { x, y ->
            val ov = overlay
            if (ov != null && ov.mode == OverlayView.Mode.SLIDER) {
                sliderPts.add(PointF(x, y))
                if (sliderPts.size < 2) {
                    ov.setSliderState("Now tap the RIGHT end of the slider", ArrayList(sliderPts))
                } else {
                    var a = sliderPts[0]
                    var b = sliderPts[1]
                    if (a.x > b.x) { val tmp = a; a = b; b = tmp }
                    sliderA = a
                    sliderB = b
                    prefs.edit().putFloat("sx0", a.x).putFloat("sy0", a.y)
                        .putFloat("sx1", b.x).putFloat("sy1", b.y).apply()
                    ov.mode = OverlayView.Mode.RUN
                    setTouchable(false)
                    ov.setResult(emptyList(), emptyList(), "Slider saved", null, null)
                }
            } else {
                pick = PointF(x, y)
                pickLocked = false
                overlay?.let { it.mode = OverlayView.Mode.RUN }
                setTouchable(false)
                bPick.text = "Pick coin"
                bg?.post { runAnalysis() }
            }
        }

        box.addView(handle)
        box.addView(bCal)
        box.addView(bAuto)
        box.addView(bPick)
        box.addView(bClear)
        box.addView(bSlider)
        box.addView(bShoot)
        box.addView(bAutoPlay)
        box.addView(bStop)
        panel = box
        wm.addView(box, lp)
    }

    // ------------------------------------------------------------- analysis

    private val tick = object : Runnable {
        override fun run() {
            val m = overlay?.mode
            if (autoOn && m == OverlayView.Mode.RUN) {
                try {
                    autoTick()
                } catch (e: Exception) {
                    Log.e(TAG, "auto-play error", e)
                }
            } else if (m == OverlayView.Mode.RUN || m == OverlayView.Mode.PICK) {
                runAnalysis()
            }
            bg?.postDelayed(this, INTERVAL_MS)
        }
    }

    private fun runAnalysis() {
        try {
            analyzeOnce()
        } catch (e: Exception) {
            Log.e(TAG, "analysis error", e)
        }
    }

    private fun grab() {
        val img = reader?.acquireLatestImage() ?: return
        try {
            val plane = img.planes[0]
            val bw = plane.rowStride / plane.pixelStride
            val old = grabBmp
            val bmp: Bitmap
            if (old == null || old.width != bw || old.height != img.height) {
                bmp = Bitmap.createBitmap(bw, img.height, Bitmap.Config.ARGB_8888)
                grabBmp = bmp
            } else {
                bmp = old
            }
            bmp.copyPixelsFromBuffer(plane.buffer)
            val oldPx = lastPx
            val arr: IntArray = if (oldPx != null && oldPx.size == bw * img.height) oldPx else IntArray(bw * img.height)
            bmp.getPixels(arr, 0, bw, 0, 0, bw, img.height)
            lastPx = arr
            lastStride = bw
        } finally {
            img.close()
        }
    }

    private fun autoFindBoard(announce: Boolean) {
        val o = overlay ?: return
        if (o.mode != OverlayView.Mode.CALIBRATE) return
        try {
            grab()
            val px = lastPx
            if (px == null) {
                if (announce) toastMain("No screen picture yet - open the game and try again")
                return
            }
            val r = BoardFinder.find(px, lastStride, capW, capH)
            if (r == null) {
                if (announce) toastMain("Board not found - open the game, or fit the box by hand")
                return
            }
            val sr = RectF(r.left / SCALE, r.top / SCALE, r.right / SCALE, r.bottom / SCALE)
            o.post {
                if (o.mode == OverlayView.Mode.CALIBRATE) {
                    o.rect.set(sr)
                    o.invalidate()
                }
            }
            toastMain("Board found - check the box, then tap Save")
        } catch (e: Exception) {
            Log.e(TAG, "auto board failed", e)
        }
    }

    private fun analyzeOnce() {
        val o = overlay ?: return
        val mode = o.mode
        if (mode == OverlayView.Mode.CALIBRATE) return
        val pk = pick
        if (mode == OverlayView.Mode.RUN && pk == null) return

        val size = currentSize()
        if (size[0] != screenW || size[1] != screenH) {
            toastMain("Screen rotated - open Carrom Aim and start again")
            mainHandler.post { stopSelf() }
            return
        }

        grab()
        val px = lastPx ?: return
        val rect = RectF(o.rect)

        val l = (rect.left * SCALE).toInt().coerceIn(0, capW - 2)
        val t = (rect.top * SCALE).toInt().coerceIn(0, capH - 2)
        val w = (rect.width() * SCALE).toInt().coerceAtMost(capW - l)
        val h = (rect.height() * SCALE).toInt().coerceAtMost(capH - t)
        if (w < 60 || h < 60) return

        val det = Detector.detect(px, lastStride, l, t, w, h, o.mask, capW)

        // convert to screen pixels relative to the board rectangle
        val offX = l / SCALE - rect.left
        val offY = t / SCALE - rect.top
        val rc = det.coinR / SCALE
        val discs = det.coins.map { Disc(it.x / SCALE + offX, it.y / SCALE + offY, it.r / SCALE, it.type) }
        val sd = det.striker
        val st = if (sd != null) Disc(sd.x / SCALE + offX, sd.y / SCALE + offY, sd.r / SCALE, sd.type) else null

        if (mode == OverlayView.Mode.PICK) {
            o.post { if (o.mode == OverlayView.Mode.PICK) o.setResult(discs, emptyList(), "", null, st) }
            return
        }
        if (pk == null) return

        val lx = pk.x - rect.left
        val ly = pk.y - rect.top
        val near = discs.minByOrNull { hypot(it.x - lx, it.y - ly) }
        val limit = if (pickLocked) rc * 1.3f else rc * 3f

        var status = ""
        var chosen: Disc? = null
        var shots: List<Shot> = emptyList()

        if (near == null || hypot(near.x - lx, near.y - ly) > limit) {
            status = "Coin not found (moved or potted). Tap Pick coin again"
        } else if (near.type !in targets) {
            status = "That coin is not in your colour (change it in the app)"
        } else {
            chosen = near
            pickLocked = true
            pick = PointF(rect.left + near.x, rect.top + near.y)
            val rs = st?.r ?: (rc * 1.3f)
            shots = ShotPlanner(rect.width(), rect.height(), rc, rs).planFor(discs, near, st)
            if (shots.isEmpty()) status = "No clear shot - this coin is blocked. Try another"
        }

        val stText = status
        val ch = chosen
        val sh = shots
        o.post { if (o.mode == OverlayView.Mode.RUN) o.setResult(discs, sh, stText, ch, st) }
    }

    // ------------------------------------------------------------- auto-play

    private class Scene(val rect: RectF, val discs: List<Disc>, val st: Disc?, val rc: Float)

    private fun scan(): Scene? {
        val o = overlay ?: return null
        grab()
        val px = lastPx ?: return null
        val rect = RectF(o.rect)
        val l = (rect.left * SCALE).toInt().coerceIn(0, capW - 2)
        val t = (rect.top * SCALE).toInt().coerceIn(0, capH - 2)
        val w = (rect.width() * SCALE).toInt().coerceAtMost(capW - l)
        val h = (rect.height() * SCALE).toInt().coerceAtMost(capH - t)
        if (w < 60 || h < 60) return null
        val det = Detector.detect(px, lastStride, l, t, w, h, o.mask, capW)
        val offX = l / SCALE - rect.left
        val offY = t / SCALE - rect.top
        val rc = det.coinR / SCALE
        val discs = det.coins.map { Disc(it.x / SCALE + offX, it.y / SCALE + offY, it.r / SCALE, it.type) }
        val sd = det.striker
        val st = if (sd != null) Disc(sd.x / SCALE + offX, sd.y / SCALE + offY, sd.r / SCALE, sd.type) else null
        return Scene(rect, discs, st, rc)
    }

    private fun sameScene(a: Scene, b: Scene): Boolean {
        if (a.discs.size != b.discs.size) return false
        val sa = a.st ?: return false
        val sb = b.st ?: return false
        if (hypot(sa.x - sb.x, sa.y - sb.y) > 3f) return false
        for (d in b.discs) {
            var ok = false
            for (e in a.discs) {
                if (hypot(d.x - e.x, d.y - e.y) < 3f) { ok = true; break }
            }
            if (!ok) return false
        }
        return true
    }

    /** Called every tick while Auto is ON: waits for a calm board with your striker in place, then shoots. */
    private fun autoTick() {
        val now = System.currentTimeMillis()
        if (now < nextAllowed) return
        val sc = scan() ?: return
        val prev = lastScene
        lastScene = sc
        if (sc.st == null || prev == null || !sameScene(prev, sc)) {
            stableCount = 0
            return
        }
        stableCount++
        if (stableCount < 3) return
        stableCount = 0
        toastMain(autoShoot())
        nextAllowed = System.currentTimeMillis() + 7000L
    }

    /** Places the striker (slider), aims and releases. Returns a short status message. */
    private fun autoShoot(): String {
        val o = overlay ?: return "Overlay not ready"
        if (o.mode != OverlayView.Mode.RUN) return "Tap Save first (leave calibrate mode)"
        val svc = AutoPlayService.instance ?: return "Turn on Carrom Aim in Accessibility settings first"
        val a = sliderA
        val b = sliderB
        val canSlide = a != null && b != null

        var goalX = -1f
        var goalCx = 0f
        var goalCy = 0f

        for (attempt in 0 until 5) {
            val sc = scan() ?: return "No screen picture yet"
            val st = sc.st ?: return "Striker not found - is it your turn?"
            val rect = sc.rect
            val planner = ShotPlanner(rect.width(), rect.height(), sc.rc, st.r)

            if (goalX < 0f) {
                var best: Shot? = null
                for (coin in sc.discs) {
                    if (coin.type !in targets) continue
                    for (s in planner.planFor(sc.discs, coin, st)) {
                        if (!canSlide && !s.fromActual) continue
                        val cur = best
                        if (cur == null || s.score > cur.score) best = s
                    }
                }
                val chosen = best ?: return "No shot found"
                goalX = chosen.striker.x
                goalCx = chosen.target.x
                goalCy = chosen.target.y
            }

            val dx = goalX - st.x
            if (abs(dx) > 0.012f * rect.width()) {
                if (a == null || b == null) return "Set the slider first (Set slider button)"
                val minX = Config.SIDE * rect.width()
                val maxX = (1f - Config.SIDE) * rect.width()
                val f0 = ((st.x - minX) / (maxX - minX)).coerceIn(0f, 1f)
                val f1 = ((goalX - minX) / (maxX - minX)).coerceIn(0f, 1f)
                svc.swipe(
                    a.x + f0 * (b.x - a.x), a.y + f0 * (b.y - a.y),
                    a.x + f1 * (b.x - a.x), a.y + f1 * (b.y - a.y), 450L
                )
                Thread.sleep(800L)
                continue
            }

            // striker is in place: plan from the real position and shoot
            val gc = sc.discs.minByOrNull { hypot(it.x - goalCx, it.y - goalCy) } ?: return "Target coin vanished"
            val fire = planner.planFor(sc.discs, gc, st).firstOrNull { it.fromActual }
                ?: return "No clear shot from the striker spot"
            o.post { if (o.mode == OverlayView.Mode.RUN) o.setResult(sc.discs, listOf(fire), "", fire.target, st) }

            val sx = rect.left + st.x
            val sy = rect.top + st.y
            var ax = fire.ghost.x - fire.striker.x
            var ay = fire.ghost.y - fire.striker.y
            val al = hypot(ax, ay)
            if (al < 1f) return "Aim direction too short"
            ax /= al
            ay /= al
            val len = prefs.getInt("dragLen", 25) / 100f * rect.width()
            val sign = if (prefs.getInt("aimMode", 1) == 1) -1f else 1f
            val ok = svc.swipe(sx, sy, sx + sign * ax * len, sy + sign * ay * len, 500L)
            return if (ok) "Shot fired (rating ${fire.rating}, ${fire.kindName})" else "Gesture was cancelled"
        }
        return "Could not place the striker - set the slider again"
    }

    // -------------------------------------------------------------- cleanup

    override fun onDestroy() {
        bg?.removeCallbacksAndMessages(null)
        if (started) {
            try { overlay?.let { wm.removeView(it) } } catch (ex: Exception) { Log.w(TAG, "remove overlay", ex) }
            try { panel?.let { wm.removeView(it) } } catch (ex: Exception) { Log.w(TAG, "remove panel", ex) }
        }
        vDisplay?.release()
        reader?.close()
        try { projection?.stop() } catch (ex: Exception) { Log.w(TAG, "stop projection", ex) }
        thread?.quitSafely()
        super.onDestroy()
    }
}
