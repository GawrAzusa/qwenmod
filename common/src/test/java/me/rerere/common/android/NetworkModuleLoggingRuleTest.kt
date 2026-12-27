package me.rerere.common.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 网络模块写 logcat 一律经 [RedactedLog]
 *
 * 异常 message 和 Response.toString() 常带完整请求地址和其中的凭证，不管是作为 throwable 参数、
 * 拼进消息字符串，还是 printStackTrace()/println，直接写都会原样输出，这类漏点出现过不止一次。
 * 规则因此不分析参数，直接禁止这些模块使用 android.util.Log；
 * common 的 build.gradle.kts 把这些源码目录声明为测试输入，只改网络模块时测试也会重跑
 */
class NetworkModuleLoggingRuleTest {
    // 单测的工作目录是 common 模块目录
    private val networkModules = NETWORK_MODULES.map { File("../$it/src/main") }

    @Test
    fun `network modules only write logcat through RedactedLog`() {
        networkModules.forEach { assertTrue("missing ${it.absolutePath}", it.isDirectory) }
        val violations = networkModules
            .flatMap { dir -> dir.walk().filter { it.extension == "kt" || it.extension == "java" }.toList() }
            .flatMap { file -> findViolations(file.readText()).map { "${file.path}:$it" } }

        assertTrue("use RedactedLog instead:\n" + violations.joinToString("\n"), violations.isEmpty())
    }

    @Test
    fun `the scanner recognizes every forbidden form`() {
        val source = """
            import android.util.Log
            fun a() {
                e.printStackTrace()
                println(body)
                android.util.Log.w(TAG, "failed")
                import android.util.*
                RedactedLog.e(TAG, "fine", e)
                // e.printStackTrace()
            }
        """.trimIndent()

        assertEquals(listOf(1, 3, 4, 5, 6), findViolations(source).map { it.substringBefore(':').toInt() })
    }

    private fun findViolations(source: String): List<String> = source.lines().mapIndexedNotNull { index, line ->
        if (line.trimStart().startsWith("//")) return@mapIndexedNotNull null
        forbidden.find(line)?.let { "${index + 1}: ${it.value}" }
    }

    private companion object {
        val NETWORK_MODULES = listOf("ai", "search", "speech", "mediagen")
        val forbidden = Regex("""\bandroid\.util\.(Log\b|\*)|\.printStackTrace\(\)|\bprintln\(""")
    }
}
