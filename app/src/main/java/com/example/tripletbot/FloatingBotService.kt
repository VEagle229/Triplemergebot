package com.example.tripletbot

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class FloatingBotService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val ACTION_STOP = "com.example.tripletbot.STOP"

        @Volatile
        var projectionActive = false

        private const val CHANNEL = "tripletbot"
        private const val NOTIF_ID = 42

        /** Pause after a tap before re-reading: lets the tile-fly animation register. */
        private const val LOOP_DELAY_MS = 110L
        private const val TAP_MS = 25L
        private const val BATCH_GAP_MS = 45L
        private const val STABLE_GAP_MS = 40L
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null

    @Volatile
    private var running = false

    // ---- capture ----
    private var projection: MediaProjection? = null
    private var reader: ImageReader? = null
    private var vdisplay: VirtualDisplay? = null
    private var frameBmp: Bitmap? = null

    // ---- solver / parser ----
    private lateinit var recognizer: TextRecognizer
    private lateinit var palette: PaletteMatcher
    private lateinit var parser: BoardParser
    private val solver = GameSolver(6)

    @Volatile
    private var cal: Calibration? = null

    @Volatile
    private var headerRef = 0

    // ---- UI ----
    private var widget: LinearLayout? = null
    private lateinit var widgetParams: WindowManager.LayoutParams
    private var toggleBtn: Button? = null
    private var statusTv: TextView? = null
    private var calibView: CalibrationOverlayView? = null

    @Volatile
    private var widgetRect = Rect()

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ lifecycle

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        palette = PaletteMatcher(CalibrationStore.prefs(this))
        parser = BoardParser(palette, recognizer)
        AutoTapAccessibilityService.onAdDetected = { reason ->
            running = false
            main.post { stopBot("Ad / window change: $reason", true) }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = readData(intent)
        if (data == null || code != Activity.RESULT_OK) {
            if (projection == null) shutdown()
            return START_NOT_STICKY
        }
        if (projection == null) setupProjection(code, data)
        if (widget == null) showWidget()
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun readData(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        else intent.getParcelableExtra(EXTRA_RESULT_DATA)
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Triplet Bot", NotificationManager.IMPORTANCE_LOW)
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Triplet Bot is ready")
            .setContentText("Use the floating widget to start or stop.")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }

    private fun shutdown() {
        running = false
        loopJob?.cancel()
        AutoTapAccessibilityService.instance?.disarm()
        closeCalibrationView()
        widget?.let { runCatching { wm.removeView(it) } }
        widget = null
        teardownCapture()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        AutoTapAccessibilityService.onAdDetected = null
        AutoTapAccessibilityService.instance?.disarm()
        scope.cancel()
        closeCalibrationView()
        widget?.let { runCatching { wm.removeView(it) } }
        widget = null
        teardownCapture()
        runCatching { recognizer.close() }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ capture

    private fun setupProjection(code: Int, data: Intent) {
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = mpm.getMediaProjection(code, data)
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post {
                    stopBot("Screen capture stopped", false)
                    teardownCapture()
                }
            }
        }, main)
        projection = p

        val (w, h) = CalibrationStore.screenSize(this)
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = r
        vdisplay = p.createVirtualDisplay(
            "tripletbot", w, h, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null
        )
        projectionActive = true
    }

    private fun teardownCapture() {
        projectionActive = false
        runCatching { vdisplay?.release() }
        vdisplay = null
        runCatching { reader?.close() }
        reader = null
        runCatching { projection?.stop() }
        projection = null
        frameBmp = null
    }

    /**
     * Returns the newest frame. A virtual display only delivers frames when the
     * screen changes, so when there is no new image the previous frame is still current.
     */
    @Synchronized
    private fun grabFrame(): Bitmap? {
        val r = reader ?: return null
        val img = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img != null) {
            try {
                val plane = img.planes[0]
                val pw = plane.rowStride / plane.pixelStride
                var b = frameBmp
                if (b == null || b.width != pw || b.height != img.height) {
                    b = Bitmap.createBitmap(pw, img.height, Bitmap.Config.ARGB_8888)
                    frameBmp = b
                }
                b!!.copyPixelsFromBuffer(plane.buffer)
            } finally {
                img.close()
            }
        }
        return frameBmp
    }

    // ------------------------------------------------------------------ widget UI

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun styledButton(label: String, color: Int): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(color, 18)
        }

    private fun showWidget() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#E6212121"), 26)
            setPadding(dp(6), dp(6), dp(12), dp(6))
        }
        val handle = TextView(this).apply {
            text = "⋮⋮"
            textSize = 22f
            setTextColor(Color.WHITE)
            setPadding(dp(8), 0, dp(10), 0)
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val toggle = styledButton("▶ START", Color.parseColor("#2E7D32")).apply {
            setOnClickListener { if (running) stopBot("Stopped", false) else startBot() }
        }
        val gridBtn = styledButton("🎯 SET GRID", Color.parseColor("#455A64")).apply {
            setOnClickListener { openCalibration() }
        }
        val status = TextView(this).apply {
            text = "Ready"
            textSize = 11f
            setTextColor(Color.parseColor("#CFD8DC"))
            setPadding(dp(4), dp(4), 0, 0)
            maxWidth = dp(230)
        }
        row.addView(toggle)
        row.addView(
            gridBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(6) }
        )
        col.addView(row)
        col.addView(status)
        root.addView(handle)
        root.addView(col)

        toggleBtn = toggle
        statusTv = status

        widgetParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(8)
            y = dp(120)
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        // Drag from the handle, the status line or the pill background.
        var sx = 0
        var sy = 0
        var tx = 0f
        var ty = 0f
        val dragger = View.OnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    sx = widgetParams.x
                    sy = widgetParams.y
                    tx = e.rawX
                    ty = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    widgetParams.x = sx + (e.rawX - tx).toInt()
                    widgetParams.y = sy + (e.rawY - ty).toInt()
                    runCatching { wm.updateViewLayout(root, widgetParams) }
                    updateWidgetRect()
                }
            }
            true
        }
        handle.setOnTouchListener(dragger)
        status.setOnTouchListener(dragger)
        root.setOnTouchListener(dragger)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateWidgetRect() }

        wm.addView(root, widgetParams)
        widget = root
        refreshToggle(false)
    }

    private fun updateWidgetRect() {
        val r = widget ?: return
        widgetRect = Rect(
            widgetParams.x, widgetParams.y,
            widgetParams.x + r.width, widgetParams.y + r.height
        )
    }

    private fun setStatus(msg: String) {
        main.post { statusTv?.text = msg }
    }

    private fun refreshToggle(adDetected: Boolean) {
        val b = toggleBtn ?: return
        b.text = when {
            running -> "⏸ STOP"
            adDetected -> "▶ START (Ad Detected)"
            else -> "▶ START"
        }
        b.background = rounded(Color.parseColor(if (running) "#D32F2F" else "#2E7D32"), 18)
    }

    // ------------------------------------------------------------------ start / stop

    private fun startBot() {
        val svc = AutoTapAccessibilityService.instance
        if (svc == null) {
            setStatus("Enable the Accessibility service")
            return
        }
        if (!projectionActive) {
            setStatus("Grant screen capture in the app")
            return
        }
        val gamePkg = CalibrationStore.gamePackage(this)
        val ref = CalibrationStore.headerRef(this)
        if (!CalibrationStore.isCalibrated(this) || gamePkg == null || ref == null) {
            setStatus("Tap 🎯 SET GRID inside the game first")
            return
        }
        if (svc.foregroundPackage() != gamePkg) {
            setStatus("Open the game first")
            return
        }
        val (w, h) = CalibrationStore.screenSize(this)
        cal = CalibrationStore.load(this, w, h)
        headerRef = ref
        updateWidgetRect()

        svc.arm(gamePkg)
        running = true
        refreshToggle(false)
        setStatus("Running…")
        loopJob?.cancel()
        loopJob = scope.launch { runLoop() }
    }

    /** Main-thread stop: cancels the loop and kills every pending tap. */
    private fun stopBot(msg: String, adDetected: Boolean) {
        running = false
        loopJob?.cancel()
        loopJob = null
        AutoTapAccessibilityService.instance?.disarm()
        setStatus(msg)
        refreshToggle(adDetected)
    }

    private fun pauseFromLoop(msg: String) {
        running = false
        AutoTapAccessibilityService.instance?.disarm()
        main.post { stopBot(msg, false) }
    }

    // ------------------------------------------------------------------ calibration

    private fun openCalibration() {
        if (running) stopBot("Stopped for calibration", false)
        if (!projectionActive) {
            setStatus("Grant screen capture first")
            return
        }
        if (calibView != null) return
        val (w, h) = CalibrationStore.screenSize(this)
        val initial = CalibrationStore.load(this, w, h)
        val v = CalibrationOverlayView(
            this, initial,
            onSave = { c -> finishCalibration(c, w, h) },
            onCancel = { closeCalibrationView() }
        )
        val lp = WindowManager.LayoutParams(
            w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        widget?.visibility = View.GONE
        wm.addView(v, lp)
        calibView = v
    }

    private fun closeCalibrationView() {
        calibView?.let { runCatching { wm.removeView(it) } }
        calibView = null
        widget?.visibility = View.VISIBLE
    }

    private fun finishCalibration(c: Calibration, w: Int, h: Int) {
        CalibrationStore.save(this, c, w, h)
        closeCalibrationView()
        setStatus("Saving…")
        // Wait for the overlay to disappear from the capture, then sample the clean screen.
        main.postDelayed({
            val svc = AutoTapAccessibilityService.instance
            val pkg = svc?.foregroundPackage()
            val frame = grabFrame()
            when {
                svc == null -> setStatus("Enable Accessibility, then calibrate again")
                pkg == null || pkg == packageName ->
                    setStatus("Open the game, then calibrate again")
                frame == null -> setStatus("No frame captured, try again")
                else -> {
                    CalibrationStore.setHeaderRef(this, parser.sampleHeaderRef(frame, c.header))
                    CalibrationStore.setGamePackage(this, pkg)
                    setStatus("Grid saved ✓  Game: $pkg")
                }
            }
        }, 350)
    }

    // ------------------------------------------------------------------ main loop

    private fun gridPoint(c: Calibration, r: Int, col: Int): Pair<Float, Float> {
        val cw = c.grid.width() / BoardParser.N
        val ch = c.grid.height() / BoardParser.N
        return Pair(c.grid.left + cw * (col + 0.5f), c.grid.top + ch * (r + 0.5f))
    }

    private suspend fun runLoop() {
        val c = cal ?: return
        val ref = headerRef
        var target = CalibrationStore.target(this)
        var cycle = 0
        var idle = 0
        var unreadable = 0
        var tapFails = 0
        var lastSig = ""

        while (currentCoroutineContext().isActive && running) {
            val t0 = SystemClock.elapsedRealtime()
            val svc = AutoTapAccessibilityService.instance
            if (svc == null || !svc.tapsEnabled) {
                pauseFromLoop("Guard tripped or accessibility lost")
                return
            }
            val frame = grabFrame()
            if (frame == null) {
                delay(30)
                continue
            }

            // Layer 2: board must be visibly intact before we even read it.
            if (!parser.quickCheck(frame, c, ref)) {
                pauseFromLoop("Board hidden (ad / popup) - paused")
                return
            }

            val st = parser.parse(frame, c)
            if (cycle % 30 == 0) {
                parser.readTarget(frame, c.header)?.let {
                    if (it != target) {
                        target = it
                        CalibrationStore.setTarget(this, it)
                    }
                }
            }
            cycle++

            if (st.unknownTray > 0 || st.unknownGrid > 6) {
                unreadable++
                if (unreadable > 8) {
                    pauseFromLoop("Cannot read tiles - recalibrate")
                    return
                }
                delay(80)
                continue
            }
            unreadable = 0

            // Let tile-fly animations settle: act only on two identical consecutive reads.
            val sig = st.signature()
            if (sig != lastSig) {
                lastSig = sig
                delay(STABLE_GAP_MS)
                continue
            }

            val trayCount = st.tray.count { it > 0 }
            if (trayCount >= BoardParser.SLOTS) {
                pauseFromLoop("Tray full - game over?")
                return
            }

            val gridCounts = IntArray(GameSolver.MAXV)
            for (row in st.grid) for (v in row) if (v in 1 until GameSolver.MAXV) gridCounts[v]++
            val plan = solver.solve(st.tray.filter { it > 0 }.toIntArray(), gridCounts, target)
            if (plan == null) {
                idle++
                if (idle >= 8) {
                    pauseFromLoop("No moves found - paused")
                    return
                }
                delay(LOOP_DELAY_MS)
                continue
            }
            idle = 0

            val cells = ArrayList<Pair<Int, Int>>()
            loop@ for (r in 0 until BoardParser.N) {
                for (col in 0 until BoardParser.N) {
                    if (st.grid[r][col] == plan.value) {
                        cells.add(Pair(r, col))
                        if (cells.size >= plan.count) break@loop
                    }
                }
            }

            for ((i, cell) in cells.withIndex()) {
                if (!running || !svc.tapsEnabled) return
                // Layer 2 again before EVERY tap.
                val f = grabFrame()
                if (f == null || !parser.quickCheck(f, c, ref)) {
                    pauseFromLoop("Board hidden before tap - paused")
                    return
                }
                val (x, y) = gridPoint(c, cell.first, cell.second)
                val wr = widgetRect
                if (wr.contains(x.toInt(), y.toInt())) {
                    pauseFromLoop("Widget covers the grid - move it")
                    return
                }
                val ok = svc.tap(x, y, TAP_MS)
                if (!ok) {
                    tapFails++
                    if (!running || !svc.tapsEnabled) return
                    if (tapFails >= 3) {
                        pauseFromLoop("Taps are failing - paused")
                        return
                    }
                    break
                }
                tapFails = 0
                if (i < cells.size - 1) delay(BATCH_GAP_MS)
            }
            lastSig = "" // force a fresh stable read after tapping

            val spent = SystemClock.elapsedRealtime() - t0
            delay((LOOP_DELAY_MS + 40 - spent).coerceAtLeast(60L))
            setStatus("Target $target · ${plan.note}")
        }
    }
}
