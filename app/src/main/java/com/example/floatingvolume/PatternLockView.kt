package com.example.floatingvolume

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * Pure Android Canvas 3x3 pattern lock grid (zero external dependencies).
 * Supports invisible pattern mode, auto-filled intermediate nodes, haptics, and AMOLED/Light parity.
 */
class PatternLockView(context: Context) : View(context) {

    var invisiblePattern: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var darkTheme: Boolean = true
        set(value) {
            field = value
            updatePaints()
            invalidate()
        }

    var inputEnabled: Boolean = true
    var onPatternComplete: ((List<Int>) -> Unit)? = null

    private val nodeCentersX = FloatArray(9)
    private val nodeCentersY = FloatArray(9)
    private val selectedNodes = ArrayList<Int>(9)
    private val path = Path()

    private var cellSize = 0f
    private var hitRadius = 0f
    private var dragX = 0f
    private var dragY = 0f
    private var isDragging = false
    private var isErrorState = false

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    init {
        isClickable = true
        isFocusable = true
        updatePaints()
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun updatePaints() {
        val baseRing = if (darkTheme) Color.parseColor("#2A2D38") else Color.parseColor("#CBD5E1")
        val baseDot = if (darkTheme) Color.parseColor("#64748B") else Color.parseColor("#94A3B8")
        val activeColor = if (isErrorState) Color.parseColor("#EF4444") else Color.parseColor("#2563EB")
        ringPaint.color = baseRing
        ringPaint.strokeWidth = dp(2f)
        dotPaint.color = baseDot
        linePaint.color = activeColor
        linePaint.strokeWidth = dp(3.5f)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desired = dp(260f).toInt()
        val w = resolveSize(desired, widthMeasureSpec)
        val h = resolveSize(w, heightMeasureSpec)
        val size = min(w, h)
        setMeasuredDimension(size, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val usable = min(w, h).toFloat()
        cellSize = usable / 3f
        hitRadius = (cellSize * 0.44f).coerceAtLeast(dp(24f))
        val offsetX = (w - usable) / 2f
        val offsetY = (h - usable) / 2f
        for (i in 0..8) {
            val row = i / 3
            val col = i % 3
            nodeCentersX[i] = offsetX + col * cellSize + cellSize / 2f
            nodeCentersY[i] = offsetY + row * cellSize + cellSize / 2f
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val activeColor = if (isErrorState) Color.parseColor("#EF4444") else Color.parseColor("#2563EB")
        val activeGlow = if (isErrorState) Color.parseColor("#33EF4444") else Color.parseColor("#332563EB")
        val baseRing = if (darkTheme) Color.parseColor("#2A2D38") else Color.parseColor("#CBD5E1")
        val baseDot = if (darkTheme) Color.parseColor("#64748B") else Color.parseColor("#94A3B8")

        val showTrail = !invisiblePattern || isErrorState
        if (showTrail && selectedNodes.isNotEmpty()) {
            path.reset()
            val first = selectedNodes[0]
            path.moveTo(nodeCentersX[first], nodeCentersY[first])
            for (k in 1 until selectedNodes.size) {
                val n = selectedNodes[k]
                path.lineTo(nodeCentersX[n], nodeCentersY[n])
            }
            if (isDragging && !invisiblePattern) {
                path.lineTo(dragX, dragY)
            }
            linePaint.color = activeColor
            canvas.drawPath(path, linePaint)
        }

        val outerRadius = dp(18f).coerceAtMost(cellSize * 0.28f)
        val dotRadius = dp(6f)
        for (i in 0..8) {
            val cx = nodeCentersX[i]
            val cy = nodeCentersY[i]
            val selected = selectedNodes.contains(i) && showTrail
            if (selected) {
                dotPaint.color = activeGlow
                canvas.drawCircle(cx, cy, outerRadius + dp(5f), dotPaint)
                ringPaint.color = activeColor
                canvas.drawCircle(cx, cy, outerRadius, ringPaint)
                dotPaint.color = activeColor
                canvas.drawCircle(cx, cy, dotRadius + dp(1f), dotPaint)
            } else {
                ringPaint.color = baseRing
                canvas.drawCircle(cx, cy, outerRadius, ringPaint)
                dotPaint.color = baseDot
                canvas.drawCircle(cx, cy, dotRadius, dotPaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!inputEnabled) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isErrorState = false
                selectedNodes.clear()
                isDragging = true
                dragX = event.x
                dragY = event.y
                checkAndAddNode(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                dragX = event.x
                dragY = event.y
                checkAndAddNode(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                val snapshot = ArrayList(selectedNodes)
                if (snapshot.isNotEmpty()) {
                    onPatternComplete?.invoke(snapshot)
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun checkAndAddNode(x: Float, y: Float) {
        for (i in 0..8) {
            if (selectedNodes.contains(i)) continue
            if (hypot((x - nodeCentersX[i]).toDouble(), (y - nodeCentersY[i]).toDouble()) <= hitRadius) {
                if (selectedNodes.isNotEmpty()) {
                    val mid = AppLockManager.intermediatePatternNode(selectedNodes.last(), i)
                    if (mid != null && !selectedNodes.contains(mid)) {
                        selectedNodes.add(mid)
                    }
                }
                selectedNodes.add(i)
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                break
            }
        }
    }

    fun showError() {
        isErrorState = true
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        invalidate()
        animate().translationX(dp(10f)).setDuration(45L).withEndAction {
            animate().translationX(-dp(10f)).setDuration(60L).withEndAction {
                animate().translationX(0f).setDuration(45L).withEndAction {
                    postDelayed({
                        clearPattern()
                    }, 350L)
                }.start()
            }.start()
        }.start()
    }

    fun clearPattern() {
        isErrorState = false
        isDragging = false
        selectedNodes.clear()
        invalidate()
    }
}
