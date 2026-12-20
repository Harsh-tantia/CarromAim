package com.example.carromaim

import android.graphics.PointF
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max

data class Shot(
    val striker: PointF,
    val ghost: PointF,
    val first: Disc,          // coin the striker touches first
    val target: Disc,         // coin you picked
    val path: List<PointF>,   // path of the coin(s) to the pocket
    val pocket: PointF,
    val score: Float,
    val rs: Float,
    val rc: Float,
    val kind: Int,            // 0 direct, 1 one-wall bank, 2 two-wall bank, 3 combo
    val fromActual: Boolean,  // true = from where your striker really is
    val power: Float
) {
    val rating: Int get() = (score * 140f).toInt().coerceIn(1, 99)
    val kindName: String
        get() = when (kind) {
            0 -> "direct"
            1 -> "1-wall bank"
            2 -> "2-wall bank"
            else -> "combo"
        }
    val powerName: String
        get() = if (power < 0.7f) "soft" else if (power < 1.2f) "medium" else "hard"
}

/**
 * Board coordinates: (0,0) top-left of the playing area, (w,h) bottom-right.
 * Plans shots for ONE picked coin: direct, 1-wall and 2-wall banks, and combos
 * (striker hits coin A, A hits the picked coin into the pocket).
 */
class ShotPlanner(
    private val w: Float,
    private val h: Float,
    private val rc: Float,
    private val rs: Float
) {
    private val pr = Config.POCKET_R * w
    private val inset = pr * 0.35f
    private val clear = 2f * rc + 3f
    private val pockets = listOf(
        PointF(inset, inset), PointF(w - inset, inset),
        PointF(inset, h - inset), PointF(w - inset, h - inset)
    )
    private val center = PointF(w / 2f, h / 2f)

    private class Route(
        val first: Disc,
        val dirX: Float,
        val dirY: Float,
        val path: List<PointF>,
        val pocket: PointF,
        val len: Float,
        val entry: Float,
        val kind: Int,
        val penalty: Float
    )

    fun planFor(discs: List<Disc>, target: Disc, striker: Disc?): List<Shot> {
        val routes = ArrayList<Route>()

        // wall sequences: none, one wall, two different walls
        val seqs = ArrayList<IntArray>()
        seqs.add(IntArray(0))
        for (a in 0..3) seqs.add(intArrayOf(a))
        for (a in 0..3) {
            for (b in 0..3) {
                if (a != b) seqs.add(intArrayOf(a, b))
            }
        }

        for (p in pockets) {
            for (sq in seqs) {
                if (sq.isEmpty() && hypot(p.x - target.x, p.y - target.y) <= 2f * rc + pr * 0.5f) continue
                val pts = trace(target, p, sq) ?: continue
                if (!legsClear(pts, target, null, discs)) continue
                val pen = if (sq.isEmpty()) 1f else if (sq.size == 1) 0.5f else 0.3f
                routes.add(makeRoute(target, pts, p, sq.size, pen))
            }
        }

        // combos: some coin A is knocked into the picked coin
        for (a in discs) {
            if (a === target) continue
            for (p in pockets) {
                val dx0 = p.x - target.x
                val dy0 = p.y - target.y
                val dl = hypot(dx0, dy0)
                if (dl <= 2f * rc + pr * 0.5f) continue
                val cpx = dx0 / dl
                val cpy = dy0 / dl
                val direct = listOf(PointF(target.x, target.y), p)
                if (!legsClear(direct, target, a, discs)) continue
                val gax = target.x - cpx * 2f * rc
                val gay = target.y - cpy * 2f * rc
                if (gax < rc || gax > w - rc || gay < rc || gay > h - rc) continue
                val ax = gax - a.x
                val ay = gay - a.y
                val al = hypot(ax, ay)
                if (al < 0.5f * rc || al > 0.9f * w) continue
                val dax = ax / al
                val day = ay / al
                if (dax * cpx + day * cpy < 0.45f) continue
                // A must travel freely and touch the picked coin first at the ghost point
                var blocked = false
                for (o in discs) {
                    if (o === a || o === target) continue
                    if (segDist(o.x, o.y, a.x, a.y, gax, gay) < clear) { blocked = true; break }
                }
                if (blocked) continue
                if (segDist(target.x, target.y, a.x, a.y, gax, gay) < 2f * rc * 0.97f) continue
                val pts = listOf(PointF(a.x, a.y), PointF(gax, gay), PointF(target.x, target.y), p)
                val len = al + 2f * rc + dl
                routes.add(Route(a, dax, day, pts, p, len, entryFactor(target.x, target.y, p), 3, 0.3f))
            }
        }
        if (routes.isEmpty()) return emptyList()

        // striker positions: the real one plus the whole baseline
        val cands = ArrayList<PointF>()
        val actualPos: PointF? = if (striker != null) PointF(striker.x, striker.y) else null
        if (actualPos != null) cands.add(actualPos)
        val baseY = striker?.y ?: (h - Config.BASELINE * w)
        val steps = 17
        for (i in 0 until steps) {
            val sx = w * (Config.SIDE + (1f - 2f * Config.SIDE) * i / (steps - 1f))
            cands.add(PointF(sx, baseY))
        }

        val all = ArrayList<Shot>()
        for (s in cands) {
            val isActual = actualPos != null && s === actualPos
            if (!isActual && discs.any { hypot(it.x - s.x, it.y - s.y) < rs + rc }) continue

            for (r in routes) {
                val gx = r.first.x - r.dirX * (rs + rc)
                val gy = r.first.y - r.dirY * (rs + rc)
                if (gx < rs || gx > w - rs || gy < rs || gy > h - rs) continue
                if (gy > s.y - 4f) continue

                val vx = gx - s.x
                val vy = gy - s.y
                val d1 = hypot(vx, vy)
                if (d1 < 1f) continue
                val cosA = (vx / d1) * r.dirX + (vy / d1) * r.dirY
                if (cosA < 0.42f) continue

                var blocked = false
                for (o in discs) {
                    if (o === r.first) continue
                    if (segDist(o.x, o.y, s.x, s.y, gx, gy) < rs + rc + 3f) { blocked = true; break }
                }
                if (blocked) continue

                val score = (0.3f + 0.7f * cosA) * exp(-(d1 + r.len) / (1.5f * w)) * r.entry * r.penalty
                val power = (d1 + r.len) / w
                all.add(Shot(s, PointF(gx, gy), r.first, target, r.path, r.pocket, score, rs, rc, r.kind, isActual, power))
            }
        }

        val actual = all.filter { it.fromActual }.sortedByDescending { it.score }
        val slide = all.filter { !it.fromActual }.sortedByDescending { it.score }
        val out = ArrayList<Shot>()

        fun addDistinct(s: Shot) {
            if (out.size >= 3) return
            for (o in out) {
                if (o.pocket === s.pocket && o.kind == s.kind && o.first === s.first && o.fromActual == s.fromActual) return
            }
            out.add(s)
        }

        if (actual.isNotEmpty()) {
            addDistinct(actual[0])
            val bs = slide.firstOrNull()
            if (bs != null && bs.score > actual[0].score * 1.25f) addDistinct(bs)
            for (s in actual) addDistinct(s)
        } else {
            for (s in slide) addDistinct(s)
        }
        return out
    }

    private fun makeRoute(first: Disc, pts: List<PointF>, pocket: PointF, kind: Int, penalty: Float): Route {
        val dx = pts[1].x - pts[0].x
        val dy = pts[1].y - pts[0].y
        val dl = hypot(dx, dy)
        var len = 0f
        for (i in 0 until pts.size - 1) {
            len += hypot(pts[i + 1].x - pts[i].x, pts[i + 1].y - pts[i].y)
        }
        val before = pts[pts.size - 2]
        return Route(first, dx / dl, dy / dl, pts, pocket, len, entryFactor(before.x, before.y, pocket), kind, penalty)
    }

    /** How squarely the coin enters the pocket (diagonal is best). */
    private fun entryFactor(fromX: Float, fromY: Float, pocket: PointF): Float {
        val ix = pocket.x - fromX
        val iy = pocket.y - fromY
        val il = hypot(ix, iy)
        val cx = center.x - pocket.x
        val cy = center.y - pocket.y
        val cl = hypot(cx, cy)
        if (il < 1f || cl < 1f) return 0.55f
        val dot = (ix / il) * (cx / cl) + (iy / il) * (cy / cl)
        return 0.55f + 0.45f * max(0f, -dot)
    }

    private fun legsClear(pts: List<PointF>, ignore1: Disc, ignore2: Disc?, discs: List<Disc>): Boolean {
        for (i in 0 until pts.size - 1) {
            for (o in discs) {
                if (o === ignore1 || o === ignore2) continue
                if (segDist(o.x, o.y, pts[i].x, pts[i].y, pts[i + 1].x, pts[i + 1].y) < clear) return false
            }
        }
        return true
    }

    // ---- wall bounces (coin centres bounce on lines inset by the coin radius) ----

    private fun reflectPt(x: Float, y: Float, wall: Int): PointF = when (wall) {
        0 -> PointF(2f * rc - x, y)
        1 -> PointF(2f * (w - rc) - x, y)
        2 -> PointF(x, 2f * rc - y)
        else -> PointF(x, 2f * (h - rc) - y)
    }

    private fun wallParam(px: Float, py: Float, dx: Float, dy: Float, wall: Int): Float? {
        return when (wall) {
            0 -> if (dx < -1e-6f) (rc - px) / dx else null
            1 -> if (dx > 1e-6f) (w - rc - px) / dx else null
            2 -> if (dy < -1e-6f) (rc - py) / dy else null
            else -> if (dy > 1e-6f) (h - rc - py) / dy else null
        }
    }

    private fun onWall(bx: Float, by: Float, wall: Int): Boolean {
        val m = pr * 1.7f
        return if (wall < 2) (by > m && by < h - m) else (bx > m && bx < w - m)
    }

    /** Polyline from the coin, bouncing off [walls] in order, ending in the pocket. */
    private fun trace(c: Disc, p: PointF, walls: IntArray): List<PointF>? {
        if (walls.isEmpty()) return listOf(PointF(c.x, c.y), p)
        var tx = p.x
        var ty = p.y
        for (i in walls.indices.reversed()) {
            val q = reflectPt(tx, ty, walls[i])
            tx = q.x
            ty = q.y
        }
        var dx = tx - c.x
        var dy = ty - c.y
        val len = hypot(dx, dy)
        if (len < 1f) return null
        dx /= len
        dy /= len
        var px = c.x
        var py = c.y
        val pts = ArrayList<PointF>()
        pts.add(PointF(px, py))
        for (wall in walls) {
            val t = wallParam(px, py, dx, dy, wall) ?: return null
            if (t < 1e-3f) return null
            val bx = px + dx * t
            val by = py + dy * t
            if (!onWall(bx, by, wall)) return null
            pts.add(PointF(bx, by))
            if (wall < 2) dx = -dx else dy = -dy
            px = bx
            py = by
        }
        val fx = p.x - px
        val fy = p.y - py
        val fl = hypot(fx, fy)
        if (fl < 1f) return null
        if ((fx / fl) * dx + (fy / fl) * dy < 0.995f) return null
        pts.add(p)
        return pts
    }

    private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax
        val dy = by - ay
        val l2 = dx * dx + dy * dy
        if (l2 == 0f) return hypot(px - ax, py - ay)
        var t = ((px - ax) * dx + (py - ay) * dy) / l2
        t = t.coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }
}
