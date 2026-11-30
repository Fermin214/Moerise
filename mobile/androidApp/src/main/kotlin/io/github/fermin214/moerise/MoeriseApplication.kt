package io.github.fermin214.moerise

import android.app.Activity
import android.app.Application
import android.os.Bundle
import androidx.core.view.doOnPreDraw
import io.github.fermin214.moerise.presentation.applyApplicationNightMode

class MoeriseApplication : Application() {
    lateinit var runtime: AndroidRuntime
        private set

    override fun onCreate() {
        super.onCreate()
        runtime = AndroidRuntime(this)
        applyApplicationNightMode(this, runtime.session.theme.value)
        registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private val started = mutableSetOf<Activity>()
            private val startingOrStarted = mutableSetOf<Activity>()

            private fun entering(activity: Activity) {
                if (startingOrStarted.add(activity)) runtime.startupConnection.activityPresent(true)
            }

            private fun leaving(activity: Activity) {
                if (startingOrStarted.remove(activity) && startingOrStarted.isEmpty())
                    runtime.startupConnection.activityPresent(false)
            }

            override fun onActivityStarted(activity: Activity) {
                entering(activity)
                if (started.add(activity) && started.size == 1) activity.window.decorView.doOnPreDraw {
                    activity.window.decorView.post {
                        if (activity in started) runtime.foreground(true)
                    }
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (started.remove(activity) && started.isEmpty()) runtime.foreground(false)
                leaving(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) { entering(activity) }
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) { leaving(activity) }
        })
    }
}
