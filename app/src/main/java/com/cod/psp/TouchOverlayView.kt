package com.cod.psp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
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
        TouchBtn("USE/RLD", 4),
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
    private var lookMask = 0

    private val clearLookRunnable = Runnable {
        if (lookMask != 0) {
            lookMask = 0
            dispatchInput()
        }
    }

    private val paintBtn = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 30, 30, 30)
        style = Paint.Style.FILL
    }
    private val paintBtnActive = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 220, 140, 30)
        style = Paint.Style.FILL
    }
    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 28f
    }
    private val paintStickBase = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(70, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val paintStickKnob = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 255, 255, 255)
        style = Paint.Style.FILL
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val fw = w.toFloat()
        val fh = h.toFloat()
        stickRadius = (fh * 0.14f).coerceAtLeast(80f)
        stickOriginX = fw * 0.14f
        stickOriginY = fh * 0.72f
        stickCurX = stickOriginX
        stickCurY = stickOriginY

        val bs = fh * 0.13f
        val pad = fh * 0.03f
        paintText.textSize = (bs * 0.25f).coerceIn(20f, 34f)

        // Right-side FPS layout
        buttons[0].rect.set(fw - bs * 2.3f, fh - bs * 2.2f, fw - bs * 1.1f, fh - bs * 1.0f) // FIRE (R)
        buttons[1].rect.set(fw - bs * 1.2f, fh - bs * 3.3f, fw - pad, fh - bs * 2.1f)       // AIM (L)
        buttons[2].rect.set(fw - bs * 1.2f, fh - bs * 1.1f, fw - pad, fh - pad)             // OK / Cross
        buttons[3].rect.set(fw - bs * 3.5f, fh - bs * 1.2f, fw - bs * 2.4f, fh - pad)       // USE / RELOAD
        buttons[4].rect.set(fw - bs * 2.3f, fh - bs * 0.9f, fw - bs * 1.3f, fh - pad)       // CROUCH
        buttons[5].rect.set(fw - bs * 1.2f, pad * 2f, fw - pad, pad * 2f + bs * 0.8f)       // WEAPON
        buttons[6].rect.set(fw - bs * 2.4f, pad * 2f, fw - bs * 1.3f, pad * 2f + bs * 0.8f) // GRENADE

        // Top center START / SELECT
        val cw = fw * 0.5f
        buttons[7].rect.set(cw + 12f, pad, cw + bs * 1.3f, pad + bs * 0.65f)                // START
        buttons[8].rect.set(cw - bs * 1.3f, pad, cw - 12f, pad + bs * 0.65f)                // SELECT
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Left virtual analog stick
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

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val x = event.getX(idx)
                val y = event.getY(idx)
                val hit = buttons.firstOrNull { it.rect.contains(x, y) }
                if (hit != null) {
                    btnPointers[pid] = hit.bit
                } else if (x < width * 0.45f && stickPointerId == -1) {
                    stickPointerId = pid
                    stickOriginX = x
                    stickOriginY = y
                    stickCurX = x
                    stickCurY = y
                } else if (x >= width * 0.45f && lookPointerId == -1) {
                    lookPointerId = pid
                    lookLastX = x
                    lookLastY = y
                    lookMask = 0
                }
                dispatchInput()
                invalidate()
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
                    } else if (p == lookPointerId) {
                        val dx = x - lookLastX
                        val dy = y - lookLastY
                        if (hypot(dx, dy) > 4f) {
                            var lm = 0
                            val thresh = 3.5f
                            if (dx > thresh) lm = lm or (1 shl 8)   // Circle (Look Right)
                            if (dx < -thresh) lm = lm or (1 shl 1)  // Square (Look Left)
                            if (dy < -thresh) lm = lm or (1 shl 9)  // Triangle (Look Up)
                            if (dy > thresh) lm = lm or (1 shl 0)   // Cross (Look Down)
                            lookMask = lm
                            lookLastX = x
                            lookLastY = y
                            removeCallbacks(clearLookRunnable)
                            postDelayed(clearLookRunnable, 45L)
                        }
                    }
                }
                dispatchInput()
                invalidate()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                btnPointers.remove(pid)
                if (pid == stickPointerId) {
                    stickPointerId = -1
                    stickOriginX = width * 0.14f
                    stickOriginY = height * 0.72f
                    stickCurX = stickOriginX
                    stickCurY = stickOriginY
                }
                if (pid == lookPointerId) {
                    lookPointerId = -1
                    lookMask = 0
                    removeCallbacks(clearLookRunnable)
                }
                dispatchInput()
                invalidate()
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
        onInputChanged?.invoke(mask, lx, ly, 0, 0)
    }
}
