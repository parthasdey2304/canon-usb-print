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
 * Large, interactive, pure-Android 3D physical sheet View (API 19+).
 *
 * Dual-gesture support:
 *  - DOUBLE-SIDED / CUSTOM DUPLEX:
 *      • Center area (on the page): tap or swipe to flip Front <-> Back in 3D.
 *      • Left / Right side strips (outside center): tap or swipe to switch to Prev / Next physical paper
 *        WITHOUT flipping the current sheet!
 *  - SINGLE-SIDED:
 *      • Swipe left / right anywhere (or tap side arrows) to move to Next / Prev page smoothly.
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
    var customDesiredHeightDp: Float = 380f
    var interactiveSwipe: Boolean = true
    var enableSheetSwipe: Boolean = false
    var canGoPrev: Boolean = false
    var canGoNext: Boolean = false

    var onFlippedListener: ((showingBack: Boolean) -> Unit)? = null
    var onNextSheetListener: (() -> Unit)? = null
    var onPrevSheetListener: (() -> Unit)? = null

    private var touchStartX = 0f
    private var touchStartY = 0f
    private var startedInSideZone = 0 // -1 left gutter, +1 right gutter, 0 center
    private var animating = false
    private var lastSheetRect = RectF()

    private val stackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2A313D") }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val sheetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD60A")
        style = Paint.Style.STROKE
        strokeWidth = dp(2.4f)
    }
    private val spinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        style = Paint.Style.STROKE
        strokeWidth = dp(3.5f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(4f)), 0f)
    }
    private val sideZoneBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2238BDF8")
    }
    private val sideArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#38BDF8")
        textSize = dp(28f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#CC0D0F12") }
    private val badgeWarnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFD60A") }
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val upText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0D0F12")
        textSize = dp(15f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        strokeWidth = dp(2.4f)
    }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B4BDCB")
        textSize = dp(9.5f)
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    init {
        cameraDistance = 10000f * density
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
        canGoPrev: Boolean = this.canGoPrev,
        canGoNext: Boolean = this.canGoNext,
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
        this.canGoPrev = canGoPrev
        this.canGoNext = canGoNext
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

        val firstHalf = animate().setDuration(210L).setInterpolator(AccelerateInterpolator())
        if (horiz) firstHalf.rotationY(90f) else firstHalf.rotationX(90f)
        firstHalf.setListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                showingBack = targetBack
                invalidate()
                if (horiz) rotationY = -90f else rotationX = -90f
                val secondHalf = animate().setDuration(230L).setInterpolator(DecelerateInterpolator())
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
    }

    /**
     * Slides the current physical sheet off the stack and reveals the next/previous sheet via [swapContent].
     *  - [forward] = true  -> slides out to left/right and next enters cleanly (next physical paper)
     *  - [forward] = false -> slides out opposite direction (previous physical paper)
     */
    fun animateSheetOutAndSwap(
        swapContent: () -> Unit,
        forward: Boolean = true,
        onComplete: (() -> Unit)? = null,
    ) {
        animate().cancel()
        animating = true
        val w = (width.takeIf { it > 0 } ?: dp(300f).toInt()).toFloat()
        val exitX = if (forward) -w * 0.85f else w * 0.85f
        val enterX = if (forward) dp(42f) else -dp(42f)
        val rotOut = if (forward) -5f else 5f
        val rotIn = if (forward) 2f else -2f

        animate()
            .translationX(exitX)
            .rotation(rotOut)
            .alpha(0f)
            .setDuration(220L)
            .setInterpolator(AccelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    swapContent()
                    showingBack = false
                    rotationX = 0f
                    rotationY = 0f
                    translationX = enterX
                    rotation = rotIn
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
                        .setDuration(220L)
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
        if (!interactiveSwipe) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchStartX = event.x
                touchStartY = event.y
                startedInSideZone = classifySideZone(event.x)
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - touchStartX)
                val dy = abs(event.y - touchStartY)
                if (dx > dp(12f) && dx > dy) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_UP -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                val dx = event.x - touchStartX
                val dy = event.y - touchStartY
                val absDx = abs(dx)
                val absDy = abs(dy)
                val isHorizSwipe = absDx > dp(28f) && absDx > absDy
                val isVertSwipe = absDy > dp(28f) && absDy > absDx
                val isTap = absDx < dp(12f) && absDy < dp(12f)

                if (!isDuplexSheet) {
                    // Single-sided mode: horizontal swipe anywhere changes page!
                    if (isHorizSwipe) {
                        if (dx < 0f && canGoNext) {
                            onNextSheetListener?.invoke()
                            return true
                        } else if (dx > 0f && canGoPrev) {
                            onPrevSheetListener?.invoke()
                            return true
                        }
                    } else if (isTap && enableSheetSwipe) {
                        if (startedInSideZone == 1 && canGoNext) {
                            onNextSheetListener?.invoke()
                            return true
                        } else if (startedInSideZone == -1 && canGoPrev) {
                            onPrevSheetListener?.invoke()
                            return true
                        }
                    }
                    return true
                }

                // Double-sided / Custom Duplex mode:
                // Outer left/right side strips navigate physical sheets WITHOUT flipping!
                if (enableSheetSwipe && startedInSideZone != 0) {
                    if (isHorizSwipe) {
                        if (dx < 0f && canGoNext) {
                            onNextSheetListener?.invoke()
                            return true
                        } else if (dx > 0f && canGoPrev) {
                            onPrevSheetListener?.invoke()
                            return true
                        }
                    } else if (isTap) {
                        if (startedInSideZone == 1 && canGoNext) {
                            onNextSheetListener?.invoke()
                            return true
                        } else if (startedInSideZone == -1 && canGoPrev) {
                            onPrevSheetListener?.invoke()
                            return true
                        }
                    }
                }

                // Center area (on the page): tap or swipe flips Front <-> Back in 3D!
                if (isTap || isHorizSwipe || isVertSwipe) {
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

    /** Returns -1 for left side gutter, +1 for right side gutter, 0 for center page area. */
    private fun classifySideZone(x: Float): Int {
        if (!enableSheetSwipe || width <= 0) return 0
        val strip = width * 0.16f
        val leftBoundary = if (lastSheetRect.width() > 0f) maxOf(strip, lastSheetRect.left - dp(2f)) else strip
        val rightBoundary = if (lastSheetRect.width() > 0f) minOf(width - strip, lastSheetRect.right + dp(2f)) else (width - strip)
        return when {
            x <= leftBoundary -> -1
            x >= rightBoundary -> 1
            else -> 0
        }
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

        // Reserve subtle side arrow gutters when sheet-swiping is enabled on main preview
        val sidePad = if (enableSheetSwipe) dp(30f) else dp(12f)
        val aspect = if (orientation == ResolvedOrientation.LANDSCAPE) 1.38f else 0.72f
        val maxH = h - dp(26f)
        val maxW = w - sidePad * 2f
        var sheetW = maxH * aspect
        var sheetH = maxH
        if (sheetW > maxW) {
            sheetW = maxW
            sheetH = sheetW / aspect
        }
        val left = (w - sheetW) / 2f
        val top = dp(4f) + (maxH - sheetH) / 2f
        val rect = RectF(left, top, left + sheetW, top + sheetH)
        lastSheetRect.set(rect)

        // Subtle side page-turn strips & chevron arrows so users instantly see where to swipe/tap for next/prev sheet
        if (enableSheetSwipe) {
            if (canGoPrev) {
                val gLeft = RectF(0f, rect.top, dp(26f), rect.bottom)
                canvas.drawRect(gLeft, sideZoneBg)
                canvas.drawText("‹", gLeft.centerX(), gLeft.centerY() + dp(10f), sideArrowPaint)
            }
            if (canGoNext) {
                val gRight = RectF(w - dp(26f), rect.top, w, rect.bottom)
                canvas.drawRect(gRight, sideZoneBg)
                canvas.drawText("›", gRight.centerX(), gRight.centerY() + dp(10f), sideArrowPaint)
            }
        }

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
            canvas.drawText("BLANK BACK", rect.centerX(), rect.centerY() + dp(5f), upText)
            upText.color = Color.parseColor("#0D0F12")
        } else if (thumb != null && !thumb.isRecycled) {
            val inset = dp(3f)
            val dst = RectF(rect.left + inset, rect.top + inset, rect.right - inset, rect.bottom - inset)
            canvas.save()
            if (rot180) {
                canvas.rotate(180f, dst.centerX(), dst.centerY())
            }
            canvas.drawBitmap(thumb, null, dst, bmpPaint)
            canvas.restore()
        } else {
            canvas.save()
            if (rot180) {
                canvas.rotate(180f, rect.centerX(), rect.centerY())
            }
            val padX = rect.width() * 0.14f
            canvas.drawText("TOP ↑", rect.centerX(), rect.top + dp(40f), upText)
            var y = rect.top + dp(58f)
            var lineIdx = 0
            while (y < rect.bottom - dp(22f) && lineIdx < 9) {
                val trim = if (lineIdx == 8) rect.width() * 0.30f else 0f
                canvas.drawLine(rect.left + padX, y, rect.right - padX - trim, y, linePaint)
                y += dp(14f)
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

        // Compact corner page badge
        val badgeW = dp(82f).coerceAtMost(rect.width() - dp(10f))
        val bRect = RectF(rect.left + dp(4f), rect.top + dp(4f), rect.left + dp(4f) + badgeW, rect.top + dp(20f))
        canvas.drawRect(bRect, badgeBg)
        badgeText.color = if (isBack) Color.parseColor("#38BDF8") else Color.parseColor("#FFD60A")
        canvas.drawText(label, bRect.centerX(), bRect.centerY() + dp(3.5f), badgeText)

        // 180° indicator badge if rotated
        if (rot180 && (!isBack || hasBackPage)) {
            val wRect = RectF(rect.right - dp(38f), rect.top + dp(4f), rect.right - dp(4f), rect.top + dp(20f))
            canvas.drawRect(wRect, badgeWarnBg)
            badgeText.color = Color.BLACK
            canvas.drawText("180°", wRect.centerX(), wRect.centerY() + dp(3.5f), badgeText)
        }

        // Bottom hint explaining both flip and side-swipe gestures
        val footer = when {
            !isDuplexSheet && enableSheetSwipe -> "SWIPE ‹ › ANYWHERE: PREV / NEXT PAGE"
            !isDuplexSheet -> "SINGLE SHEET • SLIDES OFF FOR NEXT PAGE"
            enableSheetSwipe && flipDirection == FlipDirection.HORIZONTAL ->
                "CENTER: ⇄ FLIP  •  SIDES ‹ ›: PREV/NEXT PAPER"
            enableSheetSwipe ->
                "CENTER: ⇅ FLIP  •  SIDES ‹ ›: PREV/NEXT PAPER"
            flipDirection == FlipDirection.HORIZONTAL ->
                if (isBack) "BACK • TAP/SWIPE ⇄ FOR FRONT" else "FRONT • TAP/SWIPE ⇄ BOOK FLIP"
            else ->
                if (isBack) "BACK • TAP/SWIPE ⇅ FOR FRONT" else "FRONT • TAP/SWIPE ⇅ CALENDAR FLIP"
        }
        canvas.drawText(footer, w / 2f, h - dp(5f), hintText)
    }
}
