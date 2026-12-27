package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * JVM 单测用的文件语义 DataStore。
 *
 * AndroidX DataStore 在 Windows 上覆盖已有 preferences_pb 时可能因临时文件重命名失败，
 * 这里用按规范化文件路径共享的内存状态模拟「同一个文件跨实例持久化」，保留测试要验证的读写时序。
 */
internal class SharedFileDataStore(file: File) : DataStore<Preferences> {
    private val state = states.computeIfAbsent(file.absoluteFile.normalize().path) {
        MutableStateFlow(emptyPreferences())
    }
    private val lock = Mutex()

    override val data: Flow<Preferences> = flow { emitAll(state) }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        lock.withLock {
            transform(state.value).also { state.value = it }
        }

    private companion object {
        val states = ConcurrentHashMap<String, MutableStateFlow<Preferences>>()
    }
}