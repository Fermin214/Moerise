package io.github.fermin214.moerise

import android.os.Bundle
import android.app.Application
import android.os.Process
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.tracing.Trace
import androidx.core.view.doOnPreDraw
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import io.github.fermin214.moerise.presentation.*

class AppModel(application: Application) : AndroidViewModel(application) {
    internal val runtime = (application as MoeriseApplication).runtime
    val session = runtime.session
    val mobile = runtime.mobile
}

class MainActivity : ComponentActivity() {
    private lateinit var model: AppModel
    private var homeReady = false
    private var screenLaidOut = false
    private var foregroundTrace = false
    private var foregroundGeneration = 0
    private fun foregroundReady() {
        if (foregroundTrace) {
            Trace.endAsyncSection("note_foreground_ready", hashCode())
            foregroundTrace = false
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        val activityCreateElapsed = SystemClock.elapsedRealtime()
        val deadline = activityCreateElapsed + 300L
        val splash = installSplashScreen()
        Trace.beginAsyncSection("note_editor_ready", hashCode())
        val dark = runCatching { AndroidUiThemeStore(this).read() }.getOrDefault(UiTheme.SYSTEM)
            .resolveDark(this, resources.configuration)
        super.onCreate(savedInstanceState)
        val transparent = android.graphics.Color.TRANSPARENT
        val bars = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
        enableEdgeToEdge(bars, bars)
        window.applyMoeriseTheme(dark)
        splash.setKeepOnScreenCondition { !screenLaidOut && SystemClock.elapsedRealtime() < deadline }
        model = ViewModelProvider(this)[AppModel::class.java]
        val startedAuthenticated = model.session.state.value.connected
        setContent {
            MoeriseApp(model.mobile, onFirstScreenReady = {
                if (!screenLaidOut) {
                    screenLaidOut = true
                    window.decorView.doOnPreDraw {
                        window.decorView.post {
                            if (!isDestroyed) {
                                reportFullyDrawn()
                                model.runtime.firstScreenDrawn()
                                foregroundReady()
                            }
                        }
                    }
                }
            }) {
                if (!homeReady) {
                    homeReady = true
                    val started = resolveStartupTimestamp(
                        firstActivity = firstActivity,
                        startedAuthenticated = startedAuthenticated,
                        processStartElapsed = Process.getStartElapsedRealtime(),
                        activityCreateElapsed = activityCreateElapsed,
                        nowElapsed = SystemClock.elapsedRealtime(),
                        nowWall = System.currentTimeMillis(),
                    )
                    firstActivity = false
                    model.mobile.privacy.editorDisplayed(started)
                    Trace.endAsyncSection("note_editor_ready", hashCode())
                }
                foregroundReady()
            }
        }
    }

    override fun onRestart() {
        super.onRestart()
        // HOT 启动从重新进入 Activity 开始，每次恢复对应一个首绘回执。
        beginForeground()
    }

    private fun beginForeground() {
        if (foregroundTrace) return
        foregroundTrace = true
        val generation = ++foregroundGeneration
        Trace.beginAsyncSection("note_foreground_ready", hashCode())
        window.decorView.doOnPreDraw {
            window.decorView.post {
                if (generation == foregroundGeneration && homeReady) foregroundReady()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        beginForeground()
    }

    override fun onStop() {
        model.mobile.flush()
        ++foregroundGeneration
        foregroundReady()
        super.onStop()
    }

    override fun onDestroy() {
        if (!homeReady) Trace.endAsyncSection("note_editor_ready", hashCode())
        super.onDestroy()
    }

    private companion object { var firstActivity = true }
}

internal fun resolveStartupTimestamp(
    firstActivity: Boolean,
    startedAuthenticated: Boolean,
    processStartElapsed: Long,
    activityCreateElapsed: Long,
    nowElapsed: Long,
    nowWall: Long,
): Long? {
    if (!firstActivity || !startedAuthenticated) return null
    val baseline = if (activityCreateElapsed - processStartElapsed in 0L..2_000L) {
        processStartElapsed
    } else {
        activityCreateElapsed
    }
    return nowWall - (nowElapsed - baseline).coerceAtLeast(0L)
}
