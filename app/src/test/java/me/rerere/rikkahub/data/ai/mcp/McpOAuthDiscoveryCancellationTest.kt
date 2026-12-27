package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 授权过程中点"取消授权"时，发现阶段必须以取消结束：
 * 若被当成"这个地址没有元数据"继续尝试，最后会抛普通异常，把状态从需要授权改成错误
 */
class McpOAuthDiscoveryCancellationTest {
    private val server = ServerSocket(0)
    private val accepted = CopyOnWriteArrayList<Socket>()
    private val firstRequest = CountDownLatch(1)
    private val client = McpOAuthDiscoveryClient(
        OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
    )
    private val baseUrl = "http://127.0.0.1:${server.localPort}"

    init {
        // 只收连接不回应，让请求一直停在等待响应
        Thread {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                accepted += socket
                firstRequest.countDown()
            }
        }.apply { isDaemon = true }.start()
    }

    @After
    fun tearDown() {
        server.close()
        accepted.forEach { it.close() }
    }

    private fun assertEndsWithCancellation(start: suspend () -> Unit) = runBlocking {
        val job: Deferred<Unit> = async(Dispatchers.IO) { start() }
        assertTrue(firstRequest.await(5, TimeUnit.SECONDS))

        job.cancel()

        withTimeout(5_000) { job.join() }
        val error = runCatching { job.await() }.exceptionOrNull()
        assertTrue("expected CancellationException but got $error", error is CancellationException)
    }

    @Test
    fun `cancelling protected resource discovery propagates cancellation`() =
        assertEndsWithCancellation { client.discoverProtectedResource("$baseUrl/mcp") }

    @Test
    fun `cancelling authorization server discovery propagates cancellation`() =
        assertEndsWithCancellation { client.discoverAuthorizationServer(baseUrl) }
}
