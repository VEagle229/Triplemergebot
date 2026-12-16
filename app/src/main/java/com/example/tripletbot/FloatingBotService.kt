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

        // Fallback taps (fractions of the screen) used only when OCR cannot find the button.
        private const val RETRY_FALLBACK_X = 0.50f
        private const val RETRY_FALLBACK_Y = 0.85f
        private const val COLLECT_FALLBACK_X = 0.50f
        private const val COLLECT_FALLBACK_Y = 0.72f

        // "Upgrade Number" popup close button.
        private const val UPGRADE_X = 0.88f
        private const val UPGRADE_Y = 0.274f
    }

    /** loopMs = settle time after taps, stableMs = re-read gap, tapMs = press length. */
    private enum class Speed(
        val label: String, val loopMs: Long, val stableMs: Long, val tapMs: Long, val gapMs: Long
    ) {
        X1("1x", 110L, 40L, 25L, 45L),
        X2("2x", 55L, 20L, 22L, 22L),
        MAX("MAX", 28L, 10L, 18L, 10L)
    }

    private class Recovery {
        var outsideTicks = 0
        var failedMiss = 0
        var levelMiss = 0
        var upgradeTries = 0
        var adTaps = 0
        var unknownTicks = 0

        fun reset() {
            outsideTicks = 0
            failedMiss = 0
            levelMiss = 0
            upgradeTries = 0
            adTaps = 0
            unknownTicks = 0
        }
    }

    private lateinit var wm: WindowManager
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null

    @Volatile
    private var running = false

    @Volatile
    private var speed = Speed.X2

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

    private val pow3 = LongArray(30).also {
        it[0] = 1L
        for (i in 1 until 30) it[i] = it[i - 1] * 3L
    }

    // ---- UI ----
    private var widget: LinearLayout? = null
    private lateinit var widgetParams: WindowManager.LayoutParams
    private var toggleBtn: Button? = null
    private var speedBtn: Button? = null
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
        speed = Speed.values().getOrElse(CalibrationStore.prefs(this).getInt("speed", 1)) { Speed.X2 }
        // The window guard only reports now; the loop recovers on its own.
        AutoTapAccessibilityService.onAdDetected = { reason ->
            if (running) setStatus("Window: $reason")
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
            .setContentText("Use the floating widget to start or pause.")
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
            textSize = 12f
            setTextColor(Color.WHITE)
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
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
            setOnClickListener { if (running) stopBot("Paused", false) else startBot() }
        }
        val gridBtn = styledButton("🎯 SET GRID", Color.parseColor("#455A64")).apply {
            setOnClickListener { openCalibration() }
        }
        val spd = styledButton("⚡ ${speed.label}", Color.parseColor("#6A1B9A")).apply {
            setOnClickListener { cycleSpeed() }
        }
        val status = TextView(this).apply {
            text = "Ready"
            textSize = 11f
            setTextColor(Color.parseColor("#CFD8DC"))
            setPadding(dp(4), dp(4), 0, 0)
            maxWidth = dp(260)
        }
        row.addView(toggle)
        for (b in listOf(gridBtn, spd)) {
            row.addView(
                b,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { leftMargin = dp(6) }
            )
        }
        col.addView(row)
        col.addView(status)
        root.addView(handle)
        root.addView(col)

        toggleBtn = toggle
        speedBtn = spd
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

    /** Moves the widget into the empty band between the tray and the grid. */
    private fun relocateWidget() {
        val (_, sh) = CalibrationStore.screenSize(this)
        val y = cal?.tray?.bottom?.toInt()?.plus(dp(10)) ?: (sh * 0.32f).toInt()
        main.post {
            widgetParams.x = dp(8)
            widgetParams.y = y
            widget?.let { runCatching { wm.updateViewLayout(it, widgetParams) } }
            updateWidgetRect()
        }
    }

    private fun setStatus(msg: String) {
        main.post { statusTv?.text = msg }
    }

    private fun cycleSpeed() {
        val all = Speed.values()
        speed = all[(speed.ordinal + 1) % all.size]
        CalibrationStore.prefs(this).edit().putInt("speed", speed.ordinal).apply()
        speedBtn?.text = "⚡ ${speed.label}"
        setStatus("Speed ${speed.label}")
    }

    private fun refreshToggle(adDetected: Boolean) {
        val b = toggleBtn ?: return
        b.text = when {
            running -> "⏸ PAUSE"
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
        svc.armedActivity?.let {
            CalibrationStore.prefs(this).edit().putString("game_act", it).apply()
        }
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
        if (running) stopBot("Paused for calibration", false)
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

    // ------------------------------------------------------------------ helpers

    private fun gridPoint(c: Calibration, r: Int, col: Int): Pair<Float, Float> {
        val cw = c.grid.width() / BoardParser.N
        val ch = c.grid.height() / BoardParser.N
        return Pair(c.grid.left + cw * (col + 0.5f), c.grid.top + ch * (r + 0.5f))
    }

    /** Total tile mass (tray + grid). Taps and merges conserve it, so a drop means "tile in flight". */
    private fun massOf(st: BoardState): Long {
        var m = 0L
        for (v in st.tray) if (v in 1..29) m += pow3[v - 1]
        for (row in st.grid) for (v in row) if (v in 1..29) m += pow3[v - 1]
        return m
    }

    /** Tap that never hits our own widget: if the point is covered, the widget moves away. */
    private suspend fun tapAt(svc: AutoTapAccessibilityService, x: Float, y: Float, ms: Long): Boolean {
        if (widgetRect.contains(x.toInt(), y.toInt())) {
            relocateWidget()
            return false
        }
        return svc.tap(x, y, ms)
    }

    // ------------------------------------------------------------------ autonomous recovery

    /**
     * Called when the board is not visible. Returns true if it acted (tapped / pressed BACK).
     * Order: foreground watchdog, Upgrade Number popup, Level Up popup, FAILED screen, then ads.
     */
    private suspend fun recover(
        frame: Bitmap,
        svc: AutoTapAccessibilityService,
        gamePkg: String,
        sw: Int,
        sh: Int,
        rec: Recovery
    ): Boolean {
        // ---- Foreground watchdog: we must never sit outside the game ----
        val fg = svc.foregroundPackage()
        if (fg != null && fg != gamePkg && fg != packageName) {
            rec.outsideTicks++
            if (rec.outsideTicks >= 2) {
                if (rec.outsideTicks % 4 == 0) {
                    val act = CalibrationStore.prefs(this).getString("game_act", null)
                    svc.relaunchGame(gamePkg, act)
                    setStatus("Watchdog: relaunching game")
                } else {
                    svc.pressBack()
                    setStatus("Watchdog: BACK out of $fg")
                }
                return true
            }
            return false
        }
        rec.outsideTicks = 0

        val items = parser.ocrScreen(frame, sw, sh)
        val all = items.joinToString(" ") { it.text }
        val tapMs = 40L

        // ---- "Upgrade Number" popup: close with the X, never watch the ad ----
        if (all.contains("upgrade number") || (all.contains("upgrade") && all.contains("lowest tile"))) {
            rec.upgradeTries++
            val cm = resources.displayMetrics.densityDpi / 2.54f
            val pt: Pair<Float, Float> = when (rec.upgradeTries) {
                1 -> Pair(sw * UPGRADE_X, sh * UPGRADE_Y)
                2 -> Pair(sw * (UPGRADE_X + 0.02f), sh * (UPGRADE_Y - 0.01f))
                3 -> parser.findCloseIconIn(
                    frame,
                    Rect((sw * 0.62f).toInt(), (sh * 0.16f).toInt(), sw, (sh * 0.42f).toInt()),
                    cm
                ) ?: Pair(sw * UPGRADE_X, sh * UPGRADE_Y)
                else -> {
                    rec.upgradeTries = 0
                    Pair(sw * UPGRADE_X, sh * UPGRADE_Y)
                }
            }
            tapAt(svc, pt.first, pt.second, tapMs)
            setStatus("Popup: closing Upgrade Number")
            return true
        }

        // ---- LEVEL UP -> COLLECT ----
        if (all.contains("level up") || all.contains("levelup") ||
            (all.contains("level") && all.contains("collect"))
        ) {
            val btn = items.firstOrNull { it.text.trim() == "collect" }
                ?: items.firstOrNull { it.text.contains("collect") && !it.text.contains("watch") }
            if (btn != null) {
                tapAt(svc, btn.cx(), btn.cy(), tapMs)
                rec.levelMiss = 0
                setStatus("Popup: LEVEL UP → COLLECT")
                return true
            }
            rec.levelMiss++
            if (rec.levelMiss >= 4) {
                tapAt(svc, sw * COLLECT_FALLBACK_X, sh * COLLECT_FALLBACK_Y, tapMs)
                rec.levelMiss = 0
                return true
            }
            return false
        }

        // ---- FAILED -> RETRY (never REVIVE / coins) ----
        if (all.contains("failed") || all.contains("retry")) {
            val btn = items.firstOrNull { it.text.trim() == "retry" }
                ?: items.firstOrNull {
                    it.text.contains("retry") && !it.text.contains("revive") && !it.text.contains("333")
                }
            if (btn != null) {
                tapAt(svc, btn.cx(), btn.cy(), tapMs)
                rec.failedMiss = 0
                setStatus("Game over → RETRY")
                return true
            }
            rec.failedMiss++
            if (rec.failedMiss >= 6) {
                tapAt(svc, sw * RETRY_FALLBACK_X, sh * RETRY_FALLBACK_Y, tapMs)
                rec.failedMiss = 0
                return true
            }
            return false
        }

        // ---- Smart ad closer ----
        val cm = resources.displayMetrics.densityDpi / 2.54f
        val hit = findAdClose(items, frame, sw, sh, cm)
        if (hit != null) {
            rec.adTaps++
            tapAt(svc, hit.first, hit.second, tapMs)
            setStatus("Ad: close tap #${rec.adTaps}")
            return true
        }

        rec.unknownTicks++
        setStatus("Ad / unknown screen: waiting for close button…")
        // After ~30 s on an unrecognised screen, try BACK once in a while.
        if (rec.unknownTicks % 25 == 0) {
            svc.pressBack()
            return true
        }
        return false
    }

    /**
     * Looks for a way out of an ad: "Skip"/"Close" text, an X / ">>" symbol inside the
     * 1 cm border strip (1.6 cm at the top for the status bar), or an X icon found by
     * contrast in the four screen corners. A "Skip in 5" countdown is ignored.
     */
    private fun findAdClose(
        items: List<OcrItem>, frame: Bitmap, sw: Int, sh: Int, cm: Float
    ): Pair<Float, Float>? {
        val edge = cm * 1.0f
        val topEdge = cm * 1.6f
        fun inBorder(item: OcrItem): Boolean {
            val cx = item.cx()
            val cy = item.cy()
            return cx <= edge || cx >= sw - edge || cy <= topEdge || cy >= sh - edge
        }

        // Rewarded / playable ads: the X sits right after the "Reward granted" text.
        for (item in items) {
            val t = item.text.trim()
            if (t.contains("reward granted") || t.contains("reward earned")) {
                val endsWithX = t.endsWith("x") || t.endsWith("×") ||
                    t.endsWith("✕") || t.endsWith("✖")
                val x = if (endsWithX) item.rect.right - sw * 0.02f
                else item.rect.right + sw * 0.05f
                return Pair(x.coerceAtMost(sw * 0.97f), item.cy())
            }
        }

        for (item in items) {
            val t = item.text.trim().trim('(', ')', '[', ']', '|', ' ')
            if (t.isEmpty() || t.length > 16) continue
            val isSkip = t.contains("skip") && t.none { it.isDigit() }
            val isClose = t == "close" || t == "close ad" || t == "close ads"
            val isSymbol = t == "x" || t == "×" || t == "✕" || t == "✖" || t == ">>" || t == ">>|" || t == "»"
            if (isSkip || isClose || (isSymbol && inBorder(item))) {
                return Pair(item.cx(), item.cy())
            }
        }
        return parser.findCloseIcon(frame, sw, sh, cm)
    }

    // ------------------------------------------------------------------ main loop

    private suspend fun runLoop() {
        val c = cal ?: return
        val ref = headerRef
        val gamePkg = CalibrationStore.gamePackage(this) ?: return
        val (sw, sh) = CalibrationStore.screenSize(this)
        var target = CalibrationStore.target(this)
        var cycle = 0
        var idle = 0
        var unreadable = 0
        var fullTicks = 0
        var tapFails = 0
        var boardBad = 0
        var lastSig = ""
        var preTapSig: String? = null
        var tapTime = 0L
        var massFloor = -1L
        var floorSince = 0L
        val rec = Recovery()

        while (currentCoroutineContext().isActive && running) {
            val sp = speed
            val svc = AutoTapAccessibilityService.instance
            if (svc == null) {
                pauseFromLoop("Accessibility service lost")
                return
            }
            if (!svc.tapsEnabled) return // user paused
            val frame = grabFrame()
            if (frame == null) {
                delay(30)
                continue
            }

            // Layer 2: board must be visibly intact. Otherwise recover instead of pausing.
            if (!parser.quickCheck(frame, c, ref)) {
                boardBad++
                massFloor = -1L
                preTapSig = null
                lastSig = ""
                if (boardBad < 2) {
                    delay(60)
                    continue
                }
                val acted = recover(frame, svc, gamePkg, sw, sh, rec)
                delay(if (acted) 650L else 1200L)
                continue
            }
            boardBad = 0
            rec.reset()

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
                    unreadable = 0
                    val acted = recover(frame, svc, gamePkg, sw, sh, rec)
                    delay(if (acted) 650L else 1200L)
                } else {
                    delay(60)
                }
                continue
            }
            unreadable = 0

            // Tile-fly guard: total mass must not dip, and the board must have changed after a tap.
            val now = SystemClock.elapsedRealtime()
            val mass = massOf(st)
            if (massFloor >= 0 && mass < massFloor && now - floorSince < 450) {
                delay(12)
                continue
            }
            val sig = st.signature()
            if (preTapSig != null && sig == preTapSig && now - tapTime < 300) {
                delay(12)
                continue
            }
            // Act only on two identical consecutive reads.
            if (sig != lastSig) {
                lastSig = sig
                delay(sp.stableMs)
                continue
            }
            massFloor = -1L
            preTapSig = null

            val trayCount = st.tray.count { it > 0 }
            if (trayCount >= BoardParser.SLOTS) {
                fullTicks++
                if (fullTicks >= 40) {
                    fullTicks = 0
                    val acted = recover(frame, svc, gamePkg, sw, sh, rec)
                    delay(if (acted) 650L else 1200L)
                } else {
                    delay(250)
                }
                continue
            }
            fullTicks = 0

            val gridCounts = IntArray(GameSolver.MAXV)
            for (row in st.grid) for (v in row) if (v in 1 until GameSolver.MAXV) gridCounts[v]++
            val plan = solver.solve(st.tray.filter { it > 0 }.toIntArray(), gridCounts, target)
            if (plan == null) {
                idle++
                if (idle >= 8) {
                    idle = 0
                    val acted = recover(frame, svc, gamePkg, sw, sh, rec)
                    delay(if (acted) 650L else 1200L)
                } else {
                    delay(sp.loopMs)
                }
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

            var tapped = 0
            for ((i, cell) in cells.withIndex()) {
                if (!running || !svc.tapsEnabled) return
                // Layer 2 again before EVERY tap. A popup/ad appearing mid-batch ends the batch.
                val f = grabFrame()
                if (f == null || !parser.quickCheck(f, c, ref)) break
                val (x, y) = gridPoint(c, cell.first, cell.second)
                val ok = tapAt(svc, x, y, sp.tapMs)
                if (!ok) {
                    tapFails++
                    if (tapFails >= 5) {
                        tapFails = 0
                        delay(400)
                    }
                    break
                }
                tapFails = 0
                tapped++
                if (i < cells.size - 1) delay(sp.gapMs)
            }
            if (tapped > 0) {
                massFloor = mass
                floorSince = SystemClock.elapsedRealtime()
                preTapSig = sig
                tapTime = floorSince
                lastSig = ""
            }
            if (cycle % 5 == 0) setStatus("Target $target · ${speed.label} · ${plan.note}")
            delay(sp.loopMs)
        }
    }
}
