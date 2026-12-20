package com.example.carromaim

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class Disc(val x: Float, val y: Float, val r: Float, val type: Int) // 1 white, 2 black, 3 queen

class Detection(val coins: List<Disc>, val striker: Disc?, val coinR: Float)

/**
 * Colour-independent coin finder: edge detection + circle Hough transform.
 * Works on any board colour and separates touching coins.
 */
object Detector {

    private class Cand(val x: Float, val y: Float, val r: Float, val sup: Float, val type: Int)

    fun detect(
        px: IntArray, stride: Int, left: Int, top: Int, w: Int, h: Int,
        mask: ByteArray?, maskStride: Int
    ): Detection {
        val n = w * h

        // 1. grey image
        val gray = IntArray(n)
        for (y in 0 until h) {
            val base = (top + y) * stride + left
            for (x in 0 until w) {
                val c = px[base + x]
                gray[y * w + x] = (299 * ((c shr 16) and 255) + 587 * ((c shr 8) and 255) + 114 * (c and 255)) / 1000
            }
        }

        // 2. Sobel edges (edges touching our own overlay drawing are ignored)
        val gx = IntArray(n)
        val gy = IntArray(n)
        val mag = FloatArray(n)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val sx = (gray[i - w + 1] + 2 * gray[i + 1] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - 1] + gray[i + w - 1])
                val sy = (gray[i + w - 1] + 2 * gray[i + w] + gray[i + w + 1]) -
                    (gray[i - w - 1] + 2 * gray[i - w] + gray[i - w + 1])
                val m = sqrt((sx * sx + sy * sy).toFloat())
                if (m > Config.EDGE_MIN && !isMasked(mask, maskStride, left + x, top + y)) {
                    gx[i] = sx
                    gy[i] = sy
                    mag[i] = m
                }
            }
        }

        // 3. Hough voting along the edge direction
        val rcExp = Config.COIN_R * w
        val rLo = max(3, (0.85f * rcExp).roundToInt())
        val rHi = ceil(1.6f * rcExp).toInt()
        val acc = IntArray(n)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val m = mag[i]
                if (m <= 0f) continue
                val ux = gx[i] / m
                val uy = gy[i] / m
                for (r in rLo..rHi) {
                    val ax = (x + ux * r).roundToInt()
                    val ay = (y + uy * r).roundToInt()
                    if (ax in 0 until w && ay in 0 until h) acc[ay * w + ax]++
                    val bx = (x - ux * r).roundToInt()
                    val by = (y - uy * r).roundToInt()
                    if (bx in 0 until w && by in 0 until h) acc[by * w + bx]++
                }
            }
        }

        // 3x3 box sum
        val tmp = IntArray(n)
        for (y in 0 until h) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                tmp[i] = acc[i - 1] + acc[i] + acc[i + 1]
            }
        }
        val sm = IntArray(n)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                sm[i] = tmp[i - w] + tmp[i] + tmp[i + w]
            }
        }

        // 4. peaks
        val thr = (0.35f * 6.2832f * rcExp).toInt()
        val cands = ArrayList<Int>()
        for (y in 2 until h - 2) {
            for (x in 2 until w - 2) {
                val i = y * w + x
                val v = sm[i]
                if (v >= thr && v >= sm[i - 1] && v >= sm[i + 1] && v >= sm[i - w] && v >= sm[i + w]) cands.add(i)
            }
        }
        cands.sortByDescending { sm[it] }
        val minD = 1.25f * rcExp
        val peaks = ArrayList<IntArray>()
        for (i in cands) {
            val x = i % w
            val y = i / w
            var ok = true
            for (p in peaks) {
                if (hypot((x - p[0]).toFloat(), (y - p[1]).toFloat()) < minD) { ok = false; break }
            }
            if (ok) {
                peaks.add(intArrayOf(x, y))
                if (peaks.size >= 150) break
            }
        }

        // board colour (median) to reject empty rings painted on the board
        val sampleN = n / 7 + 1
        val sr = IntArray(sampleN)
        val sg = IntArray(sampleN)
        val sb = IntArray(sampleN)
        var k = 0
        var idx = 0
        while (idx < n) {
            val c = px[(top + idx / w) * stride + left + idx % w]
            sr[k] = (c shr 16) and 255
            sg[k] = (c shr 8) and 255
            sb[k] = c and 255
            k++
            idx += 7
        }
        sr.sort(0, k); sg.sort(0, k); sb.sort(0, k)
        val bR = sr[k / 2].toFloat()
        val bG = sg[k / 2].toFloat()
        val bB = sb[k / 2].toFloat()

        // 5. refine every peak, then filter
        val pocketZone = Config.POCKET_R * w * 2.4f
        val raw = ArrayList<Cand>()
        for (p in peaks) {
            val rf = refine(gx, gy, mag, w, h, rLo, rHi, p[0], p[1]) ?: continue
            if (rf[3] < Config.SUPPORT_MIN) continue
            val cx = rf[0]
            val cy = rf[1]
            val rr = rf[2]
            if (cx < 0f || cy < 0f || cx >= w || cy >= h) continue
            if (hypot(cx, cy) < pocketZone || hypot(w - cx, cy) < pocketZone ||
                hypot(cx, h - cy) < pocketZone || hypot(w - cx, h - cy) < pocketZone
            ) continue

            var tr = 0f
            var tg = 0f
            var tb = 0f
            var cnt = 0
            val ir = 0.55f * rr
            val xa = max(0, (cx - ir).toInt())
            val xb = min(w - 1, (cx + ir).toInt())
            val ya = max(0, (cy - ir).toInt())
            val yb = min(h - 1, (cy + ir).toInt())
            for (yy in ya..yb) {
                for (xx in xa..xb) {
                    val dx = xx - cx
                    val dy = yy - cy
                    if (dx * dx + dy * dy > ir * ir) continue
                    val mi = (top + yy) * maskStride + left + xx
                    if (mask != null && mi >= 0 && mi < mask.size && mask[mi].toInt() != 0) continue
                    val c = px[(top + yy) * stride + left + xx]
                    tr += ((c shr 16) and 255)
                    tg += ((c shr 8) and 255)
                    tb += (c and 255)
                    cnt++
                }
            }
            if (cnt < 5) continue
            val mr = tr / cnt
            val mg = tg / cnt
            val mb = tb / cnt
            val dist = sqrt((mr - bR) * (mr - bR) + (mg - bG) * (mg - bG) + (mb - bB) * (mb - bB))
            if (dist < Config.INTERIOR_MIN) continue

            val lum = (299f * mr + 587f * mg + 114f * mb) / 1000f
            val type = if (mr > 140f && mr - mg > 55f && mr - mb > 25f) 3 else if (lum < 95f) 2 else 1
            raw.add(Cand(cx, cy, rr, rf[3], type))
        }

        // 6. drop ghost circles that sit between coins (keep the strongest first)
        raw.sortByDescending { it.sup }
        val kept = ArrayList<Cand>()
        for (c in raw) {
            var ok = true
            for (q in kept) {
                if (hypot(c.x - q.x, c.y - q.y) < 1.7f * rcExp) { ok = false; break }
            }
            if (ok) kept.add(c)
        }

        // 7. coin size = median radius; bigger disc low on the board = striker
        val rc = if (kept.size >= 3) {
            val rs = kept.map { it.r }.sorted()
            rs[rs.size / 2]
        } else rcExp

        var striker: Cand? = null
        for (c in kept) {
            if (c.r > 1.2f * rc && c.y > 0.6f * h && c.x > 0.08f * w && c.x < 0.92f * w) {
                if (striker == null || c.sup > striker.sup) striker = c
            }
        }
        val st = striker
        val coins = ArrayList<Disc>()
        for (c in kept) {
            if (c.r <= 1.2f * rc && c !== st) coins.add(Disc(c.x, c.y, c.r, c.type))
        }
        val strikerDisc = if (st != null) Disc(st.x, st.y, st.r, st.type) else null
        return Detection(coins, strikerDisc, rc)
    }

    private fun isMasked(mask: ByteArray?, stride: Int, ax: Int, ay: Int): Boolean {
        if (mask == null) return false
        for (dy in -1..1) {
            for (dx in -1..1) {
                val idx = (ay + dy) * stride + ax + dx
                if (idx >= 0 && idx < mask.size && mask[idx].toInt() != 0) return true
            }
        }
        return false
    }

    /** Returns [centreX, centreY, radius, support] or null. */
    private fun refine(
        gx: IntArray, gy: IntArray, mag: FloatArray, w: Int, h: Int,
        rLo: Int, rHi: Int, x0: Int, y0: Int
    ): FloatArray? {
        val big = rHi + 3
        val side = 2 * big + 1
        val ptsIdx = IntArray(side * side)
        val hist = IntArray(rHi + 4)
        var cx = x0.toFloat()
        var cy = y0.toFloat()
        var rBest = 0
        var sup = 0f

        for (iter in 0 until 3) {
            java.util.Arrays.fill(hist, 0)
            var np = 0
            val xi = cx.roundToInt()
            val yi = cy.roundToInt()
            for (yy in max(1, yi - big)..min(h - 2, yi + big)) {
                for (xx in max(1, xi - big)..min(w - 2, xi + big)) {
                    val i = yy * w + xx
                    val m = mag[i]
                    if (m <= 0f) continue
                    val dx = xx - cx
                    val dy = yy - cy
                    val dd = sqrt(dx * dx + dy * dy)
                    if (dd < rLo - 1 || dd > rHi + 1 || dd == 0f) continue
                    val cosv = abs((gx[i] * dx + gy[i] * dy) / (m * dd))
                    if (cosv < 0.8f) continue
                    val b = dd.roundToInt()
                    if (b < hist.size) hist[b]++
                    ptsIdx[np] = i
                    np++
                }
            }

            var bestScore = 0
            rBest = 0
            for (b in rLo..rHi) {
                val s = hist[b - 1] + hist[b] + hist[b + 1]
                if (s > bestScore) { bestScore = s; rBest = b }
            }
            if (rBest == 0) return null
            sup = bestScore / (6.2832f * rBest)

            var sx = 0f
            var sy = 0f
            var cnt = 0
            for (q in 0 until np) {
                val i = ptsIdx[q]
                val xx = i % w
                val yy = i / w
                val dd = hypot(xx - cx, yy - cy)
                if (abs(dd - rBest) > 2f) continue
                val m = mag[i]
                val nx = gx[i] / m
                val ny = gy[i] / m
                val c1x = xx + nx * rBest
                val c1y = yy + ny * rBest
                val c2x = xx - nx * rBest
                val c2y = yy - ny * rBest
                val d1 = hypot(c1x - cx, c1y - cy)
                val d2 = hypot(c2x - cx, c2y - cy)
                if (d1 <= d2) {
                    if (d1 <= 3.5f) { sx += c1x; sy += c1y; cnt++ }
                } else {
                    if (d2 <= 3.5f) { sx += c2x; sy += c2y; cnt++ }
                }
            }
            if (cnt >= 8) { cx = sx / cnt; cy = sy / cnt }
        }
        return floatArrayOf(cx, cy, rBest.toFloat(), sup)
    }
}
