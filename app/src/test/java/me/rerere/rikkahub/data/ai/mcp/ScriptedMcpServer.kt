package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** 代替默认应答的原始响应；[contentLength] 为 null 时不声明长度，[thenClose] 表示发完即断开 */
internal class RawReply(
    val status: String,
    val body: String = "",
    val contentType: String? = "application/json",
    val contentLength: Int? = body.toByteArray().size,
    val thenClose: Boolean = false,
)

/**
 * 真实 socket 上的最小 MCP 服务器，支持 Streamable HTTP 与 SSE。
 * [replies] 按方法指定原始响应；[holds] 返回 true 的方法只收不回；GET 请求记作 "GET"，[sse] 为 true 时 GET 返回事件流并先发 endpoint
 */
internal class ScriptedMcpServer(
    private val sse: Boolean = false,
    private val replyDelayMillis: (method: String) -> Long = { 0 },
    private val replies: Map<String, RawReply> = emptyMap(),
    private val holds: (method: String) -> Boolean,
) : AutoCloseable {
    private val serverSocket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val sockets = CopyOnWriteArrayList<Socket>()
    val received = CopyOnWriteArrayList<String>()
    val url = "http://127.0.0.1:${serverSocket.localPort}/mcp"

    @Volatile
    private var eventStream: OutputStream? = null

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { serverSocket.accept() }.getOrNull() ?: break
                sockets += socket
                // 客户端断开时读写会失败，这条连接就此结束
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }
    }

    private fun serve(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        while (true) {
            val requestLine = input.readHeaderLine() ?: return
            var contentLength = 0
            while (true) {
                val header = input.readHeaderLine().orEmpty()
                if (header.isEmpty()) break
                if (header.startsWith("content-length:", ignoreCase = true)) {
                    contentLength = header.substringAfter(':').trim().toInt()
                }
            }
            val message = String(input.readNBytes(contentLength))
                .takeIf { it.isNotEmpty() }
                ?.let { Json.parseToJsonElement(it).jsonObject }
            val method = message?.get("method")?.jsonPrimitive?.contentOrNull ?: requestLine.substringBefore(' ')
            received += method
            if (holds(method)) continue
            Thread.sleep(replyDelayMillis(method))
            val raw = replies[method]
            if (raw == null) {
                answer(output, method, message?.get("id"))
            } else {
                output.respond(raw)
                if (raw.thenClose) return socket.close()
            }
        }
    }

    private fun answer(output: OutputStream, method: String, id: JsonElement?) {
        if (method == "GET") {
            if (!sse) return output.respond("405 Method Not Allowed")
            output.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n".toByteArray())
            output.event("endpoint", "/messages")
            eventStream = output
            return
        }
        if (id == null) return output.respond("202 Accepted")
        val reply = """{"jsonrpc":"2.0","id":$id,${resultOf(method)}}"""
        if (sse) {
            output.respond("202 Accepted")
            eventStream?.event("message", reply)
        } else {
            output.respond("200 OK", reply)
        }
    }

    private fun resultOf(method: String): String = when (method) {
        "initialize" ->
            """"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},""" +
                """"serverInfo":{"name":"scripted","version":"1"}}"""

        "tools/list" -> """"result":{"tools":[]}"""
        "tools/call" -> """"result":{"content":[]}"""
        else -> """"error":{"code":-32601,"message":"Method not found"}"""
    }

    private fun OutputStream.respond(status: String, body: String = "") {
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n"
        write((head + body).toByteArray())
        flush()
    }

    private fun OutputStream.respond(reply: RawReply) {
        val headers = listOfNotNull(
            "HTTP/1.1 ${reply.status}",
            reply.contentType?.let { "Content-Type: $it" },
            reply.contentLength?.let { "Content-Length: $it" },
        )
        write((headers.joinToString("\r\n") + "\r\n\r\n" + reply.body).toByteArray())
        flush()
    }

    private fun OutputStream.event(name: String, data: String) = synchronized(this) {
        write("event: $name\ndata: $data\n\n".toByteArray())
        flush()
    }

    private fun InputStream.readHeaderLine(): String? {
        val line = StringBuilder()
        while (true) {
            val byte = read()
            if (byte < 0) return null
            if (byte == '\n'.code) return line.toString().trimEnd('\r')
            line.append(byte.toChar())
        }
    }

    /** 断开现有连接，仍接受新连接 */
    fun dropConnections() = sockets.forEach { it.close() }

    override fun close() {
        serverSocket.close()
        sockets.forEach { it.close() }
    }
}
