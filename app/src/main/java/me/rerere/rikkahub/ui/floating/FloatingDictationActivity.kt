package me.rerere.rikkahub.ui.floating

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager.LayoutParams
import androidx.annotation.RequiresApi
import java.io.Closeable
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread handshake for one explicit mic tap. Never start recording on a launch timeout. */
internal class FloatingDictationHost {
    private class Request(val onLost: () -> Unit) {
        val id = Uuid.random().toString()
        val ready = CompletableDeferred<Boolean>()
        var finish: (() -> Unit)? = null
    }

    private var current: Request? = null

    suspend fun acquire(onLost: () -> Unit, launch: (String) -> Unit): Closeable? {
        if (current != null) return null
        val request = Request(onLost)
        current = request
        var acquired = false
        try {
            launch(request.id)
            acquired = withTimeoutOrNull(2_500) { request.ready.await() } == true && current === request
            if (!acquired) return null
            return Closeable { stop(request) }
        } finally {
            if (!acquired) stop(request)
        }
    }

    fun attach(id: String?, finish: () -> Unit): Boolean {
        val request = current ?: return false
        if (request.id != id || request.finish != null) return false
        request.finish = finish
        return true
    }

    fun resumed(id: String?) {
        current?.takeIf { it.id == id && it.finish != null }?.ready?.complete(true)
    }

    fun lost(id: String?) {
        val request = current?.takeIf { it.id == id } ?: return
        val wasReady = request.ready.isCompleted
        stop(request)
        if (wasReady) request.onLost()
    }

    private fun stop(request: Request) {
        if (current !== request) return
        current = null
        request.ready.complete(false)
        request.finish?.invoke()
    }
}

/** The visible FloatingX composer owns the mic indicator and controls; this host owns no input. */
class FloatingDictationActivity : Activity() {
    private var requestId: String? = null

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            overridePendingTransition(0, 0)
        }
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.clearFlags(LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(LayoutParams.FLAG_NOT_TOUCHABLE or LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL)
        window.setLayout(1, 1)
        bind(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        bind(intent)
    }

    private fun bind(intent: Intent) {
        val id = intent.getStringExtra(REQUEST_ID)
        if (host.attach(id, ::finish)) requestId = id else if (requestId == null) finish()
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < 29) host.resumed(requestId)
    }

    @RequiresApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (isTopResumedActivity) host.resumed(requestId) else host.lost(requestId)
    }

    override fun onPause() {
        host.lost(requestId)
        super.onPause()
    }

    override fun onDestroy() {
        host.lost(requestId)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < 34) overridePendingTransition(0, 0)
    }

    internal companion object {
        private const val REQUEST_ID = "floating_dictation_request"
        private val host = FloatingDictationHost()

        suspend fun acquire(context: Context, onLost: () -> Unit): Closeable? = try {
            host.acquire(onLost) { id ->
                context.startActivity(
                    Intent(context, FloatingDictationActivity::class.java)
                        .putExtra(REQUEST_ID, id)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
                )
            }
        } catch (e: ActivityNotFoundException) {
            Log.w("FloatingDictation", "Recording host unavailable", e)
            null
        } catch (e: SecurityException) {
            Log.w("FloatingDictation", "Recording host launch denied", e)
            null
        }
    }
}
