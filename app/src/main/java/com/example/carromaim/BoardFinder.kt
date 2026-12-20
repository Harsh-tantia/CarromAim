package com.example.carromaim

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Finds the board automatically from its four dark corner pockets. Works in capture pixels. */
object BoardFinder {

    private class Blob(val cx: Float, val cy: Float, val r: Float, val area: Int)

    fun find(px: IntArray, stride: Int, capW: Int, capH: Int): RectF? {
        val n = capW * capH
        val dark = BooleanArray(n)
        for (y in 0 until capH) {
            val base = y * stride
            for (x in 0 until capW) {
                val c = px[base + x]
                val mx = max((c shr 16) and 255, max((c shr 8) and 255, c and 255))
                if (mx < Config.BLACK_MAX) dark[y * capW + x] = true
            }
        }

        val visited = BooleanArray(n)
        val stack = IntArray(n)
        val blobs = ArrayList<Blob>()
        val rMin = 0.012f * capW
        val rMax = 0.06f * capW

        for (start in 0 until n) {
            if (!dark[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var minX = Int.MAX_VALUE
            var maxX = -1
            var minY = Int.MAX_VALUE
            var maxY = -1
            var area = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % capW
                val y = p / capW
                area++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                if (x > 0) { val q = p - 1; if (dark[q] && !visited[q]) { visited[q] = true; stack[sp++] = q } }
                if (x < capW - 1) { val q = p + 1; if (dark[q] && !visited[q]) { visited[q] = true; stack[sp++] = q } }
                if (y > 0) { val q = p - capW; if (dark[q] && !visited[q]) { visited[q] = true; stack[sp++] = q } }
                if (y < capH - 1) { val q = p + capW; if (dark[q] && !visited[q]) { visited[q] = true; stack[sp++] = q } }
            }
            val bw = (maxX - minX + 1).toFloat()
            val bh = (maxY - minY + 1).toFloat()
            val ratio = bw / bh
            if (ratio < 0.8f || ratio > 1.25f) continue
            if (area < 0.6f * bw * bh) continue
            val r = (bw + bh) / 4f
            if (r < rMin || r > rMax) continue
            blobs.add(Blob(minX + bw / 2f, minY + bh / 2f, r, area))
        }
        if (blobs.size < 4) return null
        blobs.sortByDescending { it.area }
        val cand = if (blobs.size > 60) blobs.subList(0, 60) else blobs

        val tol = 0.015f * capW
        var best: RectF? = null
        var bestErr = Float.MAX_VALUE

        for (a in cand) {
            for (b in cand) {
                val side = b.cx - a.cx
                if (side < 0.4f * capW) continue
                if (abs(b.cy - a.cy) > tol) continue
                for (c in cand) {
                    if (abs(c.cx - a.cx) > tol) continue
                    if (abs((c.cy - a.cy) - side) > 0.06f * side) continue
                    for (d in cand) {
                        if (abs(d.cx - b.cx) > tol) continue
                        if (abs(d.cy - c.cy) > tol) continue
                        if (abs((d.cx - c.cx) - side) > tol) continue
                        val rMn = min(min(a.r, b.r), min(c.r, d.r))
                        val rMx = max(max(a.r, b.r), max(c.r, d.r))
                        if (rMx / rMn > 1.35f) continue
                        val err = abs(b.cy - a.cy) + abs(c.cx - a.cx) + abs(d.cx - b.cx) +
                            abs(d.cy - c.cy) + abs((c.cy - a.cy) - side)
                        if (err < bestErr) {
                            bestErr = err
                            val l = (a.cx + c.cx) / 2f
                            val t = (a.cy + b.cy) / 2f
                            val rr = (b.cx + d.cx) / 2f
                            val bb = (c.cy + d.cy) / 2f
                            val e = 0.35f * Config.POCKET_R * (rr - l)
                            best = RectF(l - e, t - e, rr + e, bb + e)
                        }
                    }
                }
            }
        }
        return best
    }
}
