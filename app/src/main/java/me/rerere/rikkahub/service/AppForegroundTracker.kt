package me.rerere.rikkahub.service

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.util.Collections
import java.util.IdentityHashMap

/** Playback must stop being eligible at pause, without the process lifecycle grace period. */
internal object AppForegroundTracker : Application.ActivityLifecycleCallbacks {
    private val resumed = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<Activity, Boolean>()))

    fun install(app: Application) = app.registerActivityLifecycleCallbacks(this)

    fun isResumed(): Boolean = resumed.isNotEmpty()

    override fun onActivityResumed(activity: Activity) {
        resumed.add(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        resumed.remove(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        resumed.remove(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
}
