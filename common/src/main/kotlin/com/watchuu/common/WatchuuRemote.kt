package com.watchuu.common

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView

/**
 * A page in a window, with a pointer for a TV remote: arrows move it, OK clicks where it stands. Past the
 * lower edge the keys go on to the window's buttons. The pointer waits on a human check's box when the
 * page tells where that is, but it never clicks by itself: the press is the person's.
 */
object WatchuuRemote {
    /** The view to put in the window: [web] itself where there is a touch screen, else [web] with the pointer. */
    fun page(web: WebView): View = if (WatchuuCf.isTv(web.context)) Page(web.context, web) else web

    /** Takes [web] out of whatever window part it was put in. */
    fun detach(web: WebView) {
        (web.parent as? android.view.ViewGroup)?.removeView(web)
    }

    @SuppressLint("ViewConstructor")
    private class Page(c: Context, private val web: WebView) : FrameLayout(c) {
        private val density = c.resources.displayMetrics.density
        private val size = (26 * density).toInt()
        private var px = -1f
        private var py = -1f
        private var moved = false
        private var pressing = false

        private val dot = object : View(c) {
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 255, 255, 255) }
            private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(230, 81, 0)
                style = Paint.Style.STROKE
                strokeWidth = 3 * density
            }

            override fun onDraw(canvas: Canvas) {
                val m = width / 2f
                canvas.drawCircle(m, m, m * 0.3f, fill)
                canvas.drawCircle(m, m, m * 0.8f, ring)
            }
        }

        private val aim = object : Runnable {
            override fun run() {
                if (moved || !isAttachedToWindow) return
                runCatching { web.evaluateJavascript(FIND_BOX) { runCatching { aimAt(it) } } }
                postDelayed(this, 700)
            }
        }

        init {
            addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(TextView(c).apply {
                text = "Arrows move the pointer · OK clicks · down past the edge for the buttons"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                textSize = 11f
                val p = (4 * density).toInt()
                setPadding(p, p, p, p)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            addView(dot, LayoutParams(size, size))
            isFocusable = true
            isFocusableInTouchMode = true
            // the page may take the focus after a click (a text field needs it for the keyboard)
            descendantFocusability = FOCUS_BEFORE_DESCENDANTS
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            post(aim)
            // the page itself: without the focus it takes the first press only as "now I have it" and does not click
            postDelayed({ web.requestFocus() }, 200)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(aim)
            super.onDetachedFromWindow()
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (width <= 0 || height <= 0) return
            if (px < 0f) { px = width * 0.3f; py = height * 0.45f }
            place(px, py)
        }

        private fun place(x: Float, y: Float) {
            px = x.coerceIn(0f, width.toFloat())
            py = y.coerceIn(0f, height.toFloat())
            dot.translationX = px - size / 2f
            dot.translationY = py - size / 2f
        }

        private fun aimAt(answer: String?) {
            if (moved) return
            val at = answer?.trim('"')?.split(',')?.mapNotNull { it.toFloatOrNull() }?.takeIf { it.size == 2 } ?: return
            @Suppress("DEPRECATION") val scale = web.scale.takeIf { it > 0f } ?: density
            val x = at[0] * scale
            val y = at[1] * scale
            if (x in 0f..width.toFloat() && y in 0f..height.toFloat()) place(x, y)
            // the box is further down the page: bring it into view, the next look puts the pointer on it
            else if (height > 0 && web.canScrollVertically(if (y > 0f) 1 else -1)) web.scrollBy(0, (y - height / 2f).toInt())
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val step = (if (event.repeatCount > 4) 42 else 14) * density
            val down = event.action == KeyEvent.ACTION_DOWN
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> if (down) move(-step, 0f)
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (down) move(step, 0f)
                KeyEvent.KEYCODE_DPAD_UP -> if (down) move(0f, -step)
                KeyEvent.KEYCODE_DPAD_DOWN -> if (down && !move(0f, step)) {
                    // nothing left below: on to the window's buttons
                    val next = android.view.FocusFinder.getInstance().findNextFocus(rootView as android.view.ViewGroup, this, FOCUS_DOWN)
                    if (next != null && next !== web && next !== this) next.requestFocus(FOCUS_DOWN)
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A ->
                    if (down && event.repeatCount == 0) press()
                else -> return super.dispatchKeyEvent(event)
            }
            return true
        }

        /** False when neither the pointer nor the page can go further that way. */
        private fun move(dx: Float, dy: Float): Boolean {
            moved = true
            val x = px
            val y = py
            place(px + dx, py + dy)
            if (x != px || y != py) return true
            if (dy == 0f || !web.canScrollVertically(if (dy > 0) 1 else -1)) return false
            web.scrollBy(0, dy.toInt())
            return true
        }

        private fun press() {
            if (pressing) return
            pressing = true
            if (!web.hasFocus()) web.requestFocus()
            val x = px
            val y = py
            val start = SystemClock.uptimeMillis()
            touch(MotionEvent.ACTION_DOWN, start, x, y)
            postDelayed({ touch(MotionEvent.ACTION_UP, start, x, y); pressing = false }, 80)
        }

        private fun touch(action: Int, start: Long, x: Float, y: Float) {
            val e = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, x, y, 0)
            e.source = InputDevice.SOURCE_TOUCHSCREEN
            runCatching { web.dispatchTouchEvent(e) }
            e.recycle()
        }
    }

    /** Where the check box is, in page units: "x,y", or nothing while the page shows none. */
    private const val FIND_BOX = """(function(){try{
        var l=[].slice.call(document.querySelectorAll('iframe[src*="challenges.cloudflare.com"],.cf-turnstile'));
        [].forEach.call(document.querySelectorAll('input[name="cf-turnstile-response"]'),function(i){l.push(i.parentElement);});
        for(var n=0;n<l.length;n++){var r=l[n].getBoundingClientRect();if(r.width>=100&&r.height>=40&&r.height<=200)return (r.left+22)+','+(r.top+r.height/2);}
        return '';}catch(e){return '';}})()"""
}
