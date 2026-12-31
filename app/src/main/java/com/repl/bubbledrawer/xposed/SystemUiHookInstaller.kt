package com.repl.bubbledrawer.xposed

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.MessageQueue
import android.os.Process
import android.util.Log
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Port of the reference hook/SystemUiHookInstaller.kt :11-61: hook
 * `com.android.systemui.application.impl.SystemUIApplicationImpl.onCreate` (falling back
 * to AOSP `SystemUIApplication`); after the real onCreate proceeds, `chain.thisObject`
 * IS the SystemUI Application (a Context) — start the corner monitor and defer
 * non-boot-critical hooks off the startup critical path.
 */
class SystemUiHookInstaller(
    private val module: XposedModule,
    private val prefs: SharedPreferences,
) {
    private val bound = AtomicBoolean(false)
    private val deferredStarted = AtomicBoolean(false)
    @Volatile
    private var disposed = false

    private var inputMonitor: CornerInputMonitor? = null
    private var appClassLoader: ClassLoader? = null
    private var flymeController: com.repl.bubbledrawer.launch.FlymeFreeformController? = null
    private var contactBar: com.repl.bubbledrawer.contactbar.ContactBarController? = null
    private var lightOpenSystemUi: LightOpenSystemUi? = null
    private var initThread: HandlerThread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleHandler: MessageQueue.IdleHandler? = null
    private var deferredFallbackTask: Runnable? = null

    /**
     * captured when the Application first runs — needed to rebuild after a hot reload.
     * `@Volatile`：写在 `SystemUIApplicationImpl.onCreate` 的钩子里，
     * 读发生在轻量打开的钩子线程上，不能靠"碰巧可见"。
     */
    @Volatile
    private var appContext: Context? = null

    fun install(classLoader: ClassLoader) {
        // Keep the resolved classloader for deferred hooks below.
        appClassLoader = classLoader
        // Only install boot-critical capture hooks synchronously at package-ready time;
        // the remaining freeform/lightopen/back-guard hooks run after Application.onCreate.
        runCatching {
            com.repl.bubbledrawer.launch.FlymeFreeformController.installBootCriticalHooks(module, classLoader)
        }.onFailure {
            module.log(Log.WARN, TAG, "FLYME_FREEFORM_HOOKS_INSTALL_FAILED", it)
        }
        // 小窗底部联系人条的数据源: the process-wide NotifPipeline (contactbar/RecentConversations).
        runCatching {
            com.repl.bubbledrawer.contactbar.RecentConversations.installHooks(
                module,
                classLoader,
                tryAcquireNow = false,
            )
        }.onFailure {
            module.log(Log.WARN, TAG, "CONTACT_BAR_HOOKS_INSTALL_FAILED", it)
        }
        // HyperOS 17.03 declares com.android.systemui.application.impl.SystemUIApplicationImpl;
        // try it first to avoid unnecessary ClassNotFoundException + WARN stack traces.
        var installed = false
        val failures = StringBuilder()
        for ((index, candidate) in APPLICATION_CLASS_CANDIDATES.withIndex()) {
            try {
                val applicationClass = classLoader.loadClass(candidate)
                val onCreate = applicationClass.getDeclaredMethod("onCreate")
                module
                    .hook(onCreate)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId("bubbledrawer.systemui.corner_spy_owner.$index")
                    .intercept { chain ->
                        val context = chain.thisObject as? Context
                        if (context != null && appContext == null) {
                            appContext = context
                        }
                        val result = chain.proceed()
                        if (context != null && bound.compareAndSet(false, true)) {
                            startInputMonitor(context, deferred = true)
                        }
                        result
                    }
                module.log(Log.INFO, TAG, "SYSTEMUI_CORNER_SPY_HOOK_INSTALLED_$candidate")
                installed = true
                break
            } catch (exception: ReflectiveOperationException) {
                failures.append(candidate).append(": ").append(exception).append("; ")
            } catch (exception: LinkageError) {
                failures.append(candidate).append(": ").append(exception).append("; ")
            }
        }
        if (!installed) {
            module.log(Log.ERROR, TAG, "SYSTEMUI_NO_APPLICATION_HOOKABLE $failures")
        }
    }

    /**
     * Tear the runtime down for a hot reload: the monitor (and its input channel), the fan
     * windows and every hook installed here belong to the classloader being replaced. The
     * framework drops the hooks; the live objects are ours to release, and `bound` is reset
     * so [reinstall] can bind again.
     */
    fun dispose() {
        disposed = true
        deferredFallbackTask?.let { mainHandler.removeCallbacks(it) }
        deferredFallbackTask = null
        idleHandler?.let { handler ->
            runCatching { mainHandler.looper.queue.removeIdleHandler(handler) }
        }
        idleHandler = null
        initThread?.quitSafely()
        initThread = null
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { lightOpenSystemUi?.dispose() }
        lightOpenSystemUi = null
        runCatching { com.repl.bubbledrawer.launch.FlymeFreeformController.freeformObserver = null }
        runCatching { contactBar?.dispose() }
        contactBar = null
        runCatching { flymeController?.dispose() }
        flymeController = null
        runCatching { com.repl.bubbledrawer.launch.FlymeFreeformController.disposeStaticPrefsCache() }
        runCatching { inputMonitor?.dispose() }
        inputMonitor = null
        bound.set(false)
        deferredStarted.set(false)
        module.log(Log.INFO, TAG, "SYSTEMUI_CORNER_DISPOSED_FOR_HOT_RELOAD")
    }

    /**
     * Rebuild after a hot reload. `Application.onCreate` has already run in this process, so
     * hooking it again would never fire — the runtime is restarted directly from the Context
     * the old instance handed over through `HotReloadingParam.setSavedInstanceState(...)`
     * (falling back to the system Context, which is enough for a gesture monitor).
     */
    fun reinstall(context: Context) {
        appContext = context
        val loader = appClassLoader ?: context.classLoader
        appClassLoader = loader
        if (bound.compareAndSet(false, true)) {
            module.log(Log.INFO, TAG, "SYSTEMUI_CORNER_REINSTALLED_AFTER_HOT_RELOAD")
            startInputMonitor(context, deferred = false)
        } else {
            module.log(Log.WARN, TAG, "SYSTEMUI_CORNER_REINSTALL_ALREADY_BOUND")
        }
        // Re-register ALL method hooks immediately on hot reload (the reload itself already runs
        // off the main thread on a live SystemUI process).
        runCatching {
            com.repl.bubbledrawer.launch.FlymeFreeformController.installHooks(
                module,
                prefs,
                loader,
            )
        }.onFailure {
            module.log(Log.WARN, TAG, "FLYME_FREEFORM_HOOKS_REINSTALL_FAILED", it)
        }
        runCatching {
            com.repl.bubbledrawer.contactbar.RecentConversations.installHooks(
                module,
                loader,
                tryAcquireNow = true,
            )
        }.onFailure {
            module.log(Log.WARN, TAG, "CONTACT_BAR_HOOKS_REINSTALL_FAILED", it)
        }
        runCatching {
            LightOpenSystemUi(module, prefs) { capturedContext() }
                .also { lightOpenSystemUi = it }
                .install(loader)
        }.onFailure {
            module.log(Log.WARN, TAG, "HOT_RELOAD_LIGHT_OPEN_FAILED", it)
        }
    }

    /** The Application Context captured at first start — handed to the next generation. */
    fun capturedContext(): Context? = appContext

    private fun startInputMonitor(context: Context, deferred: Boolean) {
        appContext = context
        val loader = appClassLoader ?: context.classLoader
        try {
            val monitor = CornerInputMonitor(context, prefs) { priority, message, error ->
                module.log(priority, TAG, message, error)
            }
            inputMonitor = monitor

            // Wire FlymeFreeformController for Flyme-style lightweight window features
            val freeformCtrl = com.repl.bubbledrawer.launch.FlymeFreeformController(
                module, prefs, context, loader,
            )
            flymeController = freeformCtrl
            freeformCtrl.pilferCallback = { monitor.pilfer() }
            monitor.outsideTapHandler = { ev -> freeformCtrl.onInterceptTouchEvent(ev) }
            freeformCtrl.start()

            // 小窗底部联系人条: rides the freeform task notifications forwarded by the hooks above.
            val bar = com.repl.bubbledrawer.contactbar.ContactBarController(context, prefs) { priority, message, error ->
                module.log(priority, TAG, message, error)
            }
            contactBar = bar
            com.repl.bubbledrawer.launch.FlymeFreeformController.freeformObserver = bar
            // 聚合支付（QuickPay）的执行入口：面板点击 / App 端广播都经这个触发器进控制器。
            com.repl.bubbledrawer.contactbar.quickPayTrigger = { bar.showAggregateQuickPay() }

            if (deferred) {
                mainHandler.post { if (!disposed) monitor.start() }
            } else {
                monitor.start()
            }
            module.log(
                Log.INFO,
                TAG,
                "SYSTEMUI_CORNER_READY transport=" + monitor.transport,
            )

            if (deferred) {
                scheduleDeferredInit(loader, monitor, freeformCtrl, bar)
            } else {
                runCatching {
                    BackGestureGuard(
                        module,
                        { monitor.isCornerCommitWindow() },
                    ) { priority, message, error ->
                        module.log(priority, TAG, message, error)
                    }.install(loader)
                }.onFailure {
                    module.log(Log.WARN, TAG, "BACK_COMMIT_GUARD_INSTALL_FAILED", it)
                }
                Thread {
                    if (disposed) return@Thread
                    runCatching { freeformCtrl.initAsync() }
                    mainHandler.post { if (!disposed) bar.observeInitialNotifications() }
                }.start()
            }
        } catch (exception: ReflectiveOperationException) {
            module.log(Log.WARN, TAG, "SYSTEMUI_CORNER_SPY_API_UNAVAILABLE", exception)
        } catch (exception: RuntimeException) {
            module.log(Log.WARN, TAG, "SYSTEMUI_CORNER_SPY_START_FAILED", exception)
        } catch (exception: LinkageError) {
            module.log(Log.WARN, TAG, "SYSTEMUI_CORNER_SPY_LINKAGE_FAILED", exception)
        }
    }

    private fun scheduleDeferredInit(
        loader: ClassLoader,
        monitor: CornerInputMonitor,
        freeformCtrl: com.repl.bubbledrawer.launch.FlymeFreeformController,
        bar: com.repl.bubbledrawer.contactbar.ContactBarController,
    ) {
        val trigger = Runnable {
            if (!disposed && deferredStarted.compareAndSet(false, true)) {
                deferredFallbackTask?.let { mainHandler.removeCallbacks(it) }
                deferredFallbackTask = null
                idleHandler?.let { handler ->
                    runCatching { mainHandler.looper.queue.removeIdleHandler(handler) }
                }
                idleHandler = null
                runDeferredInit(loader, monitor, freeformCtrl, bar)
            }
        }
        val idle = MessageQueue.IdleHandler {
            trigger.run()
            false
        }
        idleHandler = idle
        deferredFallbackTask = trigger
        val register = Runnable {
            if (!disposed && !deferredStarted.get()) {
                runCatching { Looper.myQueue().addIdleHandler(idle) }
                mainHandler.postDelayed(trigger, DEFERRED_INIT_FALLBACK_MS)
            }
        }
        if (Looper.myLooper() == mainHandler.looper) {
            register.run()
        } else {
            mainHandler.post(register)
        }
    }

    private fun runDeferredInit(
        loader: ClassLoader,
        monitor: CornerInputMonitor,
        freeformCtrl: com.repl.bubbledrawer.launch.FlymeFreeformController,
        bar: com.repl.bubbledrawer.contactbar.ContactBarController,
    ) {
        val thread = HandlerThread("bubbledrawer-init", Process.THREAD_PRIORITY_BACKGROUND)
        initThread = thread
        thread.start()
        Handler(thread.looper).post {
            try {
                if (disposed) return@post
                runCatching {
                    com.repl.bubbledrawer.launch.FlymeFreeformController
                        .installDeferredHooks(module, prefs, loader)
                }.onFailure {
                    module.log(Log.WARN, TAG, "FLYME_FREEFORM_DEFERRED_HOOKS_FAILED", it)
                }
                if (disposed) return@post
                runCatching {
                    LightOpenSystemUi(module, prefs) { capturedContext() }
                        .also { lightOpenSystemUi = it }
                        .install(loader)
                }.onFailure {
                    module.log(Log.WARN, TAG, "LIGHT_OPEN_SYSTEMUI_INSTALL_FAILED", it)
                }
                if (disposed) return@post
                runCatching {
                    BackGestureGuard(
                        module,
                        { monitor.isCornerCommitWindow() },
                    ) { priority, message, error ->
                        module.log(priority, TAG, message, error)
                    }.install(loader)
                }.onFailure {
                    module.log(Log.WARN, TAG, "BACK_COMMIT_GUARD_INSTALL_FAILED", it)
                }
                if (disposed) return@post
                runCatching { freeformCtrl.initAsync() }
                mainHandler.post { if (!disposed) bar.observeInitialNotifications() }
            } finally {
                if (initThread === thread) initThread = null
                thread.quitSafely()
            }
        }
    }

    private companion object {
        const val TAG = "BubbleDrawer"
        const val DEFERRED_INIT_FALLBACK_MS = 600L

        /** HyperOS/MIUI 17 impl first (primary target), vanilla AOSP second. */
        val APPLICATION_CLASS_CANDIDATES = listOf(
            "com.android.systemui.application.impl.SystemUIApplicationImpl",
            "com.android.systemui.SystemUIApplication",
        )
    }
}
