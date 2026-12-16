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
 * Deep beam-search solver (up to 14 plies, ~25 ms budget per call).
 *
 * State = tile counts per value in the tray and on the grid (positions do not matter).
 * Each ply expands every legal move, simulates merges and chain reactions, removes
 * duplicate states, scores them and keeps the best BEAM states.
 *
 * Move rules at every node:
 *  - If the tray has a pair and the grid has the third tile, ONLY instant merges are
 *    considered (finish existing pairs before starting new numbers).
 *  - A value v may only be picked when its reachable supply
 *    tray[v] + grid[v] + carry-from-lower-tiers >= 3 (or the pick merges instantly).
 *  - Moves are ranked by violation level; only the least-violating moves are expanded:
 *      +4 supply violation, +2 tray would hold >= 5 tiles without a guaranteed merge,
 *      +1 three or more distinct unmerged tile types in the tray.
 *  - Moves that fill all slots without a merge are dead and never expanded.
 *
 * Evaluation rewards merges and empty slots, rewards pairs that can be completed,
 * heavily penalises stranded tiles and 3+ distinct unmerged types, and prefers
 * clearing the biggest same-value clusters on the board.
 *
 * The returned plan is the leading run (up to MAX_BATCH) of identical taps on the best path.
 */
class GameSolver(private val slots: Int = 6) {

    class Plan(val value: Int, val count: Int, val note: String)

    companion object {
        const val MAXV = 32
        const val MAX_DEPTH = 14
        const val MAX_BATCH = 6
        private const val BEAM = 260
        private const val BUDGET_NS = 25_000_000L
    }

    private class Node(
        val tray: IntArray,
        val grid: IntArray,
        val size: Int,
        val bonus: Int,
        val parent: Node?,
        val move: Int,
        val depth: Int
    ) {
        var score = 0
    }

    private var w = 0
    private var lastWin = false
    private var lastDead = false
    private var winNode: Node? = null
    private var nodeCount = 0
    private val tot = IntArray(MAXV + 2)

    // ---- simulation ------------------------------------------------------

    private fun step(n: Node, v: Int, target: Int): Node {
        val tray = n.tray.copyOf()
        val grid = n.grid.copyOf()
        grid[v]--
        tray[v]++
        var size = n.size + 1
        var bonus = n.bonus
        lastWin = false
        var cur = v
        while (tray[cur] >= 3) {
            tray[cur] -= 3
            size -= 3
            val nxt = cur + 1
            if (nxt >= w) {
                lastWin = true
                break
            }
            tray[nxt]++
            size++
            bonus += 40 + nxt * 4
            if (nxt >= target) {
                lastWin = true
                break
            }
            cur = nxt
        }
        lastDead = !lastWin && size >= slots
        return Node(tray, grid, size, bonus, n, v, n.depth + 1)
    }

    private fun guaranteedMerge(n: Node): Boolean {
        for (u in 1 until w) if (n.tray[u] == 2 && n.grid[u] > 0) return true
        return false
    }

    private fun distinctUnmerged(n: Node): Int {
        var d = 0
        for (u in 1 until w) if (n.tray[u] in 1..2) d++
        return d
    }

    private fun evaluate(n: Node): Int {
        var score = n.bonus - n.size * 16
        var prevTot = 0
        var distinct = 0
        var clusterPen = 0
        for (v in 1 until w) {
            val g = n.grid[v]
            val c = n.tray[v]
            val avail = g + prevTot / 3
            val total = c + avail
            prevTot = total
            if (c in 1..2) {
                distinct++
                score += if (avail >= 3 - c) (if (c == 2) 14 else 5) else -60
            }
            if (g > 0 && total >= 3) clusterPen += g * g
        }
        if (distinct >= 3) score -= 150 * (distinct - 2) else if (distinct == 2) score -= 12
        score -= clusterPen / 4
        return score
    }

    private fun hashOf(n: Node): Long {
        var h = -3750763034362895579L
        for (v in 1 until w) {
            h = (h xor n.tray[v].toLong()) * 1099511628211L
            h = (h xor n.grid[v].toLong()) * 1099511628211L
        }
        return h
    }

    /** 0 = children added, 1 = win found, 2 = no tiles left, 3 = every move is fatal. */
    private fun expand(n: Node, target: Int, out: ArrayList<Node>): Int {
        var prev = 0
        for (v in 1 until w) {
            tot[v] = n.tray[v] + n.grid[v] + prev / 3
            prev = tot[v]
        }
        var anyInstant = false
        var anyTile = false
        for (v in 1 until w) {
            if (n.grid[v] > 0) anyTile = true
            if (n.tray[v] == 2 && n.grid[v] > 0) anyInstant = true
        }
        if (!anyTile) return 2

        val kids = arrayOfNulls<Node>(w)
        val lvls = IntArray(w)
        var cnt = 0
        var minLvl = Int.MAX_VALUE
        for (v in 1 until w) {
            if (n.grid[v] <= 0) continue
            val instant = n.tray[v] == 2
            if (anyInstant && !instant) continue
            nodeCount++
            val child = step(n, v, target)
            if (lastWin) {
                winNode = child
                return 1
            }
            if (lastDead) continue
            var lvl = 0
            if (!instant && tot[v] < 3) lvl += 4
            if (child.size >= 5 && !guaranteedMerge(child)) lvl += 2
            if (distinctUnmerged(child) >= 3) lvl += 1
            kids[cnt] = child
            lvls[cnt] = lvl
            cnt++
            if (lvl < minLvl) minLvl = lvl
        }
        if (cnt == 0) return 3
        for (i in 0 until cnt) if (lvls[i] == minLvl) out.add(kids[i]!!)
        return 0
    }

    private fun planFrom(end: Node, rootGrid: IntArray, note: String): Plan? {
        val moves = ArrayList<Int>()
        var p: Node? = end
        while (p != null && p.parent != null) {
            moves.add(p.move)
            p = p.parent
        }
        if (moves.isEmpty()) return null
        moves.reverse()
        val first = moves[0]
        var k = 1
        while (k < moves.size && k < MAX_BATCH && moves[k] == first) k++
        k = minOf(k, rootGrid[first])
        if (k < 1) return null
        return Plan(first, k, note)
    }

    /** trayVals: values currently in the tray (empties omitted). gridCounts[v] = tiles of value v. */
    fun solve(trayVals: IntArray, gridCounts: IntArray, target: Int): Plan? {
        val t0 = System.nanoTime()
        var maxPresent = 0
        for (v in trayVals) if (v > maxPresent) maxPresent = v
        for (v in 1 until minOf(gridCounts.size, MAXV)) if (gridCounts[v] > 0 && v > maxPresent) maxPresent = v
        w = minOf(MAXV, maxOf(maxPresent + 4, target + 2))

        val tray = IntArray(w)
        var size = 0
        for (v in trayVals) {
            if (v in 1 until w) {
                tray[v]++
                size++
            }
        }
        val grid = IntArray(w)
        for (v in 1 until w) grid[v] = if (v < gridCounts.size) gridCounts[v] else 0

        val root = Node(tray, grid, size, 0, null, 0, 0)
        nodeCount = 0
        winNode = null

        var frontier = ArrayList<Node>()
        frontier.add(root)
        var depth = 0
        val kids = ArrayList<Node>()

        while (depth < MAX_DEPTH) {
            val next = ArrayList<Node>()
            val seen = HashMap<Long, Int>()
            for (n in frontier) {
                kids.clear()
                when (expand(n, target, kids)) {
                    1 -> return planFrom(
                        winNode!!, grid,
                        "Deep beam: reaches target in ${winNode!!.depth} taps"
                    )
                    2 -> {
                        // No tiles left on the grid: keep this state as it is.
                        n.score = evaluate(n)
                        next.add(n)
                    }
                    3 -> { /* every move from here is fatal: drop this branch */ }
                    else -> for (k in kids) {
                        k.score = evaluate(k)
                        val key = hashOf(k)
                        val idx = seen[key]
                        if (idx == null) {
                            seen[key] = next.size
                            next.add(k)
                        } else if (k.score > next[idx].score) {
                            next[idx] = k
                        }
                    }
                }
            }
            if (next.isEmpty()) break
            next.sortByDescending { it.score }
            frontier = if (next.size > BEAM) ArrayList(next.subList(0, BEAM)) else next
            depth++
            if (System.nanoTime() - t0 > BUDGET_NS && depth >= 2) break
        }

        var best: Node? = null
        for (n in frontier) if (best == null || n.score > best.score) best = n
        if (best != null && best.parent != null) {
            val ms = (System.nanoTime() - t0) / 1_000_000
            return planFrom(
                best, grid,
                "Beam d=$depth sc=${best.score} n=$nodeCount ${ms}ms"
            )
        }

        // Every possible first move is fatal (or none exists): make the least bad move.
        var bestV = -1
        var bestKey = -1
        for (v in 1 until w) {
            if (grid[v] <= 0) continue
            val key = tray[v] * 10 + grid[v]
            if (key > bestKey) {
                bestKey = key
                bestV = v
            }
        }
        return if (bestV > 0) Plan(bestV, 1, "Forced move") else null
    }
}
