package com.repl.bubbledrawer.contactbar

import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceControl
import com.repl.bubbledrawer.xposed.DetachedHandle
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule

/** Join the ROM's own frame transaction. Only Shell may commit that transaction. */
internal object HandleFrameSync {
    private data class Binding(val task: Int, val surface: SurfaceControl, val layout: HandlePlacement.Layout)
    @Volatile private var binding: Binding? = null
    private var lastFrame = -1L
    private var frames = 0
    private var needsRestore = false
    private var maxInterval = 0L
    @Volatile private var installed = false

    @Synchronized fun clear(surface: SurfaceControl?) {
        if (binding?.surface !== surface) return
        binding = null
        lastFrame = -1L
        frames = 0
        needsRestore = false
        maxInterval = 0L
    }

    // If the animation executor is absent or stops sending frames, the main thread resumes positioning the handle.
    enum class Owner { ROM, FALLBACK, RESTORE }

    @Synchronized fun bind(task: Int, surface: SurfaceControl, layout: HandlePlacement.Layout): Owner {
        if (!installed || task < 0) return Owner.FALLBACK
        val old = binding
        if (old?.surface !== surface || old.task != task) {
            lastFrame = -1L
            frames = 0
            needsRestore = false
            maxInterval = 0L
        }
        if (old?.surface !== surface || old.task != task || old.layout != layout)
            binding = Binding(task, surface, layout)
        if (HandlePlacement.ownsFrame(lastFrame, SystemClock.uptimeMillis())) return Owner.ROM
        if (!needsRestore) return Owner.FALLBACK
        // Even a short burst can move the surface and finish between idle samples.
        needsRestore = false
        return Owner.RESTORE
    }

    private fun write(b: Binding, tx: SurfaceControl.Transaction, center: Float, top: Float, height: Float, width: Float) {
        val frame = b.layout.frame(center, top, height, width) ?: return
        synchronized(this) {
            if (binding !== b || !b.surface.isValid) return
            tx.setScale(b.surface, frame.scaleX, 1f).setPosition(b.surface, frame.x, frame.y)
            val r = frame.hit
            DetachedHandle.setHit(b.task, Rect(r.left, r.top, r.right, r.bottom))
            val now = SystemClock.uptimeMillis()
            if (HandlePlacement.ownsFrame(lastFrame, now)) maxInterval = maxOf(maxInterval, now - lastFrame)
            lastFrame = now
            needsRestore = true
            if (++frames == 1 || frames == 30 || frames % 180 == 0)
                Log.i("MeiWindow", "MEI_FRAME_SYNC task=${b.task} frames=$frames maxGapMs=$maxInterval")
        }
    }

    fun install(module: XposedModule, loader: ClassLoader) {
        val cls = loader.loadClass("com.android.wm.shell.multitasking.common.animation.MultiTaskingFolmeAnimExecutor\$1")
        val control = cls.getDeclaredField("val\$folmeControl").apply { isAccessible = true }
        val transaction = cls.getDeclaredField("val\$transaction").apply { isAccessible = true }
        val taskId = control.type.getMethod("getTaskId")
        val center = control.type.getMethod("getFolmeCenterX")
        val top = control.type.getMethod("getActualTopY")
        val width = control.type.getMethod("getFolmeWidth")
        val height = control.type.getMethod("getFolmeHeight")
        val update = cls.getDeclaredMethod("onUpdate", Any::class.java, Collection::class.java)
        module.hook(update)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .setId("bubbledrawer.detached.frame")
            .intercept { chain ->
                val b = binding
                if (b != null) runCatching {
                    val c = control.get(chain.thisObject)
                    if (taskId.invoke(c) == b.task) {
                        write(b, transaction.get(chain.thisObject) as SurfaceControl.Transaction,
                            center.invoke(c) as Float, top.invoke(c) as Float, height.invoke(c) as Float,
                            width.invoke(c) as Float)
                    }
                }.onFailure {
                    installed = false
                    clear(b.surface)
                    Log.w("MeiWindow", "MEI_FRAME_SYNC_FALLBACK", it)
                }
                chain.proceed()
            }
        installed = true
        Log.i("MeiWindow", "MEI_FRAME_SYNC_READY")
    }
}
