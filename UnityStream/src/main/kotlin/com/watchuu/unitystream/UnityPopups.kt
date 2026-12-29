package com.watchuu.unitystream

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import com.lagradost.cloudstream3.CommonActivity
import java.lang.reflect.Field

/**
 * Keeps windows opened by extensions away from the video.
 *
 * Playing something from Unity Stream runs many other extensions, and any of them may open a window
 * (donation requests, "are you human" checks, ...) on top of the player. While the player is open
 * those are closed before they are drawn. The player's own menus are opened by the app's code, not
 * by an extension's, and are left alone.
 *
 * Playback started from Unity Stream is covered from the moment the player opens. For any other
 * extension the cover starts with the video itself, so a check it needs in order to find the video
 * can still be answered.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "DiscouragedApi")
object UnityPopups {
    private const val TAG = "UnityPopups"
    private const val PLAYER = "com.lagradost.cloudstream3.ui.player.GeneratorPlayer"
    private const val POLL_MS = 2_000L
    private const val OPEN_WAIT_MS = 20_000L

    private enum class Player { CLOSED, LOADING, STARTED }

    private val main = Handler(Looper.getMainLooper())
    private val appLoader: ClassLoader? = CommonActivity::class.java.classLoader

    private var manager: Any? = null
    private var viewsField: Field? = null
    private var hook: Hook? = null

    // ------------------------------------------------------------ window list

    /** Stands in for the system's list of this app's windows and reports additions. */
    private class Hook(val previous: ArrayList<View>) : ArrayList<View>(previous) {
        override fun add(element: View): Boolean {
            val added = super.add(element)
            // Popup Blocker watches the same way; keep it informed when it was here first.
            if (previous.javaClass != ArrayList::class.java) {
                runCatching {
                    previous.add(element)
                    previous.remove(element)
                }
            }
            if (hook === this) runCatching { onWindow(element) }.onFailure { Log.w(TAG, "check failed", it) }
            return added
        }
    }

    /** Safe to call again: takes its place back if another extension replaced the list meanwhile. */
    fun start() = onMain {
        try {
            val m = manager ?: Class.forName("android.view.WindowManagerGlobal").getMethod("getInstance").invoke(null)!!
            val f = viewsField ?: m.javaClass.getDeclaredField("mViews").apply { isAccessible = true }
            manager = m
            viewsField = f
            synchronized(lockOf(m)) {
                @Suppress("UNCHECKED_CAST")
                val current = f.get(m) as ArrayList<View>
                if (current !== hook) {
                    val mine = Hook(current)
                    f.set(m, mine)
                    hook = mine
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "cannot watch windows on this device", e)
        }
    }

    fun stop() = onMain {
        main.removeCallbacks(poll)
        fromUnity = false
        val mine = hook ?: return@onMain
        hook = null
        runCatching {
            val m = manager!!
            val f = viewsField!!
            synchronized(lockOf(m)) {
                if (f.get(m) === mine) {
                    mine.previous.clear()
                    mine.previous.addAll(mine)
                    f.set(m, mine.previous)
                }
            }
        }
    }

    private fun lockOf(m: Any): Any = runCatching {
        m.javaClass.getDeclaredField("mLock").apply { isAccessible = true }.get(m)
    }.getOrNull() ?: m

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    // ------------------------------------------------------- what is being played

    /** True from the moment Unity Stream is asked for links until its player is closed. */
    private var fromUnity = false
    private var playerSeen = false
    private var askedAt = 0L

    private val poll = object : Runnable {
        override fun run() {
            if (!fromUnity) return
            when {
                player() != Player.CLOSED -> playerSeen = true
                playerSeen || System.currentTimeMillis() - askedAt > OPEN_WAIT_MS -> fromUnity = false
            }
            if (fromUnity) main.postDelayed(this, POLL_MS)
        }
    }

    fun onUnityLinks() {
        if (!UnityPrefs.blockPopups) return
        start()
        onMain {
            fromUnity = true
            playerSeen = false
            askedAt = System.currentTimeMillis()
            main.removeCallbacks(poll)
            main.post(poll)
        }
    }

    private fun id(view: View, name: String): Int =
        view.resources.getIdentifier(name, "id", view.context.applicationContext.packageName)

    private fun player(): Player {
        val decor = (CommonActivity.activity as? Activity)?.window?.decorView ?: return Player.CLOSED
        val overlayId = id(decor, "player_loading_overlay")
        val fragmentTag = id(decor, "fragment_container_view_tag")
        if (overlayId == 0 || fragmentTag == 0) return Player.CLOSED
        val overlay = all(decor).firstOrNull { v ->
            // the trailer on a title's page has the same views, so ask which screen they belong to
            v.id == overlayId && v.isAttachedToWindow && generateSequence(v) { it.parent as? View }
                .firstNotNullOfOrNull { it.getTag(fragmentTag) }?.javaClass?.name == PLAYER
        } ?: return Player.CLOSED
        return if (overlay.visibility == View.VISIBLE) Player.LOADING else Player.STARTED
    }

    private fun all(root: View): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) root.getChildAt(i)?.let { yieldAll(all(it)) }
    }

    // ------------------------------------------------------------------ closing

    private var burstAt = 0L
    private var burst = 0

    /** Runs inside show(), so the call stack still tells who is opening the window. */
    private fun onWindow(root: View) {
        if (!UnityPrefs.blockPopups || Looper.myLooper() != Looper.getMainLooper()) return
        val state = player()
        if (state == Player.CLOSED || (state == Player.LOADING && !fromUnity)) return
        val opener = openingExtension(Throwable().stackTrace) ?: fragmentExtension(root) ?: return
        val dialog = dialogOf(root)
        if (dialog == null && !root.javaClass.name.contains("PopupDecorView")) return // toasts and bare windows
        val alpha = root.alpha
        root.alpha = 0f

        // show() has to finish first; the front of the queue still comes before the first frame.
        val close = Runnable {
            try {
                if (dialog != null) dialog.dismiss() else hide(root)
                Log.i(TAG, "closed a window of $opener")
            } catch (e: Throwable) {
                root.alpha = alpha
                Log.w(TAG, "could not close a window of $opener", e)
            }
        }
        val now = System.currentTimeMillis()
        if (now - burstAt > 1_000L) {
            burstAt = now
            burst = 0
        }
        // An extension that reopens its window at once must not keep the app from doing anything else.
        if (++burst <= 5) main.postAtFrontOfQueue(close) else main.postDelayed(close, 100L)
    }

    /** A PopupWindow cannot be reached from its view, so it stays open but unseen and out of the way of touches. */
    private fun hide(root: View) {
        val params = root.layoutParams as? WindowManager.LayoutParams ?: return
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        (root.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).updateViewLayout(root, params)
    }

    /** The first class on the stack that neither Android nor the app knows: it came from an extension. */
    private fun openingExtension(stack: Array<StackTraceElement>): String? {
        val callers = stack.drop(stack.indexOfLast { it.className == "android.view.WindowManagerGlobal" } + 1)
        return callers.map { it.className }.distinct().firstOrNull { name ->
            !name.startsWith("\$Proxy") && !known(name)
        }
    }

    private fun known(className: String): Boolean = try {
        Class.forName(className, false, appLoader)
        true
    } catch (_: ClassNotFoundException) {
        false
    } catch (_: Throwable) {
        true
    }

    /** Dialog fragments are shown later by Android itself, so look at the fragment instead. */
    private fun fragmentExtension(root: View): String? {
        val tag = id(root, "fragment_container_view_tag").takeIf { it != 0 } ?: return null
        val fragment = all(root).firstNotNullOfOrNull { it.getTag(tag) } ?: return null
        return fragment.javaClass.name.takeIf { !known(it) }
    }

    /** The Dialog behind a window's root view. */
    private fun dialogOf(root: View): Dialog? {
        var callback: Any? = (fieldOf(root, Window::class.java) as? Window)?.callback
        repeat(8) {
            when (val c = callback) {
                null, is Activity -> return null
                is Dialog -> return c
                else -> callback = fieldOf(c, Window.Callback::class.java)
            }
        }
        return null
    }

    private fun fieldOf(target: Any, type: Class<*>): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null && cls != Any::class.java && cls != View::class.java) {
            for (f in cls.declaredFields) {
                if (!type.isAssignableFrom(f.type)) continue
                runCatching {
                    f.isAccessible = true
                    f.get(target)
                }.getOrNull()?.takeIf { it !== target }?.let { return it }
            }
            cls = cls.superclass
        }
        return null
    }
}
