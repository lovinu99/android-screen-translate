package com.hdanh.gti.capture

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * Full-screen overlay that lets the user drag a rectangle to select a screen region.
 *
 * Returns the selected [Rect] in physical screen pixel coordinates so it aligns 1:1 with
 * full-display screenshots and [ResultOverlay.showRegionImage].
 */
class RegionSelectorOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var root: RootFrameLayout? = null

    val isShowing: Boolean
        get() = root != null

    fun show(onSelected: (Rect) -> Unit, onCancel: () -> Unit): Boolean {
        if (isShowing) {
            dismiss()
        }

        val screenSize = getScreenSize()
        val screenW = screenSize.x
        val screenH = screenSize.y
        val density = context.resources.displayMetrics.density
        val minSizePx = (24 * density).toInt()

        val handleCancel = {
            dismiss()
            onCancel()
        }

        val selectionView = SelectionView(
            context = context,
            screenW = screenW,
            screenH = screenH,
            minSizePx = minSizePx,
            onSelect = { screenRect ->
                dismiss()
                onSelected(screenRect)
            },
        )

        val cancelPill = TextView(context).apply {
            text = "Cancel"
            textSize = 13f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(0xB3000000.toInt())
                cornerRadius = 18f * density
            }
            setPadding(
                (20 * density).toInt(),
                (8 * density).toInt(),
                (20 * density).toInt(),
                (8 * density).toInt()
            )
            setOnClickListener { handleCancel() }
        }

        val rootLayout = RootFrameLayout(context, handleCancel).apply {
            addView(
                selectionView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            addView(
                cancelPill,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    topMargin = (48 * density).toInt()
                }
            )
            isFocusableInTouchMode = true
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fitInsetsTypes = 0
            }
        }

        root = rootLayout
        return try {
            windowManager.addView(rootLayout, params)
            rootLayout.requestFocus()
            true
        } catch (t: Throwable) {
            root = null
            false
        }
    }

    fun dismiss() {
        val current = root
        root = null
        if (current != null) {
            try {
                windowManager.removeViewImmediate(current)
            } catch (_: Throwable) {
            }
        }
    }

    private fun getScreenSize(): Point {
        val point = Point()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            point.x = bounds.width()
            point.y = bounds.height()
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(point)
        }
        return point
    }

    private class RootFrameLayout(
        context: Context,
        private val onBack: () -> Unit
    ) : FrameLayout(context) {

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                onBack()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    private class SelectionView(
        context: Context,
        private val screenW: Int,
        private val screenH: Int,
        private val minSizePx: Int,
        private val onSelect: (Rect) -> Unit
    ) : View(context) {

        private var startRawX = 0f
        private var startRawY = 0f
        private var curRawX = 0f
        private var curRawY = 0f
        private var dragging = false
        private val loc = IntArray(2)

        private val scrimPaint = Paint().apply { color = 0x77000000.toInt() }
        private val initialScrimPaint = Paint().apply { color = 0x55000000.toInt() }
        private val borderPaint = Paint().apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * context.resources.displayMetrics.density
            isAntiAlias = true
        }
        private val cornerPaint = Paint().apply {
            color = 0xFF3B82F6.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3.5f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
            isAntiAlias = true
        }
        private val cornerArmLength = 14f * context.resources.displayMetrics.density

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX.coerceIn(0f, screenW.toFloat())
                    startRawY = event.rawY.coerceIn(0f, screenH.toFloat())
                    curRawX = startRawX
                    curRawY = startRawY
                    dragging = true
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (dragging) {
                        curRawX = event.rawX.coerceIn(0f, screenW.toFloat())
                        curRawY = event.rawY.coerceIn(0f, screenH.toFloat())
                        invalidate()
                        return true
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        curRawX = event.rawX.coerceIn(0f, screenW.toFloat())
                        curRawY = event.rawY.coerceIn(0f, screenH.toFloat())
                        val rect = Rect(
                            minOf(startRawX, curRawX).toInt(),
                            minOf(startRawY, curRawY).toInt(),
                            maxOf(startRawX, curRawX).toInt(),
                            maxOf(startRawY, curRawY).toInt()
                        )
                        if (rect.width() >= minSizePx && rect.height() >= minSizePx) {
                            onSelect(rect)
                        } else {
                            dragging = false
                            invalidate()
                        }
                        return true
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    invalidate()
                }
            }
            return super.onTouchEvent(event)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!dragging) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), initialScrimPaint)
                return
            }

            getLocationOnScreen(loc)
            val offsetX = loc[0].toFloat()
            val offsetY = loc[1].toFloat()

            val left = (minOf(startRawX, curRawX) - offsetX).coerceIn(0f, width.toFloat())
            val top = (minOf(startRawY, curRawY) - offsetY).coerceIn(0f, height.toFloat())
            val right = (maxOf(startRawX, curRawX) - offsetX).coerceIn(0f, width.toFloat())
            val bottom = (maxOf(startRawY, curRawY) - offsetY).coerceIn(0f, height.toFloat())

            // Draw 4 scrim strips around the cutout so the region stays completely clear.
            canvas.drawRect(0f, 0f, width.toFloat(), top, scrimPaint)
            canvas.drawRect(0f, bottom, width.toFloat(), height.toFloat(), scrimPaint)
            canvas.drawRect(0f, top, left, bottom, scrimPaint)
            canvas.drawRect(right, top, width.toFloat(), bottom, scrimPaint)

            canvas.drawRect(left, top, right, bottom, borderPaint)

            val arm = minOf(cornerArmLength, (right - left) / 2f, (bottom - top) / 2f)
            // Top-left
            canvas.drawLine(left, top + arm, left, top, cornerPaint)
            canvas.drawLine(left, top, left + arm, top, cornerPaint)
            // Top-right
            canvas.drawLine(right - arm, top, right, top, cornerPaint)
            canvas.drawLine(right, top, right, top + arm, cornerPaint)
            // Bottom-left
            canvas.drawLine(left, bottom - arm, left, bottom, cornerPaint)
            canvas.drawLine(left, bottom, left + arm, bottom, cornerPaint)
            // Bottom-right
            canvas.drawLine(right - arm, bottom, right, bottom, cornerPaint)
            canvas.drawLine(right, bottom - arm, right, bottom, cornerPaint)
        }
    }
}
