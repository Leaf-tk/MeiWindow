package com.repl.bubbledrawer.pin

import android.content.Context
import android.view.View
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.navigationevent.NavigationEventDispatcher
import androidx.navigationevent.NavigationEventDispatcherOwner
import androidx.navigationevent.OnBackInvokedDefaultInput
import androidx.navigationevent.compose.LocalNavigationEventDispatcherOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import com.repl.bubbledrawer.ui.theme.BubbleDrawerTheme
import com.repl.bubbledrawer.ui.util.rememberBlurBackdrop
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassSearchOverlayDefaults
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

/**
 * View-tree owners for a [ComposeView] that lives in a window with NO Activity — the
 * SystemUI overlay panel. Compose needs a LifecycleOwner (recomposer cancellation), a
 * ViewModelStoreOwner, a SavedStateRegistryOwner (`rememberSaveable` inside miuix's
 * TopAppBar state), and a NavigationEventDispatcherOwner (Glass search's back handler).
 * Owners are tagged on the view and driven by [resume]/[destroy] from the host window cycle.
 */
class OverlayComposeOwners : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner,
    NavigationEventDispatcherOwner {

    private val registry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val navigationEventDispatcher = NavigationEventDispatcher()

    init {
        savedStateController.performRestore(null)
    }

    /** Window is up: composition runs, rememberSaveable can restore. */
    fun resume() {
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    /** Window is down: the recomposer is cancelled and the store is cleared. */
    fun destroy() {
        navigationEventDispatcher.dispose()
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
    }

    fun attachTo(view: View) {
        val resolved = resolveSetters()
        invokeSetter(resolved.lifecycle, "androidx.lifecycle.ViewTreeLifecycleOwner", view, this as LifecycleOwner)
        invokeSetter(resolved.viewModelStore, "androidx.lifecycle.ViewTreeViewModelStoreOwner", view, this as ViewModelStoreOwner)
        invokeSetter(resolved.savedState, "androidx.savedstate.ViewTreeSavedStateRegistryOwner", view, this as SavedStateRegistryOwner)
        invokeSetter(resolved.navigationEvent, "androidx.navigationevent.ViewTreeNavigationEventDispatcherOwner", view, this as NavigationEventDispatcherOwner)
    }

    private fun invokeSetter(entry: SetterEntry?, className: String, view: View, owner: Any) {
        if (entry == null) return
        runCatching {
            entry.setter.invoke(null, view, owner)
            if (!entry.verified.get() && entry.verified.compareAndSet(false, true)) {
                val readBack = entry.getter?.invoke(null, view)
                if (readBack !== owner) {
                    android.util.Log.w(
                        "BubbleDrawer",
                        "VTREE MISMATCH $className: set/get disagree — duplicate class copies " +
                            "with different tag ids in this process",
                    )
                } else {
                    android.util.Log.i(
                        "BubbleDrawer",
                        "VTREE $className ok readback=true sameOwner=true",
                    )
                }
            }
        }.onFailure {
            android.util.Log.w("BubbleDrawer", "ViewTree owner setup failed: $className", it)
        }
    }

    companion object {
        private class SetterEntry(
            val setter: Method,
            val getter: Method?,
            val verified: AtomicBoolean = AtomicBoolean(false),
        )

        private class ResolvedSetters(
            val lifecycle: SetterEntry?,
            val viewModelStore: SetterEntry?,
            val savedState: SetterEntry?,
            val navigationEvent: SetterEntry?,
        )

        @Volatile
        private var cachedSetters: ResolvedSetters? = null

        private fun resolveSetter(className: String): SetterEntry? = runCatching {
            val holder = Class.forName(className)
            val ownerType = holder.methods.firstOrNull { it.name == "set" }?.parameterTypes?.get(1)
                ?: throw NoSuchMethodException("$className.set")
            val setter = holder.getMethod("set", View::class.java, ownerType)
            val getter = holder.methods.firstOrNull { it.name == "get" }
            SetterEntry(setter, getter)
        }.onFailure {
            android.util.Log.w("BubbleDrawer", "ViewTree owner resolve failed: $className", it)
        }.getOrNull()

        private fun resolveSetters(): ResolvedSetters {
            cachedSetters?.let { return it }
            return synchronized(this) {
                cachedSetters ?: ResolvedSetters(
                    lifecycle = resolveSetter("androidx.lifecycle.ViewTreeLifecycleOwner"),
                    viewModelStore = resolveSetter("androidx.lifecycle.ViewTreeViewModelStoreOwner"),
                    savedState = resolveSetter("androidx.savedstate.ViewTreeSavedStateRegistryOwner"),
                    navigationEvent = resolveSetter("androidx.navigationevent.ViewTreeNavigationEventDispatcherOwner"),
                ).also { cachedSetters = it }
            }
        }

        /** Pre-resolves the four reflective ViewTree setters on a background thread. */
        fun prewarmSetters() {
            resolveSetters()
        }
    }
}

/**
 * The 更多 panel content: the SAME [PinManageScreen] the Activity hosts, inside the
 * SystemUI overlay window (方案 B). The page records its own opaque content backdrop for
 * the Glass top bar, segmented tabs, and search overlay. It does not sample the underlying
 * app window, which keeps the floating panel's appearance independent of the app behind it.
 *
 * Font/display scaling note: the caller wraps the Context so the panel ignores the
 * system font scale; [BubbleDrawerTheme] still resolves the same palette.
 */
object PanelContentFactory {
    private val classesPrewarmed = AtomicBoolean(false)

    /**
     * Triggers class loading for the overlay panel's hot Compose/Miuix types off the main thread.
     * Uses compile-time `::class.java` references so R8 keeps exact renamed symbols in release builds.
     */
    fun prewarmClasses() {
        if (!classesPrewarmed.compareAndSet(false, true)) return
        runCatching {
            arrayOf(
                ComposeView::class.java,
                OverlayComposeOwners::class.java,
                PinManageModel::class.java,
                Sections::class.java,
                LetterIndexBar::class.java,
                LazyGridState::class.java,
                MiuixTheme::class.java,
                LayerBackdrop::class.java,
                top.yukonga.miuix.kmp.basic.ScrollBehavior::class.java,
                GlassTopAppBarDefaults::class.java,
                GlassSearchOverlayDefaults::class.java,
                com.repl.bubbledrawer.ui.theme.StatusColors::class.java,
            ).forEach { it.name }
            OverlayComposeOwners.prewarmSetters()
        }
    }

    /**
     * Builds the panel content and its view-tree owners.
     *
     * @param windowRoot the view that will be added to WindowManager as the window root
     *   (the panel FrameLayout). Compose's `updateAutoCreatedComposeViewContext` looks up
     *   the owners on **`findViewTreeComposeViewRoot(this)`** — the window-root view, NOT
     *   the ComposeView itself — so the owners MUST be tagged on the root too. Setting
     *   them only on the ComposeView reads back fine (same tag id) and still crashes with
     *   "ViewTreeLifecycleOwner not found from FrameLayout" on first attach.
     */
    fun create(
        windowRoot: android.view.ViewGroup,
        context: Context,
        model: PinManageModel,
        iconDp: Int,
        textSp: Int,
        onLaunch: (com.repl.bubbledrawer.pinyin.BubbleApp) -> Unit,
        onClose: () -> Unit,
        onFocusChange: ((Boolean) -> Unit)? = null,
        onLaunchShortcut: ((com.repl.bubbledrawer.shortcut.ShortcutItem) -> Unit)? = { item ->
            // 聚合支付不启动任何应用：把联系人条切到聚合支付模式（quickPayTrigger，见 ContactBarController）。
            // 其它快捷方式直接启动；面板本来就跑在 SystemUI 进程。
            if (com.repl.bubbledrawer.shortcut.AggregatePayment.isEntry(item)) {
                com.repl.bubbledrawer.contactbar.quickPayTrigger?.invoke()
            } else {
                com.repl.bubbledrawer.shortcut.ShortcutRepository.launchShortcut(context, item)
            }
            onClose()
        },
    ): ComposeView {
        val owners = OverlayComposeOwners()
        // Resume BEFORE the first composition: the recomposer reads the lifecycle state on
        // start, and a CREATED-only owner would postpone every effect to attach time.
        owners.resume()
        val view = ComposeView(context)
        // Tag BOTH ends of the lookup: the root (what compose queries at attach) and the
        // ComposeView (its own ensureCompositionCreated path).
        owners.attachTo(windowRoot)
        owners.attachTo(view)
        view.setContent {
            // Record/sample only this panel page; the surface remains shader-gated by the
            // shared backdrop helper on unsupported runtime versions.
            // This panel deliberately stays white, including its sampled glass scene.
            // Use the matching light palette so system dark mode cannot turn its text white.
            BubbleDrawerTheme(
                themeMode = ColorSchemeMode.Light,
                blurEnabled = true,
                lightSurfaceColor = Color.White,
            ) {
                // LocalContext: the themed module-resources context, so R.string/R.color
                // inside the panel resolve to the MODULE's values.
                // LocalView: deliberately NOT overridden — compose provides its own
                // internal root view here, and AndroidView casts it to the node Owner;
                // supplying the outer ComposeView crashes inside viewinterop.
                CompositionLocalProvider(
                    LocalContext provides context,
                    LocalNavigationEventDispatcherOwner provides owners,
                ) {
                    DisposableEffect(windowRoot) {
                        // This overlay has no ComponentActivity to connect system back events.
                        // Bind the search handler to this window's dispatcher after attachment;
                        // FanHost's dispatchKeyEvent continues to handle legacy back keys.
                        var input: OnBackInvokedDefaultInput? = null
                        val listener = object : View.OnAttachStateChangeListener {
                            override fun onViewAttachedToWindow(view: View) {
                                val dispatcher = view.findOnBackInvokedDispatcher() ?: return
                                input = OnBackInvokedDefaultInput(dispatcher).also {
                                    owners.navigationEventDispatcher.addInput(it)
                                }
                            }

                            override fun onViewDetachedFromWindow(view: View) {
                                input?.let(owners.navigationEventDispatcher::removeInput)
                                input = null
                            }
                        }
                        windowRoot.addOnAttachStateChangeListener(listener)
                        if (windowRoot.isAttachedToWindow) {
                            listener.onViewAttachedToWindow(windowRoot)
                        }
                        onDispose {
                            windowRoot.removeOnAttachStateChangeListener(listener)
                            input?.let(owners.navigationEventDispatcher::removeInput)
                            owners.destroy()
                        }
                    }
                    androidx.compose.runtime.LaunchedEffect(model.isSearching) {
                        onFocusChange?.invoke(model.isSearching)
                    }
                    val backdrop = rememberBlurBackdrop()
                    val scrollBehavior = MiuixScrollBehavior()
                    PinManageScreen(
                        model = model,
                        chrome = Chrome.PANEL,
                        iconDp = iconDp,
                        textSp = textSp,
                        onLaunch = onLaunch,
                        onClose = onClose,
                        onToggleManage = model::toggleManageMode,
                        manageLabel = manageLabelOf(model),
                        backdrop = backdrop,
                        scrollBehavior = scrollBehavior,
                        onLaunchShortcut = onLaunchShortcut,
                    )
                }
            }
        }
        return view
    }

    @androidx.compose.runtime.Composable
    private fun manageLabelOf(model: PinManageModel): String =
        androidx.compose.ui.res.stringResource(
            if (model.manageMode) {
                com.repl.bubbledrawer.R.string.action_app_manager_complate
            } else {
                com.repl.bubbledrawer.R.string.action_app_manager
            },
        )
}
