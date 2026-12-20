package com.example.carromaim

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

class OverlayView(ctx: Context) : View(ctx) {

    enum class Mode { CALIBRATE, PICK, SLIDER, RUN }

    @Volatile var mode = Mode.RUN
    val rect = RectF()
    var onPick: ((Float, Float) -> Unit)? = null

    /** Where this overlay is currently drawing (capture pixels). The detector ignores these pixels. */
    @Volatile var mask: ByteArray? = null
    private var lastMask: ByteArray? = null
    private var maskW = 0
    private var maskH = 0
    private var maskScale = 1f
    private var maskBmp: Bitmap? = null
    private var maskCanvas: Canvas? = null
    private var maskPx: IntArray? = null

    private var discs: List<Disc> = emptyList()
    private var shots: List<Shot> = emptyList()
    private var status = ""
    private var chosen: Disc? = null
    private var striker: Disc? = null
    private var sliderTxt = ""
    private var sliderPts: List<PointF> = emptyList()

    fun setSliderState(text: String, pts: List<PointF>) {
        sliderTxt = text
        sliderPts = pts
        invalidate()
    }

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    private val lime = Color.rgb(0, 255, 0)
    private val orange = Color.rgb(255, 170, 0)
    private val cyan = Color.rgb(0, 200, 255)
    private val yellow = Color.rgb(255, 235, 0)
    private val magenta = Color.rgb(255, 0, 255)

    private fun stroke(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; this.color = color; strokeWidth = width
    }

    private val pBest = stroke(lime, dp(3f))
    private val pBank = stroke(orange, dp(3f))
    private val pAlt = stroke(cyan, dp(1.5f))
    private val pRing = stroke(cyan, dp(1f))
    private val pStriker = stroke(cyan, dp(2f))
    private val pPick = stroke(magenta, dp(2.5f))
    private val pRect = stroke(yellow, dp(2f))
    private val pFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = yellow }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = yellow; textSize = dp(14f) }
    private val pDash = stroke(cyan, dp(1.5f)).apply { pathEffect = DashPathEffect(floatArrayOf(20f, 14f), 0f) }

    fun configureMask(w: Int, h: Int, scale: Float) {
        maskW = w; maskH = h; maskScale = scale
    }

    fun setResult(discs: List<Disc>, shots: List<Shot>, status: String, chosen: Disc?, striker: Disc?) {
        this.discs = discs; this.shots = shots; this.status = status
        this.chosen = chosen; this.striker = striker
        invalidate()
        rebuildMask()
    }

    fun clearResult() {
        discs = emptyList(); shots = emptyList(); status = ""; chosen = null; striker = null
        invalidate()
        rebuildMask()
    }

    private fun rebuildMask() {
        if (maskW <= 0 || maskH <= 0) return
        val existing = maskBmp
        val bmp: Bitmap
        if (existing == null || existing.width != maskW || existing.height != maskH) {
            bmp = Bitmap.createBitmap(maskW, maskH, Bitmap.Config.ARGB_8888)
            maskBmp = bmp
            maskCanvas = Canvas(bmp)
            maskPx = IntArray(maskW * maskH)
        } else {
            bmp = existing
        }
        val cv = maskCanvas ?: return
        val pxs = maskPx ?: return
        bmp.eraseColor(Color.TRANSPARENT)
        cv.save()
        cv.scale(maskScale, maskScale)
        drawContent(cv)
        cv.restore()
        bmp.getPixels(pxs, 0, maskW, 0, 0, maskW, maskH)

        val one: Byte = 1
        val zero: Byte = 0
        val fresh = ByteArray(maskW * maskH)
        val merged = ByteArray(maskW * maskH)
        val prev = lastMask
        for (i in fresh.indices) {
            val on = (pxs[i] ushr 24) != 0
            if (on) fresh[i] = one
            merged[i] = if (on || (prev != null && prev[i].toInt() != 0)) one else zero
        }
        lastMask = fresh
        mask = merged
    }

    private fun label(c: Canvas, t: String) {
        val lines = t.split("\n")
        val n = lines.size
        val lh = dp(18f)
        val startY = if (rect.top > dp(10f) + lh * n) rect.top - dp(8f) - lh * (n - 1) else rect.top + dp(20f)
        for (i in 0 until n) {
            c.drawText(lines[i], rect.left + dp(8f), startY + lh * i, pText)
        }
    }

    override fun onDraw(c: Canvas) {
        if (mode == Mode.CALIBRATE) drawCalibration(c) else drawContent(c)
    }

    private fun drawContent(c: Canvas) {
        val ox = rect.left
        val oy = rect.top

        if (mode == Mode.SLIDER) {
            for (p in sliderPts) c.drawCircle(p.x, p.y, dp(12f), pPick)
            label(c, sliderTxt)
            return
        }

        if (mode == Mode.PICK) {
            for (dc in discs) c.drawCircle(ox + dc.x, oy + dc.y, dc.r + dp(3f), pRing)
            striker?.let { c.drawCircle(ox + it.x, oy + it.y, it.r + dp(3f), pStriker) }
            label(c, "Tap the coin you want to pot")
            return
        }

        striker?.let { c.drawCircle(ox + it.x, oy + it.y, it.r + dp(3f), pStriker) }
        chosen?.let { c.drawCircle(ox + it.x, oy + it.y, it.r + dp(4f), pPick) }

        for (i in shots.indices.reversed()) {
            val s = shots[i]
            val primary = i == 0
            val line = if (primary) pBest else pAlt
            val sx = ox + s.striker.x
            val sy = oy + s.striker.y
            val gx = ox + s.ghost.x
            val gy = oy + s.ghost.y
            c.drawLine(sx, sy, gx, gy, line)
            c.drawCircle(gx, gy, s.rs, line)
            if (primary) c.drawCircle(sx, sy, s.rs, pBest)
            if (!primary && !s.fromActual) c.drawCircle(sx, sy, s.rs, pPick)

            val pathPaint = if (primary) (if (s.kind == 0) pBest else pBank) else pAlt
            for (k in 0 until s.path.size - 1) {
                val a = s.path[k]
                val b = s.path[k + 1]
                c.drawLine(ox + a.x, oy + a.y, ox + b.x, oy + b.y, pathPaint)
            }
            if (primary) c.drawCircle(ox + s.pocket.x, oy + s.pocket.y, Config.POCKET_R * rect.width(), pBest)
        }

        val first = shots.firstOrNull()
        val sb = StringBuilder()
        if (status.isNotEmpty()) sb.append(status)
        if (first != null) {
            if (sb.isNotEmpty()) sb.append("\n")
            sb.append(first.kindName).append(" | rating ").append(first.rating)
                .append(" | power ").append(first.powerName)
            if (!first.fromActual) {
                sb.append("\nSlide your striker to the green circle")
            } else if (shots.size > 1 && !shots[1].fromActual) {
                sb.append("\nMagenta circle = better striker spot")
            }
        }
        if (sb.isNotEmpty()) label(c, sb.toString())
    }

    private fun drawCalibration(c: Canvas) {
        c.drawRect(rect, pRect)
        val hr = dp(14f)
        for (p in corners()) c.drawCircle(p.first, p.second, hr, pFill)
        val pr = Config.POCKET_R * rect.width()
        c.drawCircle(rect.left, rect.top, pr, pRect)
        c.drawCircle(rect.right, rect.top, pr, pRect)
        c.drawCircle(rect.left, rect.bottom, pr, pRect)
        c.drawCircle(rect.right, rect.bottom, pr, pRect)
        val by = rect.bottom - Config.BASELINE * rect.width()
        c.drawLine(rect.left + Config.SIDE * rect.width(), by, rect.right - Config.SIDE * rect.width(), by, pDash)
        c.drawText("Tap Auto to find the board, or fit the box by hand.", rect.left + dp(8f), rect.top + dp(24f), pText)
        c.drawText("Pocket centres go on the 4 corners. Then tap Save.", rect.left + dp(8f), rect.top + dp(44f), pText)
        c.drawText("Drag corners to resize, drag inside to move.", rect.left + dp(8f), rect.top + dp(64f), pText)
    }

    private fun corners() = listOf(
        rect.left to rect.top, rect.right to rect.top,
        rect.left to rect.bottom, rect.right to rect.bottom
    )

    private var dragCorner = -1
    private var lastX = 0f
    private var lastY = 0f

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mode == Mode.PICK || mode == Mode.SLIDER) {
            if (e.actionMasked == MotionEvent.ACTION_UP) onPick?.invoke(e.x, e.y)
            return true
        }
        if (mode != Mode.CALIBRATE) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragCorner = -1
                var bestD = dp(48f)
                corners().forEachIndexed { i, p ->
                    val dd = hypot(e.x - p.first, e.y - p.second)
                    if (dd < bestD) { bestD = dd; dragCorner = i }
                }
                if (dragCorner == -1 && rect.contains(e.x, e.y)) dragCorner = 4
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - lastX
                val dy = e.y - lastY
                val minSize = dp(120f)
                when (dragCorner) {
                    0 -> { rect.left = minOf(rect.left + dx, rect.right - minSize); rect.top = minOf(rect.top + dy, rect.bottom - minSize) }
                    1 -> { rect.right = maxOf(rect.right + dx, rect.left + minSize); rect.top = minOf(rect.top + dy, rect.bottom - minSize) }
                    2 -> { rect.left = minOf(rect.left + dx, rect.right - minSize); rect.bottom = maxOf(rect.bottom + dy, rect.top + minSize) }
                    3 -> { rect.right = maxOf(rect.right + dx, rect.left + minSize); rect.bottom = maxOf(rect.bottom + dy, rect.top + minSize) }
                    4 -> rect.offset(dx, dy)
                }
                lastX = e.x; lastY = e.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragCorner = -1
        }
        return true
    }
}
