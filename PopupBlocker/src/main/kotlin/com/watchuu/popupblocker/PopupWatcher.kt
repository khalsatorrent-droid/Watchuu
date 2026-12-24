package com.watchuu.popupblocker

import android.annotation.SuppressLint
import android.app.Dialog
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.webkit.WebView
import android.widget.EditText
import android.widget.TextView
import org.json.JSONTokener
import java.lang.reflect.Field

/**
 * Watches every window the app opens and dismisses dialogs whose text contains a blocked keyword.
 *
 * Android keeps the app's windows in WindowManagerGlobal.mViews. Replacing that list with one that
 * reports additions tells us about a dialog while it is still being shown, so it can be dismissed
 * before its first frame is drawn.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
object PopupWatcher {
    private const val TAG = "PopupBlocker"
    private const val MAX_TEXT = 20_000
    private const val WEB_CHECKS = 30
    private const val WEB_CHECK_DELAY_MS = 200L

    private val main = Handler(Looper.getMainLooper())

    private var windowManager: Any? = null
    private var viewsField: Field? = null
    private var watched: WatchedViews? = null

    /** Null while the watcher is running, otherwise why it could not start. */
    @Volatile
    var startError: String? = "Not started"
        private set

    private class WatchedViews(views: Collection<View>) : ArrayList<View>(views) {
        @Volatile
        var active = true

        override fun add(element: View): Boolean {
            val added = super.add(element)
            if (active) onWindowAdded(element)
            return added
        }
    }

    // ------------------------------------------------------------ start / stop

    fun start() = onMain {
        if (watched != null) return@onMain
        try {
            val cls = Class.forName("android.view.WindowManagerGlobal")
            val manager = cls.getMethod("getInstance").invoke(null)!!
            val field = cls.getDeclaredField("mViews").apply { isAccessible = true }
            val existing = synchronized(lockOf(manager)) {
                val views = viewsIn(field, manager)
                val replacement = WatchedViews(views)
                field.set(manager, replacement)
                windowManager = manager
                viewsField = field
                watched = replacement
                views.toList()
            }
            startError = null
            // A popup may already be open if another extension loaded first.
            existing.forEach { onWindowAdded(it) }
        } catch (e: Throwable) {
            startError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(TAG, "Could not watch windows", e)
        }
    }

    fun stop() = onMain {
        val ours = watched ?: return@onMain
        ours.active = false
        watched = null
        startError = "Stopped"
        try {
            val manager = windowManager ?: return@onMain
            val field = viewsField ?: return@onMain
            synchronized(lockOf(manager)) {
                if (field.get(manager) === ours) field.set(manager, ArrayList<View>(ours))
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Could not restore the window list", e)
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun lockOf(manager: Any): Any = try {
        manager.javaClass.getDeclaredField("mLock").apply { isAccessible = true }.get(manager) ?: manager
    } catch (_: Throwable) {
        manager
    }

    @Suppress("UNCHECKED_CAST")
    private fun viewsIn(field: Field, manager: Any): ArrayList<View> = field.get(manager) as ArrayList<View>

    // ------------------------------------------------------------- inspection

    private fun onWindowAdded(root: View) {
        try {
            // The dialog is still inside show(). Running at the front of the queue lets show()
            // finish first, but still comes ahead of the first frame.
            val looper = Looper.myLooper() ?: return
            Handler(looper).postAtFrontOfQueue { guard { inspectNewWindow(root) } }
        } catch (e: Throwable) {
            Log.e(TAG, "Could not check a new window", e)
        }
    }

    private inline fun guard(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            Log.e(TAG, "Popup check failed", e)
        }
    }

    private fun inspectNewWindow(root: View) {
        val dialog = dialogOf(root) ?: return // an activity, toast or menu
        if (isProtected(root)) return
        if (closeIfBlocked(dialog, root, textOf(root))) return
        PopupBlockerSettings.record(textOf(root), closed = false)
        watchForLateText(dialog, root)
        watchWebViews(dialog, root, WEB_CHECKS)
    }

    /** Some popups open empty and fill in their text once it has downloaded. */
    private fun watchForLateText(dialog: Dialog, root: View) {
        root.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
            private var closed = false

            override fun onGlobalLayout() {
                if (closed || watched == null) return
                guard { closed = closeIfBlocked(dialog, root, textOf(root)) }
            }
        })
    }

    /** Text inside a web page is not in the view tree, so ask the page for it while it loads. */
    private fun watchWebViews(dialog: Dialog, root: View, checksLeft: Int) {
        if (checksLeft <= 0 || watched == null || !dialog.isShowing) return
        if (!PopupBlockerSettings.activeRules().isEmpty) {
            webViewsIn(root).filter { it.settings.javaScriptEnabled }.forEach { web ->
                web.evaluateJavascript("(document.body ? document.body.innerText : '')") { json ->
                    guard {
                        val text = JSONTokener(json ?: "\"\"").nextValue() as? String
                        if (!text.isNullOrBlank()) closeIfBlocked(dialog, root, text)
                    }
                }
            }
        }
        root.postDelayed({ guard { watchWebViews(dialog, root, checksLeft - 1) } }, WEB_CHECK_DELAY_MS)
    }

    private fun closeIfBlocked(dialog: Dialog, root: View, text: String): Boolean {
        val rules = PopupBlockerSettings.activeRules()
        val keyword = KeywordMatcher.firstMatch(text, rules) ?: return false
        if (!dialog.isShowing) return true
        root.alpha = 0f
        dialog.dismiss()
        PopupBlockerSettings.record(text, closed = true)
        Log.i(TAG, "Closed a popup containing \"$keyword\"")
        return true
    }

    // ---------------------------------------------------------------- helpers

    /** Never close our own settings, or CloudStream's page for an extension (needed to reach them). */
    private fun isProtected(root: View): Boolean {
        if (root.findViewWithTag<View>(PopupBlockerSettings.OWN_DIALOG_TAG) != null) return true
        val ctx = root.context
        val id = ctx.resources.getIdentifier("plugin_votes", "id", ctx.applicationContext.packageName)
        return id != 0 && root.findViewById<View>(id) != null
    }

    private fun textOf(root: View): String {
        val out = StringBuilder()
        fun visit(v: View) {
            if (out.length > MAX_TEXT) return
            if (v is EditText) return // what the user types is not popup text
            if (v is TextView) out.append(v.text).append('\n')
            v.contentDescription?.let { out.append(it).append('\n') }
            if (v is ViewGroup) for (i in 0 until v.childCount) v.getChildAt(i)?.let { visit(it) }
        }
        visit(root)
        return out.toString()
    }

    private fun webViewsIn(v: View): List<WebView> = when (v) {
        is WebView -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { i -> v.getChildAt(i)?.let { webViewsIn(it) }.orEmpty() }
        else -> emptyList()
    }

    /** The Dialog that owns a window's root view, or null when the window is not a dialog. */
    private fun dialogOf(root: View): Dialog? {
        val window = fieldValue(root, Window::class.java) as? Window ?: return null
        var callback: Any? = window.callback
        // AppCompat and others wrap the callback, sometimes more than once.
        repeat(8) {
            when (val c = callback) {
                null -> return null
                is Dialog -> return c
                is android.app.Activity -> return null
                else -> callback = fieldValue(c, Window.Callback::class.java)
            }
        }
        return null
    }

    /** First non-null field of the given type, looking through superclasses. */
    private fun fieldValue(target: Any, type: Class<*>): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java && cls != View::class.java) {
            for (f in cls.declaredFields) {
                if (!type.isAssignableFrom(f.type)) continue
                try {
                    f.isAccessible = true
                    f.get(target)?.takeIf { it !== target }?.let { return it }
                } catch (_: Throwable) {
                }
            }
            cls = cls.superclass
        }
        return null
    }
}
