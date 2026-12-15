package com.example.tripletbot

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import kotlinx.coroutines.tasks.await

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
}

/**
 * Pro Lookahead & Fast-Batch Solver:
 * - 9-ply search to spot multi-step chain merges (e.g., 5 -> 6 -> 7 -> 8).
 * - Blocks dead picks where total reachable supply (tray + grid + lower cascade) < 3.
 * - Penalizes tray fragmentation (too many distinct unmerged tile types) and leftover singles.
 * - Batches up to 6 identical moves in a row for 2x faster continuous pickup.
 */
class GameSolver(private val slots: Int = 6) {

    class Plan(val value: Int, val count: Int, val note: String)

    companion object {
        const val MAXV = 32
        private const val DEPTH = 9
        private const val NODE_LIMIT = 90_000
        private const val BIG = 2_000_000
    }

    private class St(val tray: IntArray, val grid: IntArray, var size: Int, var merges: Int) {
        fun copy() = St(tray.copyOf(), grid.copyOf(), size, merges)
    }

    private var nodes = 0
    private val pv = Array(DEPTH + 2) { IntArray(DEPTH + 2) }
    private val pvLen = IntArray(DEPTH + 2)

    /** Taps one tile of value v; returns 1 = target reached, -1 = tray full, 0 = continue. */
    private fun apply(s: St, v: Int, target: Int): Int {
        s.grid[v]--
        s.tray[v]++
        s.size++
        var cur = v
        while (s.tray[cur] >= 3) {
            s.tray[cur] -= 3
            s.size -= 3
            s.merges++
            val nxt = cur + 1
            if (nxt >= MAXV) return 1
            s.tray[nxt]++
            s.size++
            if (nxt >= target) return 1
            cur = nxt
        }
        return if (s.size >= slots) -1 else 0
    }

    private fun guaranteedMerge(s: St): Boolean {
        for (u in 1 until MAXV) if (s.tray[u] == 2 && s.grid[u] > 0) return true
        return false
    }

    /** True if value v can ever reach 3 copies using tray + grid + lower cascades. */
    private fun canComplete(s: St, v: Int): Boolean {
        var carry = 0
        for (i in 1..v) {
            val total = s.tray[i] + s.grid[i] + carry
            if (i == v) return total >= 3
            carry = total / 3
        }
        return false
    }

    private fun evaluate(s: St): Int {
        var score = s.merges * 45 - s.size * 26

        var prevSupply = 0
        var distinctInTray = 0
        var highestTile = 0
        var gridTotal = 0

        for (v in 1 until MAXV) {
            val g = s.grid[v]
            val t = s.tray[v]
            gridTotal += g
            if (g > 0 || t > 0) highestTile = v

            val supply = g + if (v > 1) (s.tray[v - 1] + prevSupply) / 3 else 0
            prevSupply = supply

            if (t in 1..2) {
                distinctInTray++
                val need = 3 - t
                if (supply >= need) {
                    score += if (t == 2) 16 else -6
                } else {
                    score -= 120
                }
            }

            if (g >= 3) score += (g / 3) * 8
        }

        if (distinctInTray >= 3) score -= (distinctInTray - 2) * 35
        score += highestTile * 18 - gridTotal * 2
        return score
    }

    private fun dfs(s: St, depth: Int, ply: Int, target: Int): Int {
        nodes++
        pvLen[ply] = 0
        if (depth == 0 || nodes > NODE_LIMIT) return evaluate(s)

        val vs = IntArray(MAXV)
        val rs = IntArray(MAXV)
        val ok = BooleanArray(MAXV)
        val ch = arrayOfNulls<St>(MAXV)
        var cnt = 0
        var anyAllowed = false

        for (v in 1 until MAXV) {
            if (s.grid[v] <= 0) continue
            if (s.tray[v] == 0 && !canComplete(s, v)) continue

            val c = s.copy()
            val r = apply(c, v, target)
            vs[cnt] = v
            rs[cnt] = r
            ch[cnt] = c
            ok[cnt] = r == 1 || (r == 0 && (c.size < 5 || guaranteedMerge(c)))
            if (ok[cnt]) anyAllowed = true
            cnt++
        }

        if (cnt == 0) {
            for (v in 1 until MAXV) {
                if (s.grid[v] <= 0) continue
                val c = s.copy()
                val r = apply(c, v, target)
                vs[cnt] = v
                rs[cnt] = r
                ch[cnt] = c
                ok[cnt] = r >= 0
                if (ok[cnt]) anyAllowed = true
                cnt++
            }
        }
        if (cnt == 0) return evaluate(s)

        var best = Int.MIN_VALUE
        for (i in 0 until cnt) {
            if (anyAllowed && !ok[i]) continue
            val sc: Int
            if (rs[i] == 1) {
                pvLen[ply + 1] = 0
                sc = BIG + depth * 100
            } else if (rs[i] == -1) {
                pvLen[ply + 1] = 0
                sc = -BIG - depth * 100
            } else {
                sc = dfs(ch[i]!!, depth - 1, ply + 1, target)
            }
            if (sc > best) {
                best = sc
                pv[ply][0] = vs[i]
                val len = pvLen[ply + 1]
                for (k in 0 until len) pv[ply][k + 1] = pv[ply + 1][k]
                pvLen[ply] = 1 + len
            }
        }
        return best
    }

    /** trayVals: values currently in the tray (empties omitted). gridCounts[v] = tiles of value v. */
    fun solve(trayVals: IntArray, gridCounts: IntArray, target: Int): Plan? {
        val tray = IntArray(MAXV)
        var size = 0
        for (v in trayVals) {
            if (v in 1 until MAXV) {
                tray[v]++
                size++
            }
        }
        val grid = IntArray(MAXV)
        for (v in 1 until MAXV) grid[v] = if (v < gridCounts.size) gridCounts[v] else 0
        val s = St(tray, grid, size, 0)

        var bestV = -1
        var bestKey = Long.MIN_VALUE
        for (v in 1 until MAXV) {
            if (s.tray[v] != 2 || s.grid[v] <= 0) continue
            val c = s.copy()
            val r = apply(c, v, target)
            if (r == 1) return Plan(v, 1, "Merge reaches target")
            val freed = (s.size + 1) - c.size
            nodes = 0
            val look = if (r == -1) -BIG else dfs(c, DEPTH - 1, 0, target)
            val key = freed * 250_000L + look
            if (key > bestKey) {
                bestKey = key
                bestV = v
            }
        }
        if (bestV > 0) return Plan(bestV, 1, "Instant chain merge")

        nodes = 0
        val sc = dfs(s, DEPTH, 0, target)
        if (pvLen[0] == 0) return null
        val first = pv[0][0]
        var k = 1
        while (k < pvLen[0] && k < 6 && pv[0][k] == first) k++
        k = minOf(k, s.grid[first])
        if (k < 1) return null
        return Plan(first, k, "Pro Lookahead ($sc)")
    }
}
