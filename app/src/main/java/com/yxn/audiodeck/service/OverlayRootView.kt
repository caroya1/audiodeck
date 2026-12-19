package com.yxn.audiodeck.service

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import com.yxn.audiodeck.R

/**
 * Full-screen transparent host for the quick panel. It makes the panel modal:
 * touches outside the card dismiss it (and do not leak to the screen below),
 * Back dismisses it, and any touch inside keeps the idle timer alive.
 */
class OverlayRootView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    var onOutsideTouch: (() -> Unit)? = null
    var onBackPressedAction: (() -> Unit)? = null
    var onInsideInteraction: (() -> Unit)? = null

    private var card: View? = null
    private var gestureStartedInside = false

    override fun onFinishInflate() {
        super.onFinishInflate()
        card = findViewById(R.id.overlayCard)
    }

    private fun isInsideCard(event: MotionEvent): Boolean {
        val target = card ?: return false
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        val x = event.rawX
        val y = event.rawY
        return x >= location[0] && x < location[0] + target.width &&
            y >= location[1] && y < location[1] + target.height
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                gestureStartedInside = isInsideCard(event)
                if (!gestureStartedInside) {
                    onOutsideTouch?.invoke()
                    return true
                }
                onInsideInteraction?.invoke()
                return super.dispatchTouchEvent(event)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val deliver = gestureStartedInside
                gestureStartedInside = false
                if (deliver) {
                    onInsideInteraction?.invoke()
                    return super.dispatchTouchEvent(event)
                }
                return true
            }
            else -> {
                if (!gestureStartedInside) return true
                if (event.actionMasked == MotionEvent.ACTION_MOVE ||
                    event.actionMasked == MotionEvent.ACTION_POINTER_DOWN
                ) {
                    onInsideInteraction?.invoke()
                }
                return super.dispatchTouchEvent(event)
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) onBackPressedAction?.invoke()
            return true
        }
        return super.dispatchKeyEvent(event)
    }
}
