package me.rerere.common.http

import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import okhttp3.internal.closeQuietly
import okio.IOException
import kotlin.coroutines.resumeWithException

/**
 * 发起请求并挂起到响应头到达，协程取消时取消底层 Call，连接随之断开
 *
 * 之后读取 body 是阻塞 IO，不受这里的取消保护，所以不对外公开，外部统一用 [awaitUse]
 */
@PublishedApi
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    // 在 enqueue 之前注册：取消先于 enqueue 发生时 Call 已是取消状态，OkHttp 会直接回调 onFailure
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            // 协程已取消时这次 resume 会被忽略
            continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            // 响应到达时协程已取消，或在派发前被取消，都要关闭响应，否则连接一直被占用
            continuation.resume(response) { _, _, _ ->
                response.closeQuietly()
            }
        }
    })
}

/**
 * 发起请求，在 [block] 里读取响应，结束时关闭响应
 *
 * 从等待响应头到 [block] 结束，协程取消都会取消 Call，阻塞中的读取随即失败，
 * 最终抛出的是 CancellationException 而不是读取失败的 IOException
 *
 * [block] 在调用方的调度器上执行，里面是阻塞读取，调用方需要在 IO 调度器上调用
 */
suspend inline fun <T> Call.awaitUse(block: (Response) -> T): T {
    val call = this
    val cancelWatcher = Job(currentCoroutineContext()[Job])
    cancelWatcher.invokeOnCompletion { cause ->
        if (cause != null) call.cancel()
    }
    try {
        return await().use(block)
    } catch (e: IOException) {
        currentCoroutineContext().ensureActive()
        throw e
    } finally {
        cancelWatcher.complete()
    }
}
