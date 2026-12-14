package com.hdanh.gti.capture

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/** Test surface for the FLAG_SECURE case: the system must refuse to screenshot this window. */
class SecureTestActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContentView(
            TextView(this).apply {
                text = "FLAG_SECURE test window\nthis content must not be captured"
                textSize = 22f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.rgb(30, 30, 30))
            }
        )
    }

    override fun onBackPressed() {
        finish()
    }
}
