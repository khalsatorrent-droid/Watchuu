package com.watchuu.common

import android.annotation.SuppressLint
import android.app.Activity
import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import java.util.WeakHashMap

/**
 * Shared Cloudflare helpers for the Watchuu solvers.
 *
 *  - [autoTap]: ticks "Verify you are human" in the solver window by itself. The box is found from
 *    the Turnstile iframe's position, or - when Cloudflare hides it in a closed shadow root - by
 *    searching the page for the phrase and reading where the find-highlight lands on screen.
 *  - [solverView]: on Android TV / Fire TV, adds a pointer moved with the D-pad (OK clicks), so the
 *    box can be ticked with a remote.
 *  - [nudge]: while a hidden browser sits on a challenge, shows it invisibly on the current screen
 *    (touches pass straight through) and ticks the box, so many challenges pass with no window.
 */
object WatchuuCf {
    private const val TAG = "WatchuuCf"
    private const val PHRASE = "Verify you are human"
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var tapping = false
    private var finding = false

    // Turnstile iframe position (CSS px), looking inside open shadow roots as well.
    private const val FIND_JS = """(function(){try{
      function find(root,depth){
        var fr=root.querySelectorAll('iframe[src*="challenges.cloudflare.com"],iframe[src*="turnstile"]');
        for(var i=0;i<fr.length;i++){var r=fr[i].getBoundingClientRect();if(r.width>40&&r.height>20)return r;}
        if(depth>3)return null;
        var all=root.querySelectorAll('*');if(all.length>4000)return null;
        for(var j=0;j<all.length;j++){var s=all[j].shadowRoot;if(s){var q=find(s,depth+1);if(q)return q;}}
        return null;
      }
      var r=find(document,0);if(!r)return '';
      return (r.left+30)+','+(r.top+r.height/2);
    }catch(e){return '';}})()"""

    private const val CHALLENGE_JS = """(function(){try{
      return /just a moment|attention required|security verification|verify you are human|un instant|einen moment/i.test(document.title)||
        !!document.querySelector('#challenge-form,#cf-challenge-running,#challenge-stage,#challenge-body-text,iframe[src*="challenges.cloudflare.com"]');
    }catch(e){return false;}})()"""

    /** These run as main-thread callbacks, where an exception would close the whole app. */
    private inline fun guarded(onError: () -> Unit = {}, block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.w(TAG, "skipped: $e")
            try { onError() } catch (_: Throwable) {}
        }
    }

    // ------------------------------------------------------------------ tapping

    /** One attempt: find the box and press it. [done] gets true when a press was sent. Main thread. */
    private fun tapOnce(wv: WebView, done: (Boolean) -> Unit) {
        try {
            wv.evaluateJavascript(FIND_JS) { raw -> guarded({ done(false) }) {
                val parts = raw?.trim('"')?.split(',')
                val x = parts?.getOrNull(0)?.toFloatOrNull()
                val y = parts?.getOrNull(1)?.toFloatOrNull()
                val scale = scaleOf(wv)
                if (x != null && y != null) {
                    press(wv, x * scale, y * scale, done)
                } else {
                    boxFromText(wv, scale) { spot ->
                        if (spot == null) done(false) else press(wv, spot.first, spot.second, done)
                    }
                }
            } }
        } catch (e: Throwable) {
            done(false)
        }
    }

    @Suppress("DEPRECATION")
    private fun scaleOf(wv: WebView): Float = wv.scale.takeIf { it > 0f } ?: wv.resources.displayMetrics.density

    private fun press(wv: WebView, px: Float, py: Float, done: (Boolean) -> Unit) {
        if (px < 0f || py < 0f || px > wv.width || py > wv.height || !wv.isAttachedToWindow) {
            done(false)
            return
        }
        Log.d(TAG, "pressing the check box at ($px, $py)")
        val t = SystemClock.uptimeMillis()
        send(wv, MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, px, py, 0))
        main.postDelayed({
            guarded {
                send(wv, MotionEvent.obtain(t, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, px, py, 0))
                done(true)
            }
        }, 70L)
    }

    private fun send(wv: WebView, ev: MotionEvent) {
        tapping = true
        try {
            ev.source = InputDevice.SOURCE_TOUCHSCREEN
            wv.dispatchTouchEvent(ev)
        } catch (_: Throwable) {
        } finally {
            tapping = false
            ev.recycle()
        }
    }

    /** Searches the page for the phrase; the find highlight shows where the box's label is. */
    private fun boxFromText(wv: WebView, scale: Float, found: (Pair<Float, Float>?) -> Unit) {
        if (finding) {
            found(null)
            return
        }
        finding = true
        var settled = false
        fun finish(spot: Pair<Float, Float>?) {
            if (settled) return
            settled = true
            finding = false
            try { wv.setFindListener(null) } catch (_: Throwable) {}
            try { wv.clearMatches() } catch (_: Throwable) {}
            found(spot)
        }
        try {
            wv.setFindListener { _, matches, isDone ->
                if (!isDone || settled) return@setFindListener
                if (matches <= 0) finish(null)
                else main.postDelayed({ guarded({ finish(null) }) { if (!settled) finish(locateHighlight(wv, scale)) } }, 150L)
            }
            wv.findAllAsync(PHRASE)
        } catch (_: Throwable) {
            finish(null)
        }
        main.postDelayed({ guarded { finish(null) } }, 2_500L)
    }

    /** Draws the page and finds the orange find-highlight; the box sits just left of that text. */
    private fun locateHighlight(wv: WebView, scale: Float): Pair<Float, Float>? {
        val w = wv.width
        val h = wv.height
        if (w <= 0 || h <= 0 || scale <= 0f) return null
        val bw = w / 2
        val bh = h / 2
        val bmp = try { Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888) } catch (_: Throwable) { return null }
        try {
            val canvas = Canvas(bmp)
            canvas.scale(0.5f, 0.5f)
            wv.draw(canvas)
            val px = IntArray(bw * bh)
            bmp.getPixels(px, 0, bw, 0, 0, bw, bh)
            var minX = bw
            var maxX = -1
            var minY = bh
            var maxY = -1
            var count = 0
            for (i in px.indices) {
                val p = px[i]
                val r = (p shr 16) and 255
                val g = (p shr 8) and 255
                val b = p and 255
                if (r >= 245 && g in 138..162 && b in 35..65) {
                    val x = i % bw
                    val y = i / bw
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    count++
                }
            }
            if (count < 40) return null
            val wCss = (maxX - minX + 1) * 2 / scale
            val hCss = (maxY - minY + 1) * 2 / scale
            if (wCss !in 70f..220f || hCss !in 8f..34f) return null
            val textLeft = minX * 2f
            val centerY = (minY + maxY + 1) * 2f
            return (textLeft - 19.5f * scale) to centerY
        } catch (e: Throwable) {
            Log.d(TAG, "screen read failed: ${e.message}")
            return null
        } finally {
            bmp.recycle()
        }
    }

    // ------------------------------------------------------------------ visible solver window

    class AutoTap internal constructor(private val wv: WebView, private val done: () -> Boolean) {
        @Volatile private var stopped = false
        @Volatile private var userActed = false
        private var tries = 0

        @SuppressLint("ClickableViewAccessibility")
        internal fun start() {
            wv.setOnTouchListener { _, ev ->
                if (!tapping && ev.actionMasked == MotionEvent.ACTION_DOWN) userActed = true
                false
            }
            main.postDelayed({ guarded { tick() } }, 2_500L)
        }

        private fun tick() {
            if (stopped || userActed || tries >= 25 || !wv.isAttachedToWindow) {
                stop()
                return
            }
            if (runCatching { done() }.getOrDefault(true)) {
                stop()
                return
            }
            tries++
            tapOnce(wv) { pressed ->
                // After a press Cloudflare verifies for a few seconds; only press again if it stays.
                if (!stopped) main.postDelayed({ guarded { tick() } }, if (pressed) 6_000L else 1_800L)
            }
        }

        fun stop() {
            stopped = true
            // drop the map's strong reference so the solver WebView can be collected
            active.remove(wv)
        }

        internal fun userTookOver() {
            userActed = true
        }
    }

    private val active = WeakHashMap<WebView, AutoTap>()

    /** Starts ticking the box in a visible solver [wv] until [done] is true or the user touches it. Main thread. */
    fun autoTap(wv: WebView, done: () -> Boolean): AutoTap =
        AutoTap(wv, done).also {
            guarded {
                active[wv] = it
                it.start()
            }
        }

    fun isTv(ctx: Context): Boolean = try {
        val ui = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        ui?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION ||
            ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            !ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN) // boxes that do not call themselves a TV
    } catch (_: Throwable) {
        false
    }

    /** The view to put in the solver window: the WebView itself, or on a TV a WebView with a D-pad pointer. */
    fun solverView(act: Activity, wv: WebView): View = try {
        if (isTv(act)) PointerFrame(act, wv) else wv
    } catch (_: Throwable) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv
    }

    @SuppressLint("ViewConstructor")
    private class PointerFrame(ctx: Context, private val wv: WebView) : FrameLayout(ctx) {
        private val density = ctx.resources.displayMetrics.density
        private val size = (22 * density).toInt()
        private var cx = -1f
        private var cy = -1f
        private val cursor = object : View(ctx) {
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(230, 81, 0)
                style = Paint.Style.STROKE
                strokeWidth = 3 * density
            }

            override fun onDraw(canvas: Canvas) {
                val r = width / 2f
                canvas.drawCircle(r, r, r * 0.55f, fill)
                canvas.drawCircle(r, r, r * 0.8f, ring)
            }
        }

        init {
            addView(wv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            addView(cursor, LayoutParams(size, size))
            addView(TextView(ctx).apply {
                text = "Arrows move the pointer · OK clicks"
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.argb(170, 0, 0, 0))
                textSize = 12f
                val p = (6 * density).toInt()
                setPadding(p, p, p, p)
            }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = FOCUS_BLOCK_DESCENDANTS
            post { requestFocus() }
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            if (cx < 0f && width > 0) {
                cx = width * 0.3f
                cy = height * 0.45f
                place()
            }
        }

        private fun place() {
            cursor.translationX = cx - size / 2f
            cursor.translationY = cy - size / 2f
        }

        private fun move(dx: Float, dy: Float) {
            cx = (cx + dx).coerceIn(0f, width.toFloat())
            cy = (cy + dy).coerceIn(0f, height.toFloat())
            place()
        }

        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            val step = (if (event.repeatCount > 4) 46 else 16) * density
            val click = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER || event.keyCode == KeyEvent.KEYCODE_BUTTON_A
            val arrow = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -step to 0f
                KeyEvent.KEYCODE_DPAD_RIGHT -> step to 0f
                KeyEvent.KEYCODE_DPAD_UP -> if (cy <= 0f) null else 0f to -step
                KeyEvent.KEYCODE_DPAD_DOWN -> 0f to step
                else -> null
            }
            if (arrow == null && !click) return super.dispatchKeyEvent(event)
            if (event.action == KeyEvent.ACTION_DOWN) {
                active[wv]?.userTookOver()
                if (arrow != null) move(arrow.first, arrow.second)
                else press(wv, cx, cy) { }
            }
            return true
        }
    }

    // ------------------------------------------------------------------ hidden browser, solved silently

    private class Silent(val holder: FrameLayout) {
        var lastNudge = 0L
        var lastTap = 0L
        var tries = 0
        var busy = false
    }

    private val silent = WeakHashMap<WebView, Silent>()

    /** Lets touches fall through to the app underneath; only our own presses reach the WebView. */
    private class PassThrough(ctx: Context) : FrameLayout(ctx) {
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean = false
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = false
    }

    /**
     * Call repeatedly (from any thread) while a hidden browser waits on a page. When the page is a
     * Cloudflare challenge it is put invisibly on the current screen and the box is ticked; it is
     * taken off again a few seconds after the calls stop.
     */
    fun nudge(wv: WebView?) {
        if (wv == null) return
        main.post {
            try {
                wv.evaluateJavascript(CHALLENGE_JS) { r -> guarded { if (r == "true") nudgeMain(wv) } }
            } catch (_: Throwable) {
            }
        }
    }

    private fun nudgeMain(wv: WebView) {
        val now = SystemClock.uptimeMillis()
        var s = silent[wv]
        if (s == null) {
            if (wv.parent != null) return // already on screen (e.g. inside the solver window)
            val act = try { com.lagradost.cloudstream3.CommonActivity.activity } catch (_: Throwable) { null } ?: return
            if (act.isFinishing) return
            val decor = act.window?.decorView as? ViewGroup ?: return
            val holder = PassThrough(act).apply {
                alpha = 0.01f
                isFocusable = false
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            try {
                holder.addView(wv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                decor.addView(holder, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            } catch (e: Throwable) {
                try { holder.removeView(wv) } catch (_: Throwable) {}
                return
            }
            Log.d(TAG, "hidden browser is on a challenge: solving it on screen, invisibly")
            s = Silent(holder).also { it.lastTap = now - 2_000L }
            silent[wv] = s
            scheduleRelease(wv)
        }
        s.lastNudge = now
        if (!s.busy && s.tries < 10 && now - s.lastTap > 4_500L && wv.isAttachedToWindow && wv.width > 0) {
            s.busy = true
            s.tries++
            tapOnce(wv) { pressed ->
                s.busy = false
                s.lastTap = SystemClock.uptimeMillis() - if (pressed) 0L else 2_500L
            }
        }
    }

    private fun scheduleRelease(wv: WebView) {
        main.postDelayed(object : Runnable {
            override fun run() {
                val s = silent[wv] ?: return
                if (SystemClock.uptimeMillis() - s.lastNudge > 3_000L) release(wv) else main.postDelayed(this, 1_000L)
            }
        }, 1_000L)
    }

    /** Takes [wv] off the screen. Must run before a hidden browser is destroyed. Main thread. */
    fun release(wv: WebView) {
        val s = silent.remove(wv) ?: return
        try { (s.holder.parent as? ViewGroup)?.removeView(s.holder) } catch (_: Throwable) {}
        try { s.holder.removeView(wv) } catch (_: Throwable) {}
        try {
            // keep a real size: some challenges and pages don't run in a 0x0 view
            val dm = wv.resources.displayMetrics
            wv.layout(0, 0, dm.widthPixels.coerceAtLeast(360), dm.heightPixels.coerceAtLeast(640))
        } catch (_: Throwable) {
        }
        Log.d(TAG, "hidden browser taken off the screen again")
    }
}
