package com.example.tripletbot

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import kotlinx.coroutines.tasks.await
import kotlin.math.abs

private fun red(c: Int) = (c shr 16) and 0xFF
private fun grn(c: Int) = (c shr 8) and 0xFF
private fun blu(c: Int) = c and 0xFF
private fun pack(r: Int, g: Int, b: Int) = (r shl 16) or (g shl 8) or b

private fun dist2(a: Int, b: Int): Int {
    val dr = red(a) - red(b)
    val dg = grn(a) - grn(b)
    val db = blu(a) - blu(b)
    return dr * dr + dg * dg + db * db
}

/** Empty tray slots (beige) and the board background are light; tiles never are. */
private fun isLight(c: Int) = minOf(red(c), grn(c), blu(c)) > 170

private fun saturation(c: Int) = maxOf(red(c), grn(c), blu(c)) - minOf(red(c), grn(c), blu(c))

/**
 * Colour -> tile number map. Seeded from the screenshot (1 orange, 2 purple,
 * 3 red, 4 green, 6 blue) and extended automatically: unknown colours are read
 * once with OCR, and after two agreeing reads the colour is stored for good.
 */
class PaletteMatcher(private val prefs: SharedPreferences) {
    private class Entry(val rgb: Int, val value: Int)

    private val entries = ArrayList<Entry>()
    private val pending = HashMap<Int, IntArray>()

    private companion object {
        const val MATCH_D2 = 60 * 60
        const val KEY = "palette"
    }

    init {
        load()
    }

    private fun seeds() {
        entries.clear()
        entries.add(Entry(pack(212, 110, 45), 1))
        entries.add(Entry(pack(170, 55, 210), 2))
        entries.add(Entry(pack(240, 60, 95), 3))
        entries.add(Entry(pack(40, 225, 45), 4))
        entries.add(Entry(pack(70, 170, 235), 6))
    }

    private fun load() {
        entries.clear()
        val s = prefs.getString(KEY, null)
        if (s.isNullOrEmpty()) {
            seeds()
            return
        }
        for (part in s.split(';')) {
            val f = part.split(',')
            if (f.size == 2) {
                val rgb = f[0].toIntOrNull()
                val v = f[1].toIntOrNull()
                if (rgb != null && v != null) entries.add(Entry(rgb, v))
            }
        }
        if (entries.isEmpty()) seeds()
    }

    @Synchronized
    fun match(rgb: Int): Int {
        var best = 0
        var bd = MATCH_D2 + 1
        for (e in entries) {
            val d = dist2(e.rgb, rgb)
            if (d < bd) {
                bd = d
                best = e.value
            }
        }
        return best
    }

    /** Records one OCR read. Returns true once the colour is confirmed and stored. */
    @Synchronized
    fun observe(rgb: Int, value: Int): Boolean {
        val key = ((red(rgb) shr 4) shl 8) or ((grn(rgb) shr 4) shl 4) or (blu(rgb) shr 4)
        val p = pending.getOrPut(key) { intArrayOf(value, 0) }
        if (p[0] != value) {
            p[0] = value
            p[1] = 1
            return false
        }
        p[1]++
        if (p[1] >= 2) {
            entries.add(Entry(rgb, value))
            if (entries.size > 60) entries.removeAt(0)
            pending.remove(key)
            persist()
            return true
        }
        return false
    }

    private fun persist() {
        prefs.edit().putString(KEY, entries.joinToString(";") { "${it.rgb},${it.value}" }).apply()
    }
}

/**
 * tray: 0 = empty, >0 = tile value, -1 = unreadable.
 * grid: same encoding, [row][col].
 */
class BoardState(
    val tray: IntArray,
    val grid: Array<IntArray>,
    val unknownTray: Int,
    val unknownGrid: Int
) {
    fun signature(): String =
        tray.joinToString(",") + "|" + grid.joinToString("/") { it.joinToString(",") }
}

/** One OCR result (a line or a single word) with its bounding box in screen pixels. */
class OcrItem(val text: String, val rect: Rect) {
    fun cx(): Float = rect.exactCenterX()
    fun cy(): Float = rect.exactCenterY()
}

class BoardParser(
    private val palette: PaletteMatcher,
    private val recognizer: TextRecognizer
) {
    companion object {
        const val SLOTS = 6
        const val N = 5
    }

    // Sample points inside a tile face, avoiding the centred white digit.
    private val dxs = floatArrayOf(-0.28f, 0.28f, -0.28f, 0.28f, -0.28f, 0.28f)
    private val dys = floatArrayOf(-0.25f, -0.25f, 0f, 0f, 0.15f, 0.15f)
    private val rs = IntArray(6)
    private val gs = IntArray(6)
    private val bs = IntArray(6)

    private fun px(bmp: Bitmap, x: Float, y: Float): Int {
        val xi = x.toInt().coerceIn(0, bmp.width - 1)
        val yi = y.toInt().coerceIn(0, bmp.height - 1)
        return bmp.getPixel(xi, yi) and 0xFFFFFF
    }

    private fun sampleTile(bmp: Bitmap, cx: Float, cy: Float, w: Float, h: Float): Int {
        for (i in 0 until 6) {
            val c = px(bmp, cx + dxs[i] * w, cy + dys[i] * h)
            rs[i] = red(c)
            gs[i] = grn(c)
            bs[i] = blu(c)
        }
        rs.sort()
        gs.sort()
        bs.sort()
        return pack((rs[2] + rs[3]) / 2, (gs[2] + gs[3]) / 2, (bs[2] + bs[3]) / 2)
    }

    /** Average colour of four points on the blue TARGET pill; stored at calibration time. */
    fun sampleHeaderRef(bmp: Bitmap, h: RectF): Int {
        var r = 0
        var g = 0
        var b = 0
        var n = 0
        for (fx in floatArrayOf(0.15f, 0.85f)) {
            for (fy in floatArrayOf(0.65f, 0.85f)) {
                val c = px(bmp, h.left + h.width() * fx, h.top + h.height() * fy)
                r += red(c)
                g += grn(c)
                b += blu(c)
                n++
            }
        }
        return pack(r / n, g / n, b / n)
    }

    /**
     * Layer 2 guard (cheap, no OCR): the TARGET pill must still have its
     * calibrated colour and every tray slot / grid cell must look like an empty
     * slot or a tile. Dimmed dialogs, ads and popups fail this.
     */
    fun quickCheck(bmp: Bitmap, cal: Calibration, headerRef: Int): Boolean {
        val h = cal.header
        var ok = 0
        for (fx in floatArrayOf(0.15f, 0.85f)) {
            for (fy in floatArrayOf(0.65f, 0.85f)) {
                val c = px(bmp, h.left + h.width() * fx, h.top + h.height() * fy)
                if (dist2(c, headerRef) <= 55 * 55) ok++
            }
        }
        if (ok < 3) return false

        val sw = cal.tray.width() / SLOTS
        val sh = cal.tray.height()
        for (i in 0 until SLOTS) {
            val c = sampleTile(bmp, cal.tray.left + sw * (i + 0.5f), cal.tray.centerY(), sw, sh)
            if (!plausible(c)) return false
        }

        val cw = cal.grid.width() / N
        val ch = cal.grid.height() / N
        var bad = 0
        for (r in 0 until N) {
            for (c in 0 until N) {
                val col = sampleTile(
                    bmp, cal.grid.left + cw * (c + 0.5f), cal.grid.top + ch * (r + 0.5f), cw, ch
                )
                if (!plausible(col)) bad++
            }
        }
        return bad <= 4
    }

    private fun plausible(c: Int) = isLight(c) || palette.match(c) > 0 || saturation(c) >= 60

    private class Pending(
        val isTray: Boolean, val idx: Int, val rgb: Int,
        val cx: Float, val cy: Float, val w: Float, val h: Float
    )

    suspend fun parse(bmp: Bitmap, cal: Calibration): BoardState {
        val tray = IntArray(SLOTS)
        val grid = Array(N) { IntArray(N) }
        val pend = ArrayList<Pending>()

        val sw = cal.tray.width() / SLOTS
        val sh = cal.tray.height()
        val ty = cal.tray.centerY()
        for (i in 0 until SLOTS) {
            val cx = cal.tray.left + sw * (i + 0.5f)
            val c = sampleTile(bmp, cx, ty, sw, sh)
            if (isLight(c)) {
                tray[i] = 0
            } else {
                val v = palette.match(c)
                if (v > 0) tray[i] = v else {
                    tray[i] = -1
                    pend.add(Pending(true, i, c, cx, ty, sw, sh))
                }
            }
        }

        val cw = cal.grid.width() / N
        val ch = cal.grid.height() / N
        for (r in 0 until N) {
            for (c in 0 until N) {
                val cx = cal.grid.left + cw * (c + 0.5f)
                val cy = cal.grid.top + ch * (r + 0.5f)
                val col = sampleTile(bmp, cx, cy, cw, ch)
                if (isLight(col)) {
                    grid[r][c] = 0
                } else {
                    val v = palette.match(col)
                    if (v > 0) grid[r][c] = v else {
                        grid[r][c] = -1
                        pend.add(Pending(false, r * N + c, col, cx, cy, cw, ch))
                    }
                }
            }
        }

        // OCR fallback only for colours we have never confirmed (max 8 crops per frame).
        var ocrBudget = 8
        for (p in pend) {
            var v = palette.match(p.rgb)
            if (v <= 0 && ocrBudget > 0) {
                ocrBudget--
                val read = ocrDigit(bmp, p)
                if (read != null && palette.observe(p.rgb, read)) v = read
            }
            val value = if (v > 0) v else -1
            if (p.isTray) tray[p.idx] = value else grid[p.idx / N][p.idx % N] = value
        }

        val unkT = tray.count { it < 0 }
        var unkG = 0
        for (row in grid) for (v in row) if (v < 0) unkG++
        return BoardState(tray, grid, unkT, unkG)
    }

    private suspend fun ocrDigit(bmp: Bitmap, p: Pending): Int? {
        val l = (p.cx - p.w * 0.42f).toInt().coerceIn(0, bmp.width - 2)
        val t = (p.cy - p.h * 0.42f).toInt().coerceIn(0, bmp.height - 2)
        val r = (p.cx + p.w * 0.42f).toInt().coerceIn(l + 1, bmp.width)
        val b = (p.cy + p.h * 0.42f).toInt().coerceIn(t + 1, bmp.height)
        val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
        return try {
            val res = recognizer.process(InputImage.fromBitmap(crop, 0)).await()
            Regex("\\d{1,2}").find(res.text)?.value?.toIntOrNull()?.takeIf { it in 1..40 }
        } catch (e: Exception) {
            null
        } finally {
            if (crop !== bmp) crop.recycle()
        }
    }

    /** Reads the number on the TARGET pill (ROI OCR). Returns null if unreadable. */
    suspend fun readTarget(bmp: Bitmap, header: RectF): Int? {
        val l = header.left.toInt().coerceIn(0, bmp.width - 2)
        val t = header.top.toInt().coerceIn(0, bmp.height - 2)
        val r = header.right.toInt().coerceIn(l + 1, bmp.width)
        val b = header.bottom.toInt().coerceIn(t + 1, bmp.height)
        val crop = Bitmap.createBitmap(bmp, l, t, r - l, b - t)
        return try {
            val res = recognizer.process(InputImage.fromBitmap(crop, 0)).await()
            Regex("\\d{1,2}").findAll(res.text).lastOrNull()?.value?.toIntOrNull()
                ?.takeIf { it in 2..40 }
        } catch (e: Exception) {
            null
        } finally {
            if (crop !== bmp) crop.recycle()
        }
    }

    // ------------------------------------------------------------------
    // Popup / ad support
    // ------------------------------------------------------------------

    /**
     * Full-screen OCR used only on non-board screens (popups, ads, game over).
     * Returns both whole lines and single words, lower-cased, in screen pixels.
     */
    suspend fun ocrScreen(bmp: Bitmap, sw: Int, sh: Int): List<OcrItem> {
        val w = minOf(sw, bmp.width)
        val h = minOf(sh, bmp.height)
        val crop = Bitmap.createBitmap(bmp, 0, 0, w, h)
        return try {
            val res = recognizer.process(InputImage.fromBitmap(crop, 0)).await()
            val out = ArrayList<OcrItem>()
            for (block in res.textBlocks) {
                for (line in block.lines) {
                    line.boundingBox?.let { out.add(OcrItem(line.text.lowercase(), it)) }
                    for (el in line.elements) {
                        el.boundingBox?.let { out.add(OcrItem(el.text.lowercase(), it)) }
                    }
                }
            }
            out
        } catch (e: Exception) {
            emptyList()
        } finally {
            if (crop !== bmp) crop.recycle()
        }
    }

    /**
     * Contrast-based "X" icon finder for one region. Slides a box over the region and
     * looks for two diagonals of uniform brightness (the X strokes) that contrast
     * strongly with a uniform background sampled between the arms. Works for dark X
     * on light and light X on dark. Returns the centre in screen pixels, or null.
     */
    fun findCloseIconIn(bmp: Bitmap, region: Rect, cm: Float): Pair<Float, Float>? {
        val l = region.left.coerceIn(0, bmp.width - 1)
        val t = region.top.coerceIn(0, bmp.height - 1)
        val r = region.right.coerceIn(l + 1, bmp.width)
        val b = region.bottom.coerceIn(t + 1, bmp.height)
        val w = r - l
        val h = b - t
        if (w < 24 || h < 24) return null

        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, l, t, w, h)
        val lum = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            lum[i] = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }

        var best = 0
        var bx = 0f
        var by = 0f
        val d1 = IntArray(7)
        val d2 = IntArray(7)
        for (halfCm in floatArrayOf(0.08f, 0.12f, 0.17f, 0.24f)) {
            val hs = (cm * halfCm).toInt().coerceAtLeast(8)
            val margin = (hs * 0.7f).toInt() + 1
            val stride = 2
            var cy = margin
            while (cy < h - margin) {
                var cx = margin
                while (cx < w - margin) {
                    var s1 = 0
                    var s2 = 0
                    for (k in 0 until 7) {
                        val o = ((k - 3) * 0.22f * hs).toInt()
                        d1[k] = lum[(cy + o) * w + (cx + o)]
                        d2[k] = lum[(cy - o) * w + (cx + o)]
                        s1 += d1[k]
                        s2 += d2[k]
                    }
                    val m1 = s1 / 7
                    val m2 = s2 / 7
                    var dev = 0
                    for (k in 0 until 7) {
                        dev = maxOf(dev, abs(d1[k] - m1), abs(d2[k] - m2))
                    }
                    if (dev <= 40 && abs(m1 - m2) <= 40) {
                        val o = (0.6f * hs).toInt()
                        val r1 = lum[cy * w + cx + o]
                        val r2 = lum[cy * w + cx - o]
                        val r3 = lum[(cy + o) * w + cx]
                        val r4 = lum[(cy - o) * w + cx]
                        val mr = (r1 + r2 + r3 + r4) / 4
                        val devR = maxOf(abs(r1 - mr), abs(r2 - mr), abs(r3 - mr), abs(r4 - mr))
                        val diff = abs((m1 + m2) / 2 - mr)
                        if (devR <= 45 && diff >= 90) {
                            val score = diff - maxOf(dev, devR)
                            if (score > best) {
                                best = score
                                bx = (l + cx).toFloat()
                                by = (t + cy).toFloat()
                            }
                        }
                    }
                    cx += stride
                }
                cy += stride
            }
        }
        return if (best >= 70) Pair(bx, by) else null
    }

    /** Scans the four screen corners (top-right first) for a close "X" icon. */
    fun findCloseIcon(bmp: Bitmap, sw: Int, sh: Int, cm: Float): Pair<Float, Float>? {
        val ww = (cm * 2.0f).toInt().coerceAtLeast(80)
        val wt = (cm * 2.4f).toInt().coerceAtLeast(80)
        val rects = listOf(
            Rect(sw - ww, 0, sw, wt),
            Rect(0, 0, ww, wt),
            Rect(sw - ww, sh - ww, sw, sh),
            Rect(0, sh - ww, ww, sh)
        )
        for (rect in rects) {
            val hit = findCloseIconIn(bmp, rect, cm)
            if (hit != null) return hit
        }
        return null
    }
}

/**
 * Self-learning solver: deep beam search + Monte Carlo survival simulation.
 *
 * What it knows about the game (learned from the board, not hard-coded):
 *  - After a tap the tile is replaced by a new random tile. The solver measures this by
 *    comparing the board before and after its own taps, and learns (a) how often a tile
 *    is replaced and (b) which numbers appear ("spawn distribution").
 *  - Three equal tiles in the 6-slot tray merge into N+1; a full tray without a merge loses.
 *
 * Decision pipeline (about 45 ms per call):
 *  1. Beam search, up to 12 plies, on an "expected board" (mean-field refill).
 *     If a path reaches the target, it is followed directly.
 *  2. Otherwise the best few first moves are tested with thousands of random playouts
 *     (random refills, heuristic policy). The move with the best average outcome
 *     (death is punished hardest, progress toward the target is rewarded) is played.
 *  3. A run of identical taps (up to MAX_BATCH) is returned as one batch when safe.
 */
class GameSolver(private val slots: Int = 6) {

    class Plan(val value: Int, val count: Int, val note: String)

    companion object {
        const val MAXV = 32
        const val MAX_DEPTH = 12
        const val MAX_BATCH = 6

        private const val BEAM = 90
        private const val BEAM_NS = 14_000_000L
        private const val MC_NS = 28_000_000L
        private const val MC_CANDS = 5
        private const val MAX_ROUNDS = 400
        private const val HORIZON = 50

        private const val PROG = 1800.0
        private const val SLOT = 45.0
        private const val WIN_VAL = 4000.0
        private const val DEAD_VAL = -2500.0
        private const val PRIOR = 4.0
        private val DIST_PEN = doubleArrayOf(0.0, 0.0, 25.0, 170.0, 500.0, 1000.0, 1600.0)
    }

    private class Node(
        val tray: IntArray,
        val grid: DoubleArray,
        val size: Int,
        val parent: Node?,
        val move: Int,
        val depth: Int,
        val first: Int
    ) {
        var score = 0.0
    }

    // ---- model of the game, learned while playing ----
    private val hist = DoubleArray(MAXV)
    private val f = DoubleArray(MAXV)
    private val cum = DoubleArray(MAXV)
    private var refill = 1.0
    private var lastTarget = -1
    private var lastGrid: IntArray? = null
    private var lastTray: IntArray? = null
    private var lastV = 0
    private var lastK = 0

    // ---- per-call working state ----
    private var w = 0
    private var stepWin = false
    private var stepDead = false
    private var winNode: Node? = null
    private val rt = IntArray(MAXV)
    private val rg = IntArray(MAXV)
    private val rnd = java.util.SplittableRandom(20240607L)
    private val inv3 = DoubleArray(48).also {
        var x = 1.0
        for (i in it.indices) {
            it[i] = x
            x /= 3.0
        }
    }

    // ------------------------------------------------------------------ learning

    private fun learn(trayC: IntArray, gridC: IntArray, target: Int) {
        if (target != lastTarget) {
            lastTarget = target
            java.util.Arrays.fill(hist, 0.0)
            lastGrid = null
            lastTray = null
            lastK = 0
            return
        }
        val lg = lastGrid
        val lt = lastTray
        val k = lastK
        lastGrid = null
        lastTray = null
        lastK = 0
        if (lg == null || lt == null || k <= 0) return

        // Did our taps really happen? Replay them on the old tray and compare.
        val e = lt.copyOf()
        for (i in 0 until k) {
            e[lastV]++
            var c = lastV
            while (e[c] >= 3 && c + 1 < MAXV) {
                e[c] -= 3
                e[c + 1]++
                c++
            }
        }
        if (!e.contentEquals(trayC)) return

        // New board = old board - tapped tiles + spawned tiles.
        val d = IntArray(MAXV)
        var sum = 0
        var prevTotal = 0
        for (u in 1 until MAXV) {
            prevTotal += lg[u]
            val base = lg[u] - (if (u == lastV) k else 0)
            val diff = gridC[u] - base
            if (diff < 0) return
            d[u] = diff
            sum += diff
        }
        if (sum > k) return
        if (prevTotal >= 20) {
            refill = (0.9 * refill + 0.1 * (sum.toDouble() / k)).coerceIn(0.0, 1.0)
        }
        if (sum == k) {
            for (u in 1 until MAXV) hist[u] = hist[u] * 0.985 + d[u]
        }
    }

    private fun buildModel(gridC: IntArray, total: Int) {
        var hs = 0.0
        for (u in 1 until MAXV) hs += hist[u]
        for (u in 1 until MAXV) {
            f[u] = (hist[u] + PRIOR * gridC[u] / total) / (hs + PRIOR)
        }
        f[0] = 0.0
        cum[0] = 0.0
        for (u in 1 until MAXV) cum[u] = cum[u - 1] + f[u]
    }

    private fun remember(trayC: IntArray, gridC: IntArray, v: Int, k: Int) {
        lastGrid = gridC.copyOf()
        lastTray = trayC.copyOf()
        lastV = v
        lastK = k
    }

    // ------------------------------------------------------------------ evaluation

    private fun eval(t: IntArray, g: DoubleArray, size: Int, target: Int): Double {
        var s = 0.0
        var distinct = 0
        var supPrev = 0.0
        var trayPrev = 0
        var pairReady = false
        for (v in 1 until w) {
            val c = t[v]
            val sup = g[v] + (trayPrev + supPrev) / 3.0
            if (c > 0) {
                val d = target - v
                s += c * (if (d <= 0) 1.0 else if (d < 48) inv3[d] else 0.0) * PROG
                if (c < 3) {
                    distinct++
                    val need = 3 - c
                    if (sup >= need - 0.001) {
                        s += if (c == 2) 30.0 else 8.0
                    } else {
                        s -= 120.0 * (need - sup)
                    }
                    if (c == 2 && g[v] >= 0.9) pairReady = true
                }
            }
            supPrev = sup
            trayPrev = c
        }
        s -= SLOT * size
        s -= DIST_PEN[minOf(distinct, DIST_PEN.size - 1)]
        if (size >= 4 && !pairReady) s -= 220.0 * (size - 3)
        return s
    }

    // ------------------------------------------------------------------ beam search

    private fun step(n: Node, v: Int, target: Int): Node {
        val t = n.tray.copyOf()
        val g = n.grid.copyOf()
        g[v] = maxOf(0.0, g[v] - 1.0)
        if (refill > 0.0) {
            for (u in 1 until w) g[u] += f[u] * refill
        }
        t[v]++
        var size = n.size + 1
        stepWin = false
        var cur = v
        while (t[cur] >= 3) {
            t[cur] -= 3
            size -= 3
            val nx = cur + 1
            if (nx >= w || nx >= target) {
                stepWin = true
                break
            }
            t[nx]++
            size++
            cur = nx
        }
        stepDead = !stepWin && size >= slots
        return Node(t, g, size, n, v, n.depth + 1, if (n.depth == 0) v else n.first)
    }

    /** 0 = children added, 1 = win found, 2 = no tiles to tap, 3 = every move is fatal. */
    private fun expand(n: Node, target: Int, out: ArrayList<Node>): Int {
        val thr = if (n.depth == 0) 0.99 else 0.75
        var anyInstant = false
        for (v in 1 until w) {
            if (n.tray[v] == 2 && n.grid[v] >= thr) {
                anyInstant = true
                break
            }
        }
        var any = false
        var added = 0
        for (v in 1 until w) {
            if (n.grid[v] < thr) continue
            any = true
            // Finish an existing pair before starting anything new.
            if (anyInstant && n.tray[v] != 2) continue
            val ch = step(n, v, target)
            if (stepWin) {
                winNode = ch
                return 1
            }
            if (stepDead) continue
            out.add(ch)
            added++
        }
        if (!any) return 2
        return if (added == 0) 3 else 0
    }

    private fun keyOf(n: Node): Long {
        var h = 1469598103934665603L
        for (v in 1 until w) {
            h = (h xor n.tray[v].toLong()) * 1099511628211L
            h = (h xor Math.round(n.grid[v] * 2.0)) * 1099511628211L
        }
        return h
    }

    private fun runBeam(root: Node, target: Int, deadline: Long): List<Node> {
        var frontier = ArrayList<Node>()
        frontier.add(root)
        var last: List<Node> = emptyList()
        val kids = ArrayList<Node>()
        var depth = 0
        while (depth < MAX_DEPTH) {
            val next = ArrayList<Node>()
            val seen = HashMap<Long, Int>()
            for (n in frontier) {
                kids.clear()
                val r = expand(n, target, kids)
                if (r == 1) return listOf(winNode!!)
                if (r != 0) continue
                for (k in kids) {
                    k.score = eval(k.tray, k.grid, k.size, target)
                    val key = keyOf(k)
                    val idx = seen[key]
                    if (idx == null) {
                        seen[key] = next.size
                        next.add(k)
                    } else if (k.score > next[idx].score) {
                        next[idx] = k
                    }
                }
            }
            if (next.isEmpty()) break
            next.sortByDescending { it.score }
            frontier = if (next.size > BEAM) ArrayList(next.subList(0, BEAM)) else next
            last = frontier
            depth++
            if (System.nanoTime() > deadline && depth >= 3) break
        }
        return last
    }

    // ------------------------------------------------------------------ Monte Carlo

    private fun sample(): Int {
        val r = rnd.nextDouble() * cum[w - 1]
        for (u in 1 until w) if (r < cum[u]) return u
        return w - 1
    }

    private fun aliveValue(size: Int, target: Int): Double {
        var s = 0.0
        var distinct = 0
        for (v in 1 until w) {
            val c = rt[v]
            if (c > 0) {
                val d = target - v
                s += c * (if (d <= 0) 1.0 else if (d < 48) inv3[d] else 0.0) * PROG
                if (c < 3) distinct++
            }
        }
        s -= SLOT * size
        s -= DIST_PEN[minOf(distinct, DIST_PEN.size - 1)]
        return s
    }

    /** Cheap playout policy: finish pairs, then match singles, then start the safest new number. */
    private fun pickRollout(size: Int): Int {
        var distinct = 0
        var avail = 0
        for (u in 1 until w) {
            if (rt[u] in 1..2) distinct++
            if (rg[u] > 0) avail++
        }
        if (avail == 0) return -1
        if (rnd.nextInt(100) < 6) {
            var k = rnd.nextInt(avail)
            for (u in 1 until w) {
                if (rg[u] > 0) {
                    if (k == 0) return u
                    k--
                }
            }
        }
        var bestV = -1
        var bestP = Int.MIN_VALUE
        for (u in 1 until w) {
            if (rg[u] <= 0) continue
            val c = rt[u]
            val p: Int = if (c == 2) {
                10000 + u
            } else if (c == 1) {
                5000 + minOf(rg[u], 8) * 10 + u
            } else {
                var q = u * 6 + minOf(rg[u], 6) * 3 - distinct * 60
                if (rg[u] < 2) q -= 50
                if (size >= 4) q -= 400
                q
            }
            if (p > bestP) {
                bestP = p
                bestV = u
            }
        }
        return bestV
    }

    private fun rollout(firstV: Int, t0: IntArray, g0: IntArray, size0: Int, target: Int): Double {
        System.arraycopy(t0, 0, rt, 0, w)
        System.arraycopy(g0, 0, rg, 0, w)
        var size = size0
        var v = firstV
        var steps = 0
        while (true) {
            rg[v]--
            if (refill >= 1.0 || rnd.nextDouble() < refill) rg[sample()]++
            rt[v]++
            size++
            var cur = v
            while (rt[cur] >= 3) {
                rt[cur] -= 3
                size -= 3
                val nx = cur + 1
                if (nx >= w || nx >= target) return WIN_VAL - steps
                rt[nx]++
                size++
                cur = nx
            }
            steps++
            if (size >= slots) return DEAD_VAL + steps * 6.0
            if (steps >= HORIZON) break
            v = pickRollout(size)
            if (v < 0) break
        }
        return aliveValue(size, target)
    }

    // ------------------------------------------------------------------ batching

    /** How many identical taps in a row are safe to fire without re-reading the board. */
    private fun batchCount(
        v: Int, leaf: Node?, trayC: IntArray, gridC: IntArray, size0: Int, target: Int
    ): Int {
        if (leaf == null || gridC[v] <= 0) return 1
        val moves = ArrayList<Int>()
        var p: Node? = leaf
        while (p != null && p.parent != null) {
            moves.add(p.move)
            p = p.parent
        }
        moves.reverse()
        var k = 0
        while (k < moves.size && k < MAX_BATCH && moves[k] == v) k++
        if (k < 1) k = 1
        k = minOf(k, gridC[v])
        if (k <= 1) return 1

        val t = trayC.copyOf()
        var size = size0
        for (i in 0 until k) {
            t[v]++
            size++
            var cur = v
            while (t[cur] >= 3 && cur + 1 < MAXV) {
                t[cur] -= 3
                size -= 3
                t[cur + 1]++
                size++
                cur++
                if (cur >= target) return i + 1
            }
            if (size >= slots) return maxOf(1, i)
        }
        return k
    }

    // ------------------------------------------------------------------ public API

    /** trayVals: values currently in the tray (empties omitted). gridCounts[v] = tiles of value v. */
    fun solve(trayVals: IntArray, gridCounts: IntArray, target: Int): Plan? {
        val t0 = System.nanoTime()

        val trayC = IntArray(MAXV)
        var size = 0
        for (v in trayVals) {
            if (v in 1 until MAXV) {
                trayC[v]++
                size++
            }
        }
        val gridC = IntArray(MAXV)
        var total = 0
        for (v in 1 until MAXV) {
            gridC[v] = if (v < gridCounts.size) gridCounts[v] else 0
            total += gridC[v]
        }
        if (total == 0) return null

        learn(trayC, gridC, target)
        buildModel(gridC, total)

        var maxPresent = 0
        for (v in 1 until MAXV) if (trayC[v] > 0 || gridC[v] > 0) maxPresent = v
        w = minOf(MAXV, maxOf(maxPresent + 4, target + 2))

        val root = Node(
            trayC.copyOf(w), DoubleArray(w) { gridC[it].toDouble() }, size, null, 0, 0, 0
        )
        winNode = null
        val leaves = runBeam(root, target, t0 + BEAM_NS)

        // A path to the target exists: follow it.
        val win = winNode
        if (win != null) {
            val v = win.first
            val k = batchCount(v, win, trayC, gridC, size, target)
            remember(trayC, gridC, v, k)
            return Plan(v, k, "Win path in ${win.depth} taps")
        }

        val bestLeaf = arrayOfNulls<Node>(MAXV)
        for (n in leaves) {
            val cur = bestLeaf[n.first]
            if (cur == null || n.score > cur.score) bestLeaf[n.first] = n
        }
        var cands: List<Int> = (1 until MAXV)
            .filter { bestLeaf[it] != null }
            .sortedByDescending { bestLeaf[it]!!.score }
            .take(MC_CANDS)

        if (cands.isEmpty()) {
            // Beam found nothing alive: still pick the least bad legal move.
            val inst = (1 until w).filter { trayC[it] == 2 && gridC[it] > 0 }
            cands = if (inst.isNotEmpty()) inst
            else (1 until w).filter { gridC[it] > 0 }.take(MC_CANDS + 2)
        }
        if (cands.isEmpty()) return null

        var chosen = cands[0]
        var note = "Beam"
        if (cands.size >= 2) {
            val n = cands.size
            val sum = DoubleArray(n)
            var rounds = 0
            val end = System.nanoTime() + MC_NS
            while (rounds < MAX_ROUNDS) {
                for (i in 0 until n) {
                    for (r in 0 until 3) {
                        sum[i] += rollout(cands[i], trayC, gridC, size, target)
                    }
                }
                rounds++
                if (System.nanoTime() >= end) break
            }
            if (rounds >= 3) {
                var bi = 0
                for (i in 1 until n) if (sum[i] > sum[bi]) bi = i
                chosen = cands[bi]
                note = "MC ${(sum[bi] / (rounds * 3)).toInt()} x${rounds * 3}"
            }
        }

        val k = batchCount(chosen, bestLeaf[chosen], trayC, gridC, size, target)
        remember(trayC, gridC, chosen, k)
        val ms = (System.nanoTime() - t0) / 1_000_000
        val rf = (refill * 100).toInt()
        return Plan(chosen, k, "$note refill=$rf% ${ms}ms")
    }
}
