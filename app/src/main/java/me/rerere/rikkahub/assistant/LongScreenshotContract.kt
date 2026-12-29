package me.rerere.rikkahub.assistant

sealed interface LongScreenshotOutcome {
    data class Attached(
        val imageUri: String,
        val frameCount: Int,
        val fallbackSinglePage: Boolean = false,
        val notice: String? = null,
    ) : LongScreenshotOutcome
    data class Failed(val message: String) : LongScreenshotOutcome
    data object Cancelled : LongScreenshotOutcome
}

fun interface LongScreenshotRunner {
    /** Hide only while sampling frames. A stop request finishes the frames already captured. */
    suspend fun capture(
        hideOverlay: HideAssistantOverlay,
        shouldStop: () -> Boolean,
        onProgress: (Int) -> Unit,
    ): LongScreenshotOutcome
}

internal fun LongScreenshotCapturer.asRunner() = LongScreenshotRunner { hideOverlay, shouldStop, onProgress ->
    when (val result = capture(hideOverlay, onProgress = onProgress, shouldStop = shouldStop)) {
        is LongScreenshotResult.Attached -> LongScreenshotOutcome.Attached(
            imageUri = result.imageUri,
            frameCount = result.frameCount,
            fallbackSinglePage = result.fallbackSinglePage,
            notice = result.notice,
        )
        is LongScreenshotResult.ProtectedScreen -> LongScreenshotOutcome.Failed(result.message)
        is LongScreenshotResult.Failed -> LongScreenshotOutcome.Failed(result.message)
        LongScreenshotResult.Cancelled -> LongScreenshotOutcome.Cancelled
    }
}
