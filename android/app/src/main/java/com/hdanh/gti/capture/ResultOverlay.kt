package com.hdanh.gti.capture

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView

/**
 * Result surface for a capture.
 *
 * Shows the translated image full screen with a green border around the display edge, in a
 * `TYPE_APPLICATION_OVERLAY` window so it can sit on top of whatever the user was looking at.
 * It is created only after a capture has finished, so it is never part of the frame that gets
 * translated. Tapping it dismisses it.
 */
class ResultOverlay(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var root: View? = null
    private var shownBitmap: Bitmap? = null

    fun showImage(bitmap: Bitmap): Boolean {
        dismiss()
        shownBitmap = bitmap
        val holder = ImageView(context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        return show(holder, "Translated · tap to dismiss", border = true)
    }

    fun showMessage(message: String): Boolean {
        dismiss()
        val holder = TextView(context).apply {
            text = message
            textSize = 18f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        return show(holder, "Tap to dismiss", border = false)
    }

    fun showRegionImage(bitmap: Bitmap, region: Rect): Boolean {
        dismiss()
        shownBitmap = bitmap

        val density = context.resources.displayMetrics.density
        val box = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                region.width(),
                region.height()
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = region.left
                topMargin = region.top
            }
            addView(
                ImageView(context).apply {
                    setImageBitmap(bitmap)
                    scaleType = ImageView.ScaleType.FIT_XY
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
            )
            // Green border overlay
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        setColor(Color.TRANSPARENT)
                        setStroke((2 * density).toInt(), 0xFF00C853.toInt())
                    }
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                }
            )
        }

        val rootLayout = FrameLayout(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(box)
            setOnClickListener { dismiss() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val loc = IntArray(2)
                getLocationOnScreen(loc)
                box.translationX = -loc[0].toFloat()
                box.translationY = -loc[1].toFloat()
            }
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

        return try {
            windowManager.addView(rootLayout, params)
            root = rootLayout
            true
        } catch (t: Throwable) {
            root = null
            shownBitmap?.recycle()
            shownBitmap = null
            false
        }
    }

    private fun show(content: View, hint: String, border: Boolean): Boolean {
        val density = context.resources.displayMetrics.density
        val frame = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            if (border) {
                // Drawn above the image, so the green edge is always visible.
                addView(
                    View(context).apply {
                        background = GradientDrawable().apply {
                            setColor(Color.TRANSPARENT)
                            setStroke((6 * density).toInt(), 0xFF00C853.toInt())
                        }
                    },
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
            }
            addView(
                TextView(context).apply {
                    text = hint
                    textSize = 13f
                    setTextColor(Color.WHITE)
                    setBackgroundColor(0xCC000000.toInt())
                    setPadding(24, 12, 24, 12)
                },
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL }
            )
            setOnClickListener { dismiss() }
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

        return try {
            windowManager.addView(frame, params)
            root = frame
            true
        } catch (t: Throwable) {
            root = null
            shownBitmap?.recycle()
            shownBitmap = null
            false
        }
    }

    fun dismiss() {
        val current = root
        val bitmap = shownBitmap
        root = null
        shownBitmap = null
        if (current != null) {
            try {
                windowManager.removeViewImmediate(current)
            } catch (_: Throwable) {
            }
            if (current is android.view.ViewGroup) {
                current.removeAllViews()
            }
        }
        bitmap?.recycle()
    }
}
