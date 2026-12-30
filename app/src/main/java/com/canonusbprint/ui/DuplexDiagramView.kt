package com.canonusbprint.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import com.canonusbprint.data.DuplexBinding
import com.canonusbprint.data.ResolvedDuplexPlan
import com.canonusbprint.data.ResolvedOrientation

/**
 * Pure Android Canvas preview diagram (API 19+) visualizing Front (Page N) and Back (Page N+1)
 * upright sheets, binding fold edge (LONGEDGE vs SHORTEDGE), flip arrow, and optional 180° failsafe.
 */
class DuplexDiagramView(context: Context) : View(context) {

    private var plan: ResolvedDuplexPlan = ResolvedDuplexPlan(
        orientation = ResolvedOrientation.PORTRAIT,
        binding = DuplexBinding.LONG_EDGE,
        evenPageRotate180 = false,
    )
    private var frontPageNum: Int = 1
    private var backPageNum: Int? = 2
    private var frontThumb: Bitmap? = null
    private var backThumb: Bitmap? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
    }
    private val spinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E676")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(11f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val sheetTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D0F12")
        textSize = dp(12f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        strokeWidth = dp(2f)
    }

    fun update(
        plan: ResolvedDuplexPlan,
        frontPageNum: Int,
        backPageNum: Int?,
        frontThumb: Bitmap?,
        backThumb: Bitmap?,
    ) {
        this.plan = plan
        this.frontPageNum = frontPageNum
        this.backPageNum = backPageNum
        this.frontThumb = frontThumb
        this.backThumb = backThumb
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = dp(148f).toInt()
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val isLandscape = plan.orientation == ResolvedOrientation.LANDSCAPE
        val isDuplex = plan.binding != null
        val aspect = if (isLandscape) 1.38f else 0.72f
        val maxSheetH = h - dp(42f)
        val maxSheetW = if (isDuplex) (w - dp(84f)) / 2f else w - dp(60f)

        var sheetW = maxSheetH * aspect
        var sheetH = maxSheetH
        if (sheetW > maxSheetW) {
            sheetW = maxSheetW
            sheetH = sheetW / aspect
        }

        val top = dp(10f) + (maxSheetH - sheetH) / 2f
        if (!isDuplex) {
            val left = (w - sheetW) / 2f
            drawSheet(canvas, RectF(left, top, left + sheetW, top + sheetH), frontPageNum, frontThumb, false)
            canvas.drawText(
                "FRONT • SINGLE-SIDED (${if (isLandscape) "LANDSCAPE" else "PORTRAIT"})",
                w / 2f,
                h - dp(8f),
                labelPaint,
            )
            return
        }

        val gap = dp(52f)
        val totalW = sheetW * 2f + gap
        val startX = (w - totalW) / 2f
        val frontRect = RectF(startX, top, startX + sheetW, top + sheetH)
        val backRect = RectF(startX + sheetW + gap, top, startX + sheetW * 2f + gap, top + sheetH)

        drawSheet(canvas, frontRect, frontPageNum, frontThumb, false)
        drawSheet(canvas, backRect, backPageNum, backThumb, plan.evenPageRotate180)

        // Dashed binding edge
        val midX = (frontRect.right + backRect.left) / 2f
        canvas.drawLine(midX, top - dp(4f), midX, top + sheetH + dp(4f), spinePaint)

        // Flip arrow across binding edge
        val arrowY = top + sheetH / 2f
        canvas.drawLine(frontRect.right + dp(8f), arrowY, backRect.left - dp(8f), arrowY, arrowPaint)
        canvas.drawLine(backRect.left - dp(15f), arrowY - dp(6f), backRect.left - dp(8f), arrowY, arrowPaint)
        canvas.drawLine(backRect.left - dp(15f), arrowY + dp(6f), backRect.left - dp(8f), arrowY, arrowPaint)

        val flipText = buildString {
            append(if (plan.binding == DuplexBinding.SHORT_EDGE) "SHORT-EDGE BOOK FLIP" else "LONG-EDGE BOOK FLIP")
            if (plan.evenPageRotate180) append(" • +180° SW")
        }
        canvas.drawText("FRONT P$frontPageNum", frontRect.centerX(), h - dp(22f), labelPaint)
        canvas.drawText(
            if (backPageNum != null) "BACK P$backPageNum" else "BACK BLANK",
            backRect.centerX(),
            h - dp(22f),
            labelPaint,
        )
        labelPaint.color = Color.parseColor("#38BDF8")
        canvas.drawText(flipText, w / 2f, h - dp(6f), labelPaint)
        labelPaint.color = Color.WHITE
    }

    private fun drawSheet(
        canvas: Canvas,
        rect: RectF,
        pageNum: Int?,
        thumb: Bitmap?,
        rotated180Hint: Boolean,
    ) {
        val off = dp(4f)
        canvas.drawRect(rect.left + off, rect.top + off, rect.right + off, rect.bottom + off, shadowPaint)
        canvas.drawRect(rect, sheetPaint)

        if (thumb != null && !thumb.isRecycled && pageNum != null) {
            val inset = dp(4f)
            val dst = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            canvas.drawBitmap(thumb, null, dst, null)
        } else if (pageNum != null) {
            // Clean wireframe upright text preview
            val padX = rect.width() * 0.16f
            canvas.drawText("UP ↑", rect.centerX(), rect.top + dp(18f), sheetTextPaint)
            var y = rect.top + dp(29f)
            var idx = 0
            while (y < rect.bottom - dp(12f) && idx < 5) {
                val endOffset = if (idx == 4) rect.width() * 0.25f else 0f
                canvas.drawLine(rect.left + padX, y, rect.right - padX - endOffset, y, linePaint)
                y += dp(9f)
                idx++
            }
        } else {
            sheetTextPaint.color = Color.parseColor("#64748B")
            canvas.drawText("BLANK", rect.centerX(), rect.centerY() + dp(4f), sheetTextPaint)
            sheetTextPaint.color = Color.parseColor("#0D0F12")
        }

        if (rotated180Hint && pageNum != null) {
            val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD60A") }
            val badgeRect = RectF(rect.right - dp(34f), rect.top + dp(4f), rect.right - dp(4f), rect.top + dp(19f))
            canvas.drawRect(badgeRect, badgeBg)
            val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = dp(8.5f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("180°", badgeRect.centerX(), badgeRect.centerY() + dp(3f), txt)
        }

        canvas.drawRect(rect, borderPaint)
    }
}
