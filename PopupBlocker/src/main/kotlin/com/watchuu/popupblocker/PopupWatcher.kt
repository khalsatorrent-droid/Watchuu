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
import com.lagradost.cloudstream3.CommonActivity
import org.json.JSONTokener
import java.lang.reflect.Field

/**
 * Watches every window the app opens and dismisses extensions' dialogs whose text contains a blocked word.
 *
 * Left alone whatever the words are: Cloudflare and other human checks, windows showing a live
 * website, CloudStream's own windows, and settings the user opened.
 *
 * Android keeps the app's windows in WindowManagerGlobal.mViews. Replacing that list with one that
 * reports additions tells us about a dialog while it is still being shown, so it can be dismissed
 * before its first frame is drawn.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
object PopupWatcher {
    private const val TAG = "PopupBlocker"
    private const val OWN_PACKAGE = "com.watchuu.popupblocker."
    private const val MAX_TEXT = 20_000
    /** An open popup is read again every 200 ms for 6 seconds, then every second for half a minute. */
    private const val CHECKS = 60
    private const val FAST_CHECKS = 30
    private const val FAST_MS = 200L
    private const val SLOW_MS = 1_000L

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

    /** A dialog being watched, and the extension classes that opened it. */
    private class Popup(val dialog: Dialog, val root: View, val openers: List<String>) {
        val opener: String get() = openers.firstOrNull().orEmpty()
        var closed = false
        var entry: PopupLog.Entry? = null
    }

    private fun onWindowAdded(root: View) {
        try {
            // Still inside show(), so the call stack tells who is opening the window. Running at the
            // front of the queue lets show() finish first, but still comes ahead of the first frame.
            // Everything before WindowManagerGlobal is this watcher itself. A window that was already
            // open when the watcher started has no such frame: nothing is known about its opener.
            val frames = Throwable().stackTrace.map { it.className }
            val shown = frames.lastIndexOf("android.view.WindowManagerGlobal")
            val stack = if (shown < 0) emptyList() else frames.drop(shown + 1).distinct()
            val looper = Looper.myLooper() ?: return
            Handler(looper).postAtFrontOfQueue { guard { inspectNewWindow(root, stack) } }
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

    private fun inspectNewWindow(root: View, stack: List<String>) {
        val dialog = dialogOf(root) ?: return // an activity, toast or menu
        val fragment = fragmentClass(root)
        val named = listOfNotNull(fragment, dialog.javaClass.name)
        val openers = (named + stack).filter { !isAppCode(it) }
        if (openers.any { it.startsWith(OWN_PACKAGE) }) return
        // Opened by CloudStream itself, and not merely while its code was running an extension's.
        if (openers.isEmpty() && (fragment != null || stack.any { it.startsWith("com.lagradost.") })) return
        // An extension's settings, opened with the gear on the Extensions screen.
        if (stack.any { it.startsWith("com.lagradost.cloudstream3.ui.settings.") }) return

        val popup = Popup(dialog, root, openers)
        if (check(popup, textOf(root))) return
        popup.entry = PopupLog.add(textOf(root), popup.opener, if (isSolver(popup, "")) PopupLog.State.PROTECTED else PopupLog.State.SHOWN)
        watchForLateText(popup)
        checkAgain(popup, CHECKS)
    }

    /** Some popups open empty and fill in their text once it has downloaded. */
    private fun watchForLateText(popup: Popup) {
        popup.root.viewTreeObserver.addOnGlobalLayoutListener(ViewTreeObserver.OnGlobalLayoutListener {
            if (!popup.closed && watched != null) guard { check(popup, textOf(popup.root)) }
        })
    }

    /**
     * New text of the same size causes no layout, and text inside a web page is not in the view tree
     * (the page has to be asked for it), so an open popup is also read again on a timer.
     */
    private fun checkAgain(popup: Popup, checksLeft: Int) {
        if (checksLeft <= 0 || watched == null || popup.closed || !popup.dialog.isShowing) return
        if (check(popup, textOf(popup.root))) return
        if (!PopupBlockerSettings.activeRules().isEmpty) {
            webViewsIn(popup.root).filter { it.settings.javaScriptEnabled && !isLiveSite(it) }.forEach { web ->
                web.evaluateJavascript("(document.body ? document.body.innerText : '')") { json ->
                    guard {
                        val text = JSONTokener(json ?: "\"\"").nextValue() as? String
                        // the page may have become a real website in the meantime
                        if (!text.isNullOrBlank() && !isLiveSite(web)) check(popup, text)
                    }
                }
            }
        }
        popup.root.postDelayed({ guard { checkAgain(popup, checksLeft - 1) } }, if (checksLeft > CHECKS - FAST_CHECKS) FAST_MS else SLOW_MS)
    }

    /** Closes the popup if a blocked word is in [text] and nothing protects it. */
    private fun check(popup: Popup, text: String): Boolean {
        if (popup.closed) return true
        val word = KeywordMatcher.blockedBy(text, PopupBlockerSettings.activeRules())
        popup.entry?.let { PopupLog.improve(it, text) }
        if (word == null) return false
        if (isSolver(popup, text)) {
            popup.entry?.state = PopupLog.State.PROTECTED
            return false
        }
        if (!popup.dialog.isShowing) return true
        popup.root.alpha = 0f
        popup.dialog.dismiss()
        popup.closed = true
        popup.entry?.let { PopupLog.remove(it) }
        PopupLog.add(text, popup.opener, PopupLog.State.CLOSED, word)
        Log.i(TAG, "Closed a popup of ${popup.opener} containing \"$word\"")
        return true
    }

    /** Human checks (Cloudflare and the like) must stay open, and so must any window with a live website in it. */
    private fun isSolver(popup: Popup, text: String): Boolean =
        popup.openers.any { Prebuilt.isSolverCode(it) } ||
            KeywordMatcher.find(text, Prebuilt.SOLVER_TEXT) != null ||
            KeywordMatcher.find(textOf(popup.root), Prebuilt.SOLVER_TEXT) != null ||
            webViewsIn(popup.root).any { isLiveSite(it) }

    /** True for a page from the internet; false for one the extension wrote itself. */
    private fun isLiveSite(web: WebView): Boolean {
        val url = web.url ?: return false
        if (!url.startsWith("http://") && !url.startsWith("https://")) return false
        val host = android.net.Uri.parse(url).host.orEmpty()
        return host.contains('.') && !host.endsWith(".local") && !host.endsWith(".invalid")
    }

    // ---------------------------------------------------------------- helpers

    private val appLoader: ClassLoader? = CommonActivity::class.java.classLoader

    /** True for classes of Android or CloudStream; an extension's classes are unknown to the app's loader. */
    private fun isAppCode(className: String): Boolean = className.startsWith("\$Proxy") || try {
        Class.forName(className, false, appLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: Throwable) {
        true
    }

    /** The class of the DialogFragment behind a window. Android shows those later, so the stack doesn't have it. */
    private fun fragmentClass(root: View): String? {
        val ctx = root.context
        val id = ctx.resources.getIdentifier("fragment_container_view_tag", "id", ctx.applicationContext.packageName)
        if (id == 0) return null
        fun find(v: View): Any? = v.getTag(id)
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { i -> g.getChildAt(i)?.let(::find) } }
        return find(root)?.javaClass?.name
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
