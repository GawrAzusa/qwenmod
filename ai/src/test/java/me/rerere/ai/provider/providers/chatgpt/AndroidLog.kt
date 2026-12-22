@file:JvmName("Log")
@file:Suppress("UNUSED_PARAMETER")

package android.util

// JVM 上的 android.jar 日志方法直接抛异常。只替代 Responses 流使用的 logcat 接口，
// 使测试能通过真实请求构建、OkHttp SSE 回调及错误解析路径，不改生产日志行为。
fun isLoggable(tag: String, level: Int): Boolean = false
fun i(tag: String, message: String): Int = 0
fun d(tag: String, message: String): Int = 0
fun w(tag: String, message: String): Int = 0
