package me.rerere.rikkahub.ui.pages.backup

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * 同一时间只跑一个任务：[running] 给界面显示进度和禁用按钮，结果通过 [outcomes] 投递
 * 结果先缓冲，界面暂时不在（例如切到别的标签页）时，回来后仍能收到
 */
class SingleTaskRunner<K : Any, R>(private val scope: CoroutineScope) {
    data class Outcome<K, R>(val kind: K, val result: Result<R>)

    private val runningState = MutableStateFlow<K?>(null)
    val running: StateFlow<K?> = runningState.asStateFlow()

    private val outcomeChannel = Channel<Outcome<K, R>>(Channel.UNLIMITED)
    val outcomes: Flow<Outcome<K, R>> = outcomeChannel.receiveAsFlow()

    /** 已有任务在跑时直接返回 false，不排队 */
    fun start(kind: K, work: suspend () -> R): Boolean {
        if (!runningState.compareAndSet(null, kind)) return false
        scope.launch {
            val result = try {
                Result.success(work())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                // 内存不足等 Error 也转成失败结果交给界面提示，不让它从 VM 作用域逃出去让应用崩溃
                Result.failure(error)
            } finally {
                runningState.value = null
            }
            outcomeChannel.trySend(Outcome(kind, result))
        }
        return true
    }
}
