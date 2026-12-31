package com.repl.bubbledrawer.xposed

import android.content.SharedPreferences
import android.graphics.Rect
import android.view.SurfaceControl
import com.repl.bubbledrawer.contactbar.FreeformTask
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/** Only freeform captions. The replacement is drawn outside the task's crop. */
internal object DetachedHandle {
    @Volatile private var ready = false
    private data class Hit(val task: Int, val rect: Rect)
    @Volatile private var hit: Hit? = null

    fun setHit(task: Int, rect: Rect?) {
        hit = if (rect == null || task < 0) null else Hit(task, rect)
    }

    fun enabled(prefs: SharedPreferences) = ready &&
        prefs.getBoolean(RemotePrefs.KEY_FLYME_FREEFORM_ENABLED, false) &&
        prefs.getBoolean(RemotePrefs.KEY_FLYME_FREEFORM_DETACHED_HANDLE, false)

    fun install(module: XposedModule, prefs: SharedPreferences, loader: ClassLoader) {
        val pkg = "com.android.wm.shell.multitasking.miuimultiwinswitch.miuiwindowdecor.decoration."
        val decor = loader.loadClass(pkg + "MiuiDecorationBottom")
        val base = loader.loadClass(pkg + "MiuiDecorationBase")
        val result = loader.loadClass(pkg + "MiuiDecorationBase\$RelayoutResult")
        val mode = base.getDeclaredField("mWindowingMode").apply { isAccessible = true }
        val surface = base.getDeclaredField("mCaptionContainerSurface").apply { isAccessible = true }
        val container = decor.getDeclaredMethod("updateCaptionContainerSurface", result, SurfaceControl.Transaction::class.java)
        val excluded = decor.getDeclaredMethod("inBottomCaptionInsetsBlackList")
        fun active(owner: Any?) = owner != null && mode.getInt(owner) == 5 && enabled(prefs)
        fun hook(method: java.lang.reflect.Method) = module.hook(method)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId("bubbledrawer.detached." + method.name)

        // Focus, sampling and immersive changes can repaint the handle after relayout.
        hook(decor.getDeclaredMethod("getTargetAlpha")).intercept { chain ->
            if (active(chain.thisObject)) 0 else chain.proceed()
        }

        val hidden = java.util.Collections.synchronizedMap(java.util.WeakHashMap<SurfaceControl, Boolean>())
        hook(container).intercept { chain ->
            val original = chain.proceed()
            val sc = surface.get(chain.thisObject) as? SurfaceControl
            if (sc != null && sc.isValid) {
                val tx = chain.args[1] as SurfaceControl.Transaction
                if (active(chain.thisObject)) {
                    // Shell restores the full surface crop on each normal relayout.
                    // Keep the central glyph clipped even if a running fade overwrites alpha.
                    tx.setCrop(sc, Rect(0, 0, 1, 1)).setAlpha(sc, 0f)
                    hidden[sc] = true
                } else if (hidden.remove(sc) == true) tx.setAlpha(sc, 1f)
            }
            original
        }
        hook(excluded).intercept { chain ->
            if (active(chain.thisObject)) true else chain.proceed()
        }
        val task = loader.loadClass("com.android.wm.shell.multitasking.common.taskmanager.MiuiFreeformModeTaskInfo")
        val int = Int::class.javaPrimitiveType
        hook(task.getDeclaredMethod("isWithinBottomCaptionRegion", Rect::class.java, int, int, int))
            .intercept { chain ->
                val original = chain.proceed()
                val here = hit
                if (here != null && original == false && here.rect.contains(chain.args[1] as Int, chain.args[2] as Int)
                    && here.task == FreeformTask.taskId(chain.thisObject) && enabled(prefs)) true else original
            }
        ready = true
    }
}
