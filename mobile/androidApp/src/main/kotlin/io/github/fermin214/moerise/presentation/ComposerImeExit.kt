package io.github.fermin214.moerise.presentation

import android.os.Build
import android.view.ViewTreeObserver
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.first

internal class ComposerImeExit {
    var frozenBottom by mutableStateOf<Int?>(null)
        private set
    var hidden by mutableStateOf(false)
        private set
    private var bottom = 0
    private var armed = false

    fun insets(nextBottom: Int, visible: Boolean, canDismiss: Boolean) {
        if (visible) {
            cancel()
            armed = true
        } else finish(false, canDismiss)
        bottom = nextBottom
    }

    fun progress(nextBottom: Int, canDismiss: () -> Boolean) {
        if (frozenBottom != null && nextBottom > bottom) cancel()
        if (armed && frozenBottom == null && nextBottom < bottom) {
            if (canDismiss()) frozenBottom = bottom else cancel()
        }
        bottom = nextBottom
    }

    fun startHide(canDismiss: Boolean) {
        if (canDismiss && armed && frozenBottom == null) frozenBottom = bottom
    }

    fun finish(visible: Boolean, canDismiss: Boolean) {
        if (!visible && canDismiss) {
            if (armed) {
                startHide(true)
                hidden = frozenBottom != null
                armed = false
            }
        } else {
            cancel()
            armed = visible
        }
    }

    fun cancel() {
        armed = false
        hidden = false
        frozenBottom = null
    }
}

@Composable
internal fun rememberComposerImeExit(blocked: () -> Boolean, canDismiss: () -> Boolean, dismiss: ((Boolean) -> Unit) -> Unit): Pair<Int?, State<Float>> {
    val decor = (LocalView.current.parent as? DialogWindowProvider)?.window?.decorView
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestBlocked by rememberUpdatedState(blocked)
    val latestCanDismiss by rememberUpdatedState(canDismiss)
    val latestDismiss by rememberUpdatedState(dismiss)
    val exit = remember(decor, lifecycle) { ComposerImeExit() }
    var focusLost by remember(decor) { mutableStateOf(false) }
    val available = { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !focusLost && !latestBlocked() }
    val allowed = { available() && latestCanDismiss() }
    DisposableEffect(decor, lifecycle) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) exit.cancel() }
        lifecycle.addObserver(observer)
        val windowFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
            focusLost = !focused
            if (!focused) exit.cancel()
        }
        decor?.viewTreeObserver?.addOnWindowFocusChangeListener(windowFocus)
        val ime = WindowInsetsCompat.Type.ime()
        var animation: WindowInsetsAnimationCompat? = null
        decor?.setOnApplyWindowInsetsListener { view, insets ->
            val current = WindowInsetsCompat.toWindowInsetsCompat(insets, view)
            if (available()) {
                val visible = current.isVisible(ime)
                if (animation == null) {
                    exit.insets(current.getInsets(ime).bottom, visible, allowed())
                } else if (!visible) exit.startHide(allowed())
            } else exit.cancel()
            view.onApplyWindowInsets(insets)
        }
        if (Build.VERSION.SDK_INT >= 30 && decor != null) ViewCompat.setWindowInsetsAnimationCallback(decor,
            object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(next: WindowInsetsAnimationCompat) {
                    if (next.typeMask and ime != 0) animation = next
                }

                override fun onProgress(insets: WindowInsetsCompat, runningAnimations: MutableList<WindowInsetsAnimationCompat>): WindowInsetsCompat {
                    if (animation in runningAnimations) exit.progress(insets.getInsets(ime).bottom, allowed)
                    return insets
                }

                override fun onEnd(ended: WindowInsetsAnimationCompat) {
                    if (animation != ended) return
                    animation = null
                    val current = ViewCompat.getRootWindowInsets(decor)
                    if (current == null || !available()) exit.cancel()
                    else exit.finish(current.isVisible(ime), allowed())
                }
            },
        )
        decor?.requestApplyInsets()
        onDispose {
            lifecycle.removeObserver(observer)
            decor?.viewTreeObserver?.removeOnWindowFocusChangeListener(windowFocus)
            decor?.setOnApplyWindowInsetsListener(null)
            if (Build.VERSION.SDK_INT >= 30 && decor != null) ViewCompat.setWindowInsetsAnimationCallback(decor, null)
        }
    }
    LaunchedEffect(exit) { snapshotFlow { latestBlocked() }.collect { if (it) exit.cancel() } }
    val alpha = remember { Animatable(1f) }
    val frozen = exit.frozenBottom
    val reducedMotion = LocalReducedMotion.current
    LaunchedEffect(frozen, reducedMotion) {
        if (frozen == null) {
            if (reducedMotion) alpha.snapTo(1f) else alpha.animateTo(1f, tween(130))
        } else {
            if (reducedMotion) alpha.snapTo(0f) else alpha.animateTo(0f, tween(130))
            snapshotFlow { exit.hidden }.first { it }
            if (allowed()) latestDismiss { closed -> if (!closed) exit.cancel() } else exit.cancel()
        }
    }
    return frozen to alpha.asState()
}
