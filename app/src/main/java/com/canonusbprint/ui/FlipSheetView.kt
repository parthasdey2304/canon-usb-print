package com.canonusbprint.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import com.canonusbprint.data.FlipDirection
import com.canonusbprint.data.ResolvedOrientation
import kotlin.math.abs

/**
 * Interactive, pure-Android 3D physical sheet View (API 19+).
 * Supports:
 *  - Tap or swipe (horizontal or vertical!) to flip Front <-> Back with real 3D perspective
 *  - Horizontal Book Flip (rotationY over left edge) vs Vertical Calendar Flip (rotationX over top edge)
 *  - Slide-off-stack removal animation when moving to the next physical sheet
 *  - Per-page 180° rotation preview so upside-down back pages are caught before printing
 */
class FlipSheetView(context: Context) : View(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var orientation: ResolvedOrientation = ResolvedOrientation.PORTRAIT
        set(value) {
            field = value
            invalidate()
        }
    var flipDirection: FlipDirection = FlipDirection.HORIZONTAL
        set(value) {
            field = value
            invalidate()
        }
    var isDuplexSheet: Boolean = true
        set(value) {
            field = value
            invalidate()
        }
    var showingBack: Boolean = false
        private set
    var frontLabel: String = "FRONT • P1"
    var backLabel: String = "BACK • P2"
    var frontThumb: Bitmap? = null
    var backThumb: Bitmap? = null
    var frontRotate180: Boolean = false
    var backRotate180: Boolean = false
    var hasBackPage: Boolean = true
    var customDesiredHeightDp: Float = 186f
    var interactiveSwipe: Boolean = true

    var onFlippedListener: ((showingBack: Boolean) -> Unit)? = null

    private var touchStartX = 0f
    private var touchStartY = 0f
    private var animating = false

    private val stackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A313D") }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
    }
    private val spinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(5f), dp(4f)), 0f)
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#0D0F12") }
    private val badgeWarnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD60A") }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val upText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D0F12")
        textSize = dp(13f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        strokeWidth = dp(2f)
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B4BDCB")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    init {
        cameraDistance = 8000f * density
    }

    fun bind(
        frontLabel: String,
        backLabel: String,
        frontThumb: Bitmap?,
        backThumb: Bitmap?,
        hasBackPage: Boolean,
        isDuplexSheet: Boolean,
        orientation: ResolvedOrientation,
        flipDirection: FlipDirection,
        frontRotate180: Boolean,
        backRotate180: Boolean,
        showBack: Boolean = false,
    ) {
        this.frontLabel = frontLabel
        this.backLabel = backLabel
        this.frontThumb = frontThumb
        this.backThumb = backThumb
        this.hasBackPage = hasBackPage
        this.isDuplexSheet = isDuplexSheet
        this.orientation = orientation
        this.flipDirection = flipDirection
        this.frontRotate180 = frontRotate180
        this.backRotate180 = backRotate180
        this.showingBack = showBack && isDuplexSheet
        rotationX = 0f
        rotationY = 0f
        translationX = 0f
        translationY = 0f
        rotation = 0f
        scaleX = 1f
        scaleY = 1f
        alpha = 1f
        invalidate()
    }

    fun toggleFlipAnimated(onComplete: (() -> Unit)? = null) {
        if (!isDuplexSheet || animating) {
            onComplete?.invoke()
            return
        }
        animateFlipTo(!showingBack, onComplete)
    }

    fun animateFlipTo(targetBack: Boolean, onComplete: (() -> Unit)? = null) {
        if (animating) {
            onComplete?.invoke()
            return
        }
        if (showingBack == targetBack) {
            onComplete?.invoke()
            return
        }
        animating = true
        val horiz = flipDirection == FlipDirection.HORIZONTAL
        val prop = if (horiz) "rotationY" else "rotationX"

        val firstHalf = animate().setDuration(220L).setInterpolator(AccelerateInterpolator())
        if (horiz) firstHalf.rotationY(90f) else firstHalf.rotationX(90f)
        firstHalf.setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                showingBack = targetBack
                invalidate()
                if (horiz) rotationY = -90f else rotationX = -90f
                val secondHalf = animate().setDuration(240L).setInterpolator(DecelerateInterpolator())
                if (horiz) secondHalf.rotationY(0f) else secondHalf.rotationX(0f)
                secondHalf.setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        animating = false
                        onFlippedListener?.invoke(showingBack)
                        onComplete?.invoke()
                    }
                }).start()
            }
        }).start()
        @Suppress("UNUSED_VARIABLE")
        val unused = prop
    }

    /** Slides the current finished physical sheet off the stack and reveals the next sheet via [swapContent]. */
    fun animateSheetOutAndSwap(swapContent: () -> Unit, onComplete: (() -> Unit)? = null) {
        animate().cancel()
        animating = true
        val exitDist = (width.takeIf { it > 0 } ?: dp(260f).toInt()).toFloat() * 0.9f
        animate()
            .translationX(exitDist)
            .rotation(6f)
            .alpha(0f)
            .setDuration(280L)
            .setInterpolator(AccelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    swapContent()
                    showingBack = false
                    rotationX = 0f
                    rotationY = 0f
                    translationX = -dp(24f)
                    rotation = -1.5f
                    scaleX = 0.94f
                    scaleY = 0.94f
                    alpha = 0f
                    invalidate()
                    animate()
                        .translationX(0f)
                        .rotation(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(240L)
                        .setInterpolator(DecelerateInterpolator())
                        .setListener(object : AnimatorListenerAdapter() {
                            override fun onAnimationEnd(animation: Animator) {
                                animating = false
                                onComplete?.invoke()
                            }
                        })
                        .start()
                }
            })
            .start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactiveSwipe || !isDuplexSheet) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x
                touchStartY = event.y
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - touchStartX)
                val dy = abs(event.y - touchStartY)
                if (flipDirection == FlipDirection.HORIZONTAL && dx > dp(18f) && dx > dy) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val dx = event.x - touchStartX
                val dy = event.y - touchStartY
                val swipeThreshold = dp(28f)
                val isSwipe = abs(dx) > swipeThreshold || abs(dy) > swipeThreshold
                val isTap = abs(dx) < dp(12f) && abs(dy) < dp(12f)
                if (isTap || isSwipe) {
                    toggleFlipAnimated()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = dp(customDesiredHeightDp).toInt()
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, resolveSize(desiredH, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val aspect = if (orientation == ResolvedOrientation.LANDSCAPE) 1.38f else 0.72f
        val maxH = h - dp(30f)
        val maxW = w - dp(28f)
        var sheetW = maxH * aspect
        var sheetH = maxH
        if (sheetW > maxW) {
            sheetW = maxW
            sheetH = sheetW / aspect
        }
        val left = (w - sheetW) / 2f
        val top = dp(8f) + (maxH - sheetH) / 2f
        val rect = RectF(left, top, left + sheetW, top + sheetH)

        // Subtle underlying stack sheet silhouette
        canvas.drawRect(rect.left + dp(7f), rect.top + dp(7f), rect.right + dp(7f), rect.bottom + dp(7f), shadowPaint)
        canvas.drawRect(rect.left + dp(4f), rect.top + dp(4f), rect.right + dp(4f), rect.bottom + dp(4f), stackPaint)

        // Active sheet face
        canvas.drawRect(rect, sheetPaint)

        val isBack = showingBack && isDuplexSheet
        val thumb = if (isBack) backThumb else frontThumb
        val rot180 = if (isBack) backRotate180 else frontRotate180
        val label = if (isBack) backLabel else frontLabel

        if (isBack && !hasBackPage) {
            upText.color = Color.parseColor("#64748B")
            canvas.drawText("BLANK BACK", rect.centerX(), rect.centerY() + dp(4f), upText)
            upText.color = Color.parseColor("#0D0F12")
        } else if (thumb != null && !thumb.isRecycled) {
            val inset = dp(4f)
            val dst = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            canvas.save()
            if (rot180) {
                canvas.rotate(180f, dst.centerX(), dst.centerY())
            }
            canvas.drawBitmap(thumb, null, dst, null)
            canvas.restore()
        } else {
            canvas.save()
            if (rot180) {
                canvas.rotate(180f, rect.centerX(), rect.centerY())
            }
            val padX = rect.width() * 0.16f
            canvas.drawText("TOP ↑", rect.centerX(), rect.top + dp(28f), upText)
            var y = rect.top + dp(40f)
            var lineIdx = 0
            while (y < rect.bottom - dp(16f) && lineIdx < 6) {
                val trim = if (lineIdx == 5) rect.width() * 0.28f else 0f
                canvas.drawLine(rect.left + padX, y, rect.right - padX - trim, y, linePaint)
                y += dp(11f)
                lineIdx++
            }
            canvas.restore()
        }

        // Border shifts color slightly for Back vs Front so flip is instantly unmistakable
        borderPaint.color = if (isBack) Color.parseColor("#38BDF8") else Color.parseColor("#FFD60A")
        canvas.drawRect(rect, borderPaint)

        // Dashed binding edge on the actual physical flip edge
        if (isDuplexSheet) {
            if (flipDirection == FlipDirection.HORIZONTAL) {
                canvas.drawLine(rect.left + dp(2f), rect.top, rect.left + dp(2f), rect.bottom, spinePaint)
            } else {
                canvas.drawLine(rect.left, rect.top + dp(2f), rect.right, rect.top + dp(2f), spinePaint)
            }
        }

        // Corner page badge
        val badgeW = dp(86f).coerceAtMost(rect.width() - dp(10f))
        val bRect = RectF(rect.left + dp(5f), rect.top + dp(5f), rect.left + dp(5f) + badgeW, rect.top + dp(22f))
        canvas.drawRect(bRect, badgeBg)
        badgeText.color = if (isBack) Color.parseColor("#38BDF8") else Color.parseColor("#FFD60A")
        canvas.drawText(label, bRect.centerX(), bRect.centerY() + dp(3.5f), badgeText)

        // 180° indicator badge if rotated
        if (rot180 && (!isBack || hasBackPage)) {
            val wRect = RectF(rect.right - dp(38f), rect.top + dp(5f), rect.right - dp(5f), rect.top + dp(22f))
            canvas.drawRect(wRect, badgeWarnBg)
            badgeText.color = Color.BLACK
            canvas.drawText("180°", wRect.centerX(), wRect.centerY() + dp(3.5f), badgeText)
        }

        // Bottom caption explaining swipe/flip axis
        val footer = when {
            !isDuplexSheet -> "SINGLE SHEET • SLIDES OFF FOR NEXT PAGE"
            flipDirection == FlipDirection.HORIZONTAL ->
                if (isBack) "BACK • TAP/SWIPE ⇄ TO SHOW FRONT" else "FRONT • TAP/SWIPE ⇄ BOOK FLIP"
            else ->
                if (isBack) "BACK • TAP/SWIPE ⇅ TO SHOW FRONT" else "FRONT • TAP/SWIPE ⇅ CALENDAR FLIP"
        }
        canvas.drawText(footer, w / 2f, h - dp(6f), hintText)
    }
}
