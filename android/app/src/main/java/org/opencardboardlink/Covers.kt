package org.opencardboardlink

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Laid by the helper over app windows that must not get keys (Android 6 and 7). It takes no keys or touches itself.
 * This one is invisible, and works only while its task has Android's focus: see [Cover].
 */
open class ClearCover : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }
}

/** Hides the app under it, so that Android passes it over. */
class OpaqueCover : ClearCover() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "Paused while you use another window.\nSelect this one to go on."
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.rgb(28, 30, 35))
        })
    }
}
