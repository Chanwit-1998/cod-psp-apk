package com.cod.psp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

class TouchOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onInputChanged: ((mask: Int, lx: Int, ly: Int, rx: Int, ry: Int) -> Unit)? = null

    private data class TouchBtn(
        val label: String,
        val bit: Int,
        val rect: RectF = RectF()
    )

    private val buttons = listOf(
        TouchBtn("FIRE", 11),
        TouchBtn("AIM", 10),
        TouchBtn("OK ✕", 0),
        TouchBtn("RELOAD", 4),
        TouchBtn("CROUCH", 5),
        TouchBtn("WEAP", 6),
        TouchBtn("NADE", 7),
        TouchBtn("START", 3),
        TouchBtn("SEL", 2)
    )

    private val btnPointers = mutableMapOf<Int, Int>()
    private var stickPointerId = -1
    private var stickOriginX = 0f
    private var stickOriginY = 0f
    private var stickCurX = 0f
    private var stickCurY = 0f
    private var stickRadius = 120f

    private var lookPointerId = -1
    private var lookLastX = 0f
    private var lookLastY = 0f
    private var lookAccX = 0f
    private var lookAccY = 0f
    private var lookMask = 0

    private var lastMask = -1
    private var lastLx = 0
    private var lastLy = 0

    private val clearLookRunnable = Runnable {
        if (lookMask != 0) {
            lookMask = 0
            lookAccX = 0f
            lookAccY = 0f
            dispatchInput()
        }
    }

    private val paintBtn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 20, 20, 20)
        style = Paint.Style.FILL
    }
    private val paintBtnActive = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 230, 145, 30)
        style = Paint.Style.FILL
    }
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 26f
    }
    private val paintStickBase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val paintStickKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 255, 255, 255)
        style = Paint.Style.FILL
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val fw = w.toFloat()
        val fh = h.toFloat()
        stickRadius = (fh * 0.145f).coerceAtLeast(85f)
        stickOriginX = fw * 0.14f
        stickOriginY = fh * 0.70f
        stickCurX = stickOriginX
        stickCurY = stickOriginY

        val bs = fh * 0.125f
        val gap = fh * 0.022f
        val pad = fh * 0.03f
        paintText.textSize = (bs * 0.24f).coerceIn(19f, 32f)

        // Right-side non-overlapping FPS layout
        val col1R = fw - pad
        val col1L = col1R - bs * 1.15f
        val col2R = col1L - gap
        val col2L = col2R - bs * 1.30f
        val col3R = col2L - gap
        val col3L = col3R - bs * 1.10f

        val rowBotB = fh - pad
        val rowBotT = rowBotB - bs * 0.85f
        val rowMidB = rowBotT - gap
        val rowMidT = rowMidB - bs * 1.15f
        val rowTopB = rowMidT - gap
        val rowTopT = rowTopB - bs * 1.00f

        buttons[0].rect.set(col2L, rowMidT, col2R, rowMidB) // FIRE (R) - large thumb button
        buttons[1].rect.set(col1L, rowMidT - bs * 0.35f, col1R, rowMidB - bs * 0.35f) // AIM (L)
        buttons[2].rect.set(col1L, rowBotT, col1R, rowBotB) // OK / Cross
        buttons[3].rect.set(col3L, rowMidT + bs * 0.25f, col3R, rowMidB + bs * 0.25f) // RELOAD / USE
        buttons[4].rect.set(col2L, rowBotT, col2R, rowBotB) // CROUCH

        // Top-right weapon & grenade
        buttons[5].rect.set(col1L, pad, col1R, pad + bs * 0.75f) // WEAP
        buttons[6].rect.set(col2L, pad, col2R, pad + bs * 0.75f) // NADE

        // Top-center START / SELECT
        val cw = fw * 0.5f
        buttons[7].rect.set(cw + 10f, pad, cw + bs * 1.25f, pad + bs * 0.62f) // START
        buttons[8].rect.set(cw - bs * 1.25f, pad, cw - 10f, pad + bs * 0.62f) // SELECT

        // Keep unused variable warning clear
        if (rowTopT < 0f) Unit
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawCircle(stickOriginX, stickOriginY, stickRadius, paintStickBase)
        canvas.drawCircle(stickCurX, stickCurY, stickRadius * 0.42f, paintStickKnob)

        val activeBits = btnPointers.values.toSet()
        for (b in buttons) {
            val p = if (b.bit in activeBits) paintBtnActive else paintBtn
            canvas.drawRoundRect(b.rect, 18f, 18f, p)
            canvas.drawRoundRect(b.rect, 18f, 18f, paintStroke)
            val ty = b.rect.centerY() - (paintText.descent() + paintText.ascent()) / 2f
            canvas.drawText(b.label, b.rect.centerX(), ty, paintText)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        val idx = event.actionIndex
        val pid = event.getPointerId(idx)
        var needRedraw = false

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = buttons.firstOrNull { it.rect.contains(x, y) }
                if (hit != null) {
                    btnPointers[pid] = hit.bit
                    needRedraw = true
                } else if (x < width * 0.45f && stickPointerId == -1) {
                    stickPointerId = pid
                    stickOriginX = x
                    stickOriginY = y
                    stickCurX = x
                    stickCurY = y
                    needRedraw = true
                } else if (x >= width * 0.45f && lookPointerId == -1) {
                    lookPointerId = pid
                    lookLastX = x
                    lookLastY = y
                    lookAccX = 0f
                    lookAccY = 0f
                    lookMask = 0
                }
                dispatchInput()
                if (needRedraw) invalidate()
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val p = event.getPointerId(i)
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (p == stickPointerId) {
                        val dx = x - stickOriginX
                        val dy = y - stickOriginY
                        val dist = hypot(dx, dy)
                        if (dist > stickRadius) {
                            stickCurX = stickOriginX + (dx / dist) * stickRadius
                            stickCurY = stickOriginY + (dy / dist) * stickRadius
                        } else {
                            stickCurX = x
                            stickCurY = y
                        }
                        needRedraw = true
                    } else if (p == lookPointerId) {
                        val dx = x - lookLastX
                        val dy = y - lookLastY
                        lookLastX = x
                        lookLastY = y

                        lookAccX = (lookAccX * 0.5f) + dx
                        lookAccY = (lookAccY * 0.5f) + dy

                        val ax = abs(lookAccX)
                        val ay = abs(lookAccY)
                        val minMove = 1.8f

                        if (ax > minMove || ay > minMove) {
                            var lm = 0
                            // Filter out minor accidental jitter on the perpendicular axis
                            if (ax > minMove && ax >= ay * 0.40f) {
                                lm = lm or if (lookAccX > 0f) (1 shl 8) else (1 shl 1)
                            }
                            if (ay > minMove && ay >= ax * 0.40f) {
                                lm = lm or if (lookAccY < 0f) (1 shl 9) else (1 shl 0)
                            }
                            if (lm != 0) {
                                lookMask = lm
                                removeCallbacks(clearLookRunnable)
                                postDelayed(clearLookRunnable, 70L)
                            }
                        }
                    }
                }
                dispatchInput()
                if (needRedraw) invalidate()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (btnPointers.remove(pid) != null) needRedraw = true
                if (pid == stickPointerId) {
                    stickPointerId = -1
                    stickOriginX = width * 0.14f
                    stickOriginY = height * 0.70f
                    stickCurX = stickOriginX
                    stickCurY = stickOriginY
                    needRedraw = true
                }
                if (pid == lookPointerId) {
                    lookPointerId = -1
                    lookMask = 0
                    lookAccX = 0f
                    lookAccY = 0f
                    removeCallbacks(clearLookRunnable)
                }
                dispatchInput()
                if (needRedraw) invalidate()
            }
        }
        return true
    }

    private fun dispatchInput() {
        var mask = lookMask
        for (bit in btnPointers.values) {
            mask = mask or (1 shl bit)
        }
        val lx = (((stickCurX - stickOriginX) / stickRadius).coerceIn(-1f, 1f) * 32767f).toInt()
        val ly = (((stickCurY - stickOriginY) / stickRadius).coerceIn(-1f, 1f) * 32767f).toInt()
        if (mask != lastMask || lx != lastLx || ly != lastLy) {
            lastMask = mask
            lastLx = lx
            lastLy = ly
            onInputChanged?.invoke(mask, lx, ly, 0, 0)
        }
    }
}
