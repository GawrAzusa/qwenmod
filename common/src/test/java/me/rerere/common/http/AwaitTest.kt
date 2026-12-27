package me.rerere.common.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AwaitTest {
    private val server = ServerSocket(0)
    private val client = OkHttpClient.Builder()
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val requestReceived = CountDownLatch(1)
    private val peerClosed = CountDownLatch(1)

    @After
    fun tearDown() {
        server.close()
        client.dispatcher.cancelAll()
    }

    // 接收一个连接，读完请求头后执行 respond，然后一直读到客户端断开
    private fun serveOnce(respond: (OutputStream) -> Unit) {
        Thread {
            server.accept().use { socket ->
                val input = socket.getInputStream().bufferedReader()
                while (input.readLine()?.isNotEmpty() == true) Unit
                requestReceived.countDown()
                respond(socket.getOutputStream())
                runCatching { while (input.read() >= 0) Unit }
                peerClosed.countDown()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun newCall() = client.newCall(
        Request.Builder().url("http://127.0.0.1:${server.localPort}/").build()
    )

    private suspend fun assertCancelled(job: Deferred<*>) {
        withTimeout(5_000) { job.join() }
        val error = runCatching { job.await() }.exceptionOrNull()
        assertTrue("expected CancellationException but got $error", error is CancellationException)
        assertTrue(job.isCancelled)
    }

    @Test
    fun `cancelling while waiting for response headers cancels the call`() = runBlocking {
        serveOnce { }
        val call = newCall()
        val job = async(Dispatchers.IO) { call.await() }
        assertTrue(requestReceived.await(5, TimeUnit.SECONDS))

        job.cancel()

        assertCancelled(job)
        assertTrue(call.isCanceled())
        assertTrue("server connection should be closed", peerClosed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `cancelling while reading the body in awaitUse cancels the call`() = runBlocking {
        serveOnce { output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\n\r\npartial".toByteArray())
            output.flush()
        }
        val call = newCall()
        val reading = CountDownLatch(1)
        val job = async(Dispatchers.IO) {
            call.awaitUse { response ->
                reading.countDown()
                response.body.bytes()
            }
        }
        assertTrue(reading.await(5, TimeUnit.SECONDS))

        job.cancel()

        assertCancelled(job)
        assertTrue(call.isCanceled())
        assertTrue("server connection should be closed", peerClosed.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `awaitUse returns the block result for a normal response`() = runBlocking {
        serveOnce { output ->
            output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
            output.flush()
        }

        val body = withTimeout(5_000) {
            async(Dispatchers.IO) { newCall().awaitUse { it.body.string() } }.await()
        }

        assertEquals("ok", body)
    }

    private fun serveOk() = serveOnce { output ->
        output.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok".toByteArray())
        output.flush()
    }

    private fun assertClosed(response: Response?) {
        assertFalse("response body should be closed", response!!.body.source().isOpen)
    }

    @Test
    fun `awaitUse closes the response after the block returns`() = runBlocking {
        serveOk()
        var seen: Response? = null

        withTimeout(5_000) {
            async(Dispatchers.IO) { newCall().awaitUse { seen = it } }.await()
        }

        assertClosed(seen)
    }

    @Test
    fun `awaitUse closes the response when the block throws`() = runBlocking {
        serveOk()
        var seen: Response? = null

        val error = withTimeout(5_000) {
            async(Dispatchers.IO) {
                runCatching {
                    newCall().awaitUse {
                        seen = it
                        error("boom")
                    }
                }.exceptionOrNull()
            }.await()
        }

        assertEquals("boom", error?.message)
        assertClosed(seen)
    }

    @Test
    fun `awaitUse closes the response on a non-local return`() = runBlocking {
        serveOk()
        var seen: Response? = null
        suspend fun firstCode(): Int {
            newCall().awaitUse { response ->
                seen = response
                return response.code
            }
        }

        val code = withTimeout(5_000) { async(Dispatchers.IO) { firstCode() }.await() }

        assertEquals(200, code)
        assertClosed(seen)
    }
}
