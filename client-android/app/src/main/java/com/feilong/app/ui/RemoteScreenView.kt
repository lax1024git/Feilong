package com.feilong.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import org.json.JSONObject
import kotlin.math.abs

class RemoteScreenView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    var onCtrl: ((JSONObject) -> Unit)? = null
    var onZoomChanged: ((Int) -> Unit)? = null
    var mode: Mode = Mode.Pointer

    private var bmp: Bitmap? = null
    private val matrix = Matrix()
    private val inverse = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private var scale = 1f
    private var panX = 0f
    private var panY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downT = 0L
    private var moved = false
    private var pinching = false
    private var lastY = 0f
    private var lastNx = 0.0
    private var lastNy = 0.0
    private var downSent = false

    enum class Mode { Pointer, Right, Wheel }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            pinching = true
            val ns = (scale * detector.scaleFactor).coerceIn(1f, 8f)
            val fx = detector.focusX
            val fy = detector.focusY
            panX = fx - (fx - panX) * (ns / scale)
            panY = fy - (fy - panY) * (ns / scale)
            scale = ns
            if (scale <= 1.02f) {
                scale = 1f
                panX = 0f
                panY = 0f
            }
            rebuild()
            invalidate()
            notifyZoom()
            return true
        }
    })

    fun setFrame(frame: Bitmap?) {
        val old = bmp
        bmp = frame
        if (old != null && old !== frame && !old.isRecycled) {
            runCatching { old.recycle() }
        }
        rebuild()
        invalidate()
    }

    fun currentZoomPercent(): Int = (scale * 100).toInt()

    fun toggleZoom() {
        if (scale > 1.05f) {
            scale = 1f
            panX = 0f
            panY = 0f
        } else {
            scale = 2.2f
        }
        rebuild()
        invalidate()
        notifyZoom()
    }

    private fun notifyZoom() {
        onZoomChanged?.invoke(currentZoomPercent())
    }

    private fun rebuild() {
        val b = bmp ?: return
        if (width <= 0 || height <= 0) return
        val fit = minOf(width / b.width.toFloat(), height / b.height.toFloat())
        val dw = b.width * fit
        val dh = b.height * fit
        val ox = (width - dw) / 2f
        val oy = (height - dh) / 2f
        matrix.reset()
        matrix.postScale(fit, fit)
        matrix.postTranslate(ox, oy)
        matrix.postScale(scale, scale, width / 2f, height / 2f)
        matrix.postTranslate(panX, panY)
        matrix.invert(inverse)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rebuild()
    }

    override fun onDraw(canvas: Canvas) {
        val b = bmp ?: return
        if (width > 0 && height > 0) rebuild()
        canvas.drawBitmap(b, matrix, paint)
    }

    private fun map(x: Float, y: Float): Pair<Double, Double>? {
        val b = bmp ?: return null
        val pts = floatArrayOf(x, y)
        inverse.mapPoints(pts)
        val nx = pts[0] / b.width
        val ny = pts[1] / b.height
        if (nx.isNaN() || ny.isNaN()) return null
        return nx.toDouble().coerceIn(0.0, 1.0) to ny.toDouble().coerceIn(0.0, 1.0)
    }

    private fun mouse(a: String, x: Double, y: Double, btn: String? = null, dy: Int? = null) {
        val o = JSONObject().put("t", "mouse").put("a", a).put("x", x).put("y", y)
        if (btn != null) o.put("b", btn)
        if (dy != null) o.put("dy", dy)
        onCtrl?.invoke(o)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        if (event.pointerCount >= 2) {
            pinching = true
            if (downSent) {
                mouse("up", lastNx, lastNy, "left")
                downSent = false
            }
            return true
        }
        val n = map(event.x, event.y) ?: return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinching = false
                moved = false
                downSent = false
                downX = event.x
                downY = event.y
                lastY = event.y
                downT = System.currentTimeMillis()
                lastNx = n.first
                lastNy = n.second
                if (mode == Mode.Right) {
                    mouse("down", n.first, n.second, "right")
                    downSent = true
                } else if (mode == Mode.Wheel) {
                    mouse("move", n.first, n.second)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (pinching) {
                    panX += event.x - downX
                    panY += event.y - downY
                    downX = event.x
                    downY = event.y
                    rebuild()
                    invalidate()
                    notifyZoom()
                    return true
                }
                lastNx = n.first
                lastNy = n.second
                if (abs(event.x - downX) + abs(event.y - downY) > 12) moved = true
                when (mode) {
                    Mode.Wheel -> {
                        val dy = lastY - event.y
                        lastY = event.y
                        if (abs(dy) > 6) mouse("wheel", n.first, n.second, dy = (-dy * 10).toInt())
                    }
                    Mode.Right -> mouse("move", n.first, n.second, "right")
                    Mode.Pointer -> {
                        if (moved && !downSent) {
                            mouse("down", n.first, n.second, "left")
                            downSent = true
                        }
                        mouse("move", n.first, n.second, if (downSent) "left" else null)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pinching) {
                    pinching = false
                    return true
                }
                val held = System.currentTimeMillis() - downT
                when {
                    mode == Mode.Wheel -> {}
                    mode == Mode.Right -> mouse("up", n.first, n.second, "right")
                    downSent -> mouse("up", n.first, n.second, "left")
                    held > 480 -> {
                        mouse("down", n.first, n.second, "right")
                        mouse("up", n.first, n.second, "right")
                    }
                    else -> {
                        mouse("down", n.first, n.second, "left")
                        mouse("up", n.first, n.second, "left")
                    }
                }
            }
        }
        return true
    }
}
