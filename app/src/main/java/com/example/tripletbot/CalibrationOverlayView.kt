package com.example.tripletbot

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Screen-pixel rectangles for the three things the bot must see. */
data class Calibration(val tray: RectF, val grid: RectF, val header: RectF)

object CalibrationStore {
    private const val FILE = "triplet_bot_prefs"

    fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun screenSize(ctx: Context): Pair<Int, Int> {
        val b = ctx.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        return b.width() to b.height()
    }

    private fun rect(
        p: SharedPreferences, key: String, w: Int, h: Int,
        dl: Float, dt: Float, dr: Float, db: Float
    ): RectF =
        if (p.contains("$key.l")) {
            RectF(
                p.getFloat("$key.l", dl) * w, p.getFloat("$key.t", dt) * h,
                p.getFloat("$key.r", dr) * w, p.getFloat("$key.b", db) * h
            )
        } else RectF(dl * w, dt * h, dr * w, db * h)

    /** Defaults are derived from a 720x1600 screenshot of the game. */
    fun load(ctx: Context, w: Int, h: Int): Calibration {
        val p = prefs(ctx)
        return Calibration(
            tray = rect(p, "tray", w, h, 0.123f, 0.2525f, 0.778f, 0.302f),
            grid = rect(p, "grid", w, h, 0.137f, 0.530f, 0.852f, 0.853f),
            header = rect(p, "header", w, h, 0.40f, 0.0625f, 0.60f, 0.1125f)
        )
    }

    fun save(ctx: Context, c: Calibration, w: Int, h: Int) {
        val e = prefs(ctx).edit()
        fun put(key: String, r: RectF) {
            e.putFloat("$key.l", r.left / w)
            e.putFloat("$key.t", r.top / h)
            e.putFloat("$key.r", r.right / w)
            e.putFloat("$key.b", r.bottom / h)
        }
        put("tray", c.tray)
        put("grid", c.grid)
        put("header", c.header)
        e.putBoolean("calibrated", true)
        e.apply()
    }

    fun isCalibrated(ctx: Context) = prefs(ctx).getBoolean("calibrated", false)

    fun headerRef(ctx: Context): Int? {
        val p = prefs(ctx)
        return if (p.contains("header_ref")) p.getInt("header_ref", 0) else null
    }

    fun setHeaderRef(ctx: Context, rgb: Int) = prefs(ctx).edit().putInt("header_ref", rgb).apply()

    fun gamePackage(ctx: Context): String? = prefs(ctx).getString("game_pkg", null)
    fun setGamePackage(ctx: Context, pkg: String) =
        prefs(ctx).edit().putString("game_pkg", pkg).apply()

    fun target(ctx: Context): Int = prefs(ctx).getInt("target", 7)
    fun setTarget(ctx: Context, v: Int) = prefs(ctx).edit().putInt("target", v).apply()
}

/**
 * Full-screen translucent overlay with three draggable / resizable boxes:
 * the 6-slot tray, the 5x5 grid and the TARGET pill.
 * Drag a box to move it, drag its round handle (bottom-right) to resize it.
 */
class CalibrationOverlayView(
    context: Context,
    initial: Calibration,
    private val onSave: (Calibration) -> Unit,
    private val onCancel: () -> Unit
) : View(context) {

    private val boxes = arrayOf(RectF(initial.tray), RectF(initial.grid), RectF(initial.header))
    private val labels = arrayOf("1 TRAY (6 slots)", "2 GRID (5x5)", "3 TARGET pill")
    private val fills = intArrayOf(
        Color.argb(70, 255, 179, 0), Color.argb(55, 0, 200, 83), Color.argb(80, 41, 121, 255)
    )
    private val strokes = intArrayOf(
        Color.rgb(255, 179, 0), Color.rgb(0, 200, 83), Color.rgb(41, 121, 255)
    )

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 32f
        setShadowLayer(5f, 0f, 0f, Color.BLACK)
    }
    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 38f
        textAlign = Paint.Align.CENTER
    }

    private val handleR = 30f
    private val saveRect = RectF()
    private val cancelRect = RectF()

    private var drag = -1
    private var resizing = false
    private var lx = 0f
    private var ly = 0f
    private var btnDown = 0

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val y = h * 0.42f
        val half = min(w * 0.42f, 320f)
        saveRect.set(w / 2f - half - 10f, y, w / 2f - 10f, y + 110f)
        cancelRect.set(w / 2f + 10f, y, w / 2f + half + 10f, y + 110f)
    }

    override fun onDraw(canvas: Canvas) {
        for (i in boxes.indices) {
            val b = boxes[i]
            fillPaint.color = fills[i]
            canvas.drawRect(b, fillPaint)
            linePaint.color = strokes[i]
            canvas.drawRect(b, linePaint)

            when (i) {
                0 -> for (k in 1 until 6) {
                    val x = b.left + b.width() * k / 6f
                    canvas.drawLine(x, b.top, x, b.bottom, linePaint)
                }
                1 -> for (k in 1 until 5) {
                    val x = b.left + b.width() * k / 5f
                    val y = b.top + b.height() * k / 5f
                    canvas.drawLine(x, b.top, x, b.bottom, linePaint)
                    canvas.drawLine(b.left, y, b.right, y, linePaint)
                }
            }
            canvas.drawText(labels[i], b.left + 8f, max(36f, b.top - 10f), textPaint)

            fillPaint.color = strokes[i]
            canvas.drawCircle(b.right, b.bottom, handleR, fillPaint)
        }

        canvas.drawText(
            "Drag boxes onto the game. Drag the dot to resize.",
            24f, height * 0.36f, textPaint
        )
        canvas.drawText(
            "Each grid cell / tray slot must sit on one tile.",
            24f, height * 0.36f + 44f, textPaint
        )

        fillPaint.color = Color.rgb(46, 125, 50)
        canvas.drawRoundRect(saveRect, 24f, 24f, fillPaint)
        canvas.drawText("SAVE", saveRect.centerX(), saveRect.centerY() + 13f, btnTextPaint)
        fillPaint.color = Color.rgb(198, 40, 40)
        canvas.drawRoundRect(cancelRect, 24f, 24f, fillPaint)
        canvas.drawText("CANCEL", cancelRect.centerX(), cancelRect.centerY() + 13f, btnTextPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val x = e.x
        val y = e.y
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lx = x
                ly = y
                drag = -1
                resizing = false
                btnDown = 0
                if (saveRect.contains(x, y)) {
                    btnDown = 1
                } else if (cancelRect.contains(x, y)) {
                    btnDown = 2
                } else {
                    for (i in boxes.indices) {
                        val b = boxes[i]
                        if (hypot(x - b.right, y - b.bottom) <= handleR * 1.8f) {
                            drag = i
                            resizing = true
                            break
                        }
                    }
                    if (drag < 0) {
                        for (i in intArrayOf(0, 2, 1)) {
                            if (boxes[i].contains(x, y)) {
                                drag = i
                                break
                            }
                        }
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> if (drag >= 0) {
                val b = boxes[drag]
                if (resizing) {
                    b.right = max(b.left + 80f, min(x, width.toFloat()))
                    b.bottom = max(b.top + 40f, min(y, height.toFloat()))
                } else {
                    b.offset(x - lx, y - ly)
                    if (b.left < 0f) b.offset(-b.left, 0f)
                    if (b.top < 0f) b.offset(0f, -b.top)
                    if (b.right > width) b.offset(width - b.right, 0f)
                    if (b.bottom > height) b.offset(0f, height - b.bottom)
                }
                lx = x
                ly = y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                if (btnDown == 1 && saveRect.contains(x, y)) emitSave()
                else if (btnDown == 2 && cancelRect.contains(x, y)) onCancel()
                drag = -1
                btnDown = 0
            }
        }
        return true
    }

    private fun emitSave() {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        fun shifted(r: RectF) =
            RectF(r.left + loc[0], r.top + loc[1], r.right + loc[0], r.bottom + loc[1])
        onSave(Calibration(shifted(boxes[0]), shifted(boxes[1]), shifted(boxes[2])))
    }
}
