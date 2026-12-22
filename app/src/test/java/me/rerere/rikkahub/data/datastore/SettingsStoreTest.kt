package me.rerere.rikkahub.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.rerere.rikkahub.data.model.Lorebook
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class SettingsStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    // 这些测试靠卡住读写来排时序，出问题时表现为一直挂着
    @get:Rule
    val timeout: Timeout = Timeout.seconds(30)

    private var opened: OpenedStore? = null

    // store 后台协程里没人接的异常，留到 tearDown 让测试失败，不能漏到别的测试类里
    private val uncaught = ConcurrentLinkedQueue<Throwable>()
    private val backgroundErrors = CoroutineExceptionHandler { _, e -> uncaught += e }

    // store 记下的失败日志（JVM 测试里没有 android.util.Log）
    private val loggedErrors = ConcurrentLinkedQueue<Throwable>()
    private val recordError: (String, Throwable) -> Unit = { _, e -> loggedErrors += e }

    // 用内存盘的测试的后台协程
    private val memoryScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + backgroundErrors)

    @After
    fun tearDown() {
        runBlocking {
            opened?.close()
            memoryScope.coroutineContext.job.cancelAndJoin()
        }
        assertEquals(emptyList<Throwable>(), uncaught.toList())
    }

    // 同一个文件同一时间只能有一个 DataStore，重新打开前先关掉上一个
    private suspend fun open(loadGate: CompletableDeferred<Unit>? = null): OpenedStore {
        opened?.close()
        val file = File(temp.root, "settings.preferences_pb")
        return OpenedStore(file, loadGate, backgroundErrors, recordError).also { opened = it }
    }

    private suspend fun reopened(): Settings = open().store.awaitLoaded()

    // 这两个测试只关心读盘失败，用内存里的盘，不受 Windows 上 DataStore 覆盖重命名失败的影响
    @Test
    fun `a load failure after observers subscribed is observed`() = runBlocking {
        val loadGate = CompletableDeferred<Unit>()
        val store = SettingsStore(MemoryDataStore(brokenLorebooks(), loadGate), memoryScope, recordError)
        // 和启动时一样：界面先起来开始观察，读盘后失败
        val observed = async(start = CoroutineStart.UNDISPATCHED) { store.loadFailure.first { it != null } }
        assertNull(store.loadFailure.value)

        loadGate.complete(Unit)

        assertNotNull(observed.await())
        assertTrue(store.settingsFlow.value.init)
    }

    @Test
    fun `resetting the broken field after a load failure loads the rest`() = runBlocking {
        val disk = MemoryDataStore(brokenLorebooks())
        val store = SettingsStore(disk, memoryScope, recordError)
        store.loadFailure.first { it != null }

        store.resetStoredField(SettingsStore.LOREBOOKS.name)

        assertNull(store.loadFailure.value)
        assertEquals("kept", store.awaitLoaded().titlePrompt)
        assertEquals(emptyList<Lorebook>(), store.settingsFlow.value.lorebooks)
        assertNull(disk.data.first()[SettingsStore.LOREBOOKS])
    }

    @Test
    fun `the field that fails to decode is located without decoding oversized ones`() = runBlocking {
        val disk = MemoryDataStore(
            preferencesOf(
                SettingsStore.LOREBOOKS to "not json",
                SettingsStore.MODE_INJECTIONS to "x".repeat(100),
                SettingsStore.TITLE_PROMPT to "kept",
            )
        )
        val store = SettingsStore(disk, memoryScope, recordError)

        // 超过上限的字段即使也解码不了，也不在这里出现
        assertEquals(
            listOf(SettingsStore.LOREBOOKS.name),
            store.undecodableStoredFieldsFlow(maxChars = 50).first(),
        )
    }

    @Test
    fun `resetting all settings after a load failure recovers with defaults`() = runBlocking {
        val disk = MemoryDataStore(brokenLorebooks())
        val store = SettingsStore(disk, memoryScope, recordError)
        store.loadFailure.first { it != null }

        store.resetAllStoredFields()

        assertNull(store.loadFailure.value)
        val settings = store.awaitLoaded()
        assertEquals(emptyList<Lorebook>(), settings.lorebooks)
        assertTrue(settings.titlePrompt != "kept")
    }

    @Test
    fun `a failing reset after a load failure reports the error and keeps the failure`() = runBlocking {
        val disk = MemoryDataStore(brokenLorebooks()).apply { failWrites = true }
        val store = SettingsStore(disk, memoryScope, recordError)
        store.loadFailure.first { it != null }
        // load() 先发布失败再记日志，等读盘失败那条日志落下再清空，只留重置自己的那条
        while (loggedErrors.isEmpty()) delay(1)
        loggedErrors.clear()

        // 安全模式靠这个异常给出提示，不能吞掉，也不能把失败状态清掉；store 自己记一次日志
        val error = runCatching { store.resetAllStoredFields() }.exceptionOrNull()

        assertTrue(error is IOException)
        // await 抛出的是协程恢复调用栈时复制出的异常，不是同一个实例，按类型比
        assertTrue(loggedErrors.single() is IOException)
        assertNotNull(store.loadFailure.value)
        assertTrue(store.settingsFlow.value.init)
    }

    @Test
    fun `a reset finishes and clears the load failure even if its caller is cancelled`() = runBlocking {
        val disk = MemoryDataStore(brokenLorebooks())
        val store = SettingsStore(disk, memoryScope, recordError)
        store.loadFailure.first { it != null }
        val gate = CompletableDeferred<Unit>()
        disk.writeGate = gate

        // 和安全模式里点了重置后马上返回一样：页面的作用域在写盘途中被取消
        val caller = launch(Dispatchers.Default) { store.resetAllStoredFields() }
        disk.writeStarted.await()
        caller.cancelAndJoin()
        gate.complete(Unit)

        store.loadFailure.first { it == null }
        assertEquals(emptyList<Lorebook>(), store.awaitLoaded().lorebooks)
    }

    @Test
    fun `overlapping resets end with the result of the last one`() = runBlocking {
        val disk = MemoryDataStore(
            preferencesOf(
                SettingsStore.LOREBOOKS to "not json",
                SettingsStore.MODE_INJECTIONS to "not json",
                SettingsStore.TITLE_PROMPT to "kept",
            )
        )
        val store = SettingsStore(disk, memoryScope, recordError)
        store.loadFailure.first { it != null }

        // 安全模式重建后又点了一次清除：两次重置同时进行，只清掉一个字段的那次重读仍会失败
        listOf(SettingsStore.LOREBOOKS, SettingsStore.MODE_INJECTIONS).map { key ->
            launch(Dispatchers.Default) { runCatching { store.resetStoredField(key.name) } }
        }.joinAll()

        assertNull(store.loadFailure.value)
        assertEquals("kept", store.awaitLoaded().titlePrompt)
    }

    private fun brokenLorebooks() = preferencesOf(
        SettingsStore.LOREBOOKS to "not json",
        SettingsStore.TITLE_PROMPT to "kept",
    )

    @Test
    fun `typing faster than the disk can write loses no keystroke`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "") }
        opened.disk.writeDelayMillis = 20

        val typing = "hello world".map { char ->
            // 和输入框一样：在当前显示的值后面追加，不等上一次写盘
            val shown = store.settingsFlow.value.titlePrompt
            launch(start = CoroutineStart.UNDISPATCHED) {
                store.update { it.copy(titlePrompt = shown + char) }
            }.also { delay(5) }
        }
        typing.joinAll()

        assertEquals("hello world", store.settingsFlow.value.titlePrompt)
        assertEquals("hello world", reopened().titlePrompt)
    }

    @Test
    fun `resetting an oversized stored field shrinks it on disk and keeps the rest`() = runBlocking {
        val store = open().store
        val big = Lorebook(name = "big", description = "x".repeat(200_000))
        store.update { it.copy(lorebooks = listOf(big), titlePrompt = "kept") }
        val (key, chars) = store.largeStoredFieldsFlow(minChars = 100_000).first().single()
        assertEquals(SettingsStore.LOREBOOKS.name, key)
        assertTrue(chars >= 200_000)

        // 和安全模式一样：重启后的第一次写入就是清理
        val restarted = open().store
        restarted.resetStoredField(key)

        assertEquals(emptyList<Lorebook>(), restarted.settingsFlow.value.lorebooks)
        assertEquals(emptyList<Pair<String, Int>>(), restarted.largeStoredFieldsFlow(minChars = 100_000).first())
        val reloaded = reopened()
        assertEquals(emptyList<Lorebook>(), reloaded.lorebooks)
        assertEquals("kept", reloaded.titlePrompt)
    }

    @Test
    fun `concurrent updates are all applied`() = runBlocking {
        val store = open().store
        store.update { it.copy(webServerPort = 0) }

        (1..8).map {
            launch(Dispatchers.Default) {
                repeat(50) { store.update { it.copy(webServerPort = it.webServerPort + 1) } }
            }
        }.joinAll()

        assertEquals(400, store.settingsFlow.value.webServerPort)
        assertEquals(400, reopened().webServerPort)
    }

    @Test
    fun `changes made during a slow write are flushed in a single write`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        val first = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = 9001) } }
        while (opened.disk.writes.get() == 0) delay(1)
        val rest = (9002..9050).map { port ->
            launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(webServerPort = port) } }
        }
        gate.complete(Unit)
        (rest + first).joinAll()

        assertEquals(2, opened.disk.writes.get())
        assertEquals(9050, store.settingsFlow.value.webServerPort)
        assertEquals(9050, reopened().webServerPort)
    }

    @Test
    fun `fields that did not change are not rewritten`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.update { it.copy(titlePrompt = "first") }
        // 绕过 store 直接改盘上的值：之后的写入如果把没变的字段也重写一遍，它就会被内存里的值盖回去
        opened.disk.edit { it[SettingsStore.OCR_PROMPT] = "on disk" }

        store.update { it.copy(titlePrompt = "second") }

        val stored = opened.disk.data.first()
        assertEquals("second", stored[SettingsStore.TITLE_PROMPT])
        assertEquals("on disk", stored[SettingsStore.OCR_PROMPT])
    }

    @Test
    fun `values repaired while loading are written back by the next update`() = runBlocking {
        // 盘上留着一个越界的下标，读盘时会被收回 0。它必须跟着下一次写入落盘，
        // 否则以后搜索服务变多、这个下标重新落在范围内时，重启后选中的服务会悄悄变掉
        open().disk.edit { it[SettingsStore.SEARCH_SELECTED] = 3 }
        val opened = open()
        val store = opened.store
        assertEquals(0, store.awaitLoaded().searchServiceSelected)

        store.update { it.copy(titlePrompt = "anything") }

        assertEquals(0, opened.disk.data.first()[SettingsStore.SEARCH_SELECTED])
    }

    @Test
    fun `objects that an update did not touch keep their identity`() = runBlocking {
        val store = open().store
        val before = store.awaitLoaded()

        store.update { it.copy(titlePrompt = "anything") }

        val after = store.settingsFlow.value
        assertSame(before.providers, after.providers)
        assertSame(before.assistants, after.assistants)
    }

    @Test
    fun `update issued before settings are loaded is applied on top of the stored settings`() = runBlocking {
        open().store.update { it.copy(titlePrompt = "custom") }

        val gate = CompletableDeferred<Unit>()
        val store = open(loadGate = gate).store
        val assistantId = DEFAULT_ASSISTANTS.last().id
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.selectAssistant(assistantId) }
        val loadedBeforeGate = !store.settingsFlow.value.init
        gate.complete(Unit)
        update.join()

        assertFalse(loadedBeforeGate)
        assertEquals("custom", store.settingsFlow.value.titlePrompt)
        assertEquals(assistantId, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals("custom", stored.titlePrompt)
        assertEquals(assistantId, stored.assistantId)
    }

    @Test
    fun `first launch offers the built-in mode injection until the user removes it`() = runBlocking {
        val store = open().store
        assertEquals(DEFAULT_MODE_INJECTIONS, store.awaitLoaded().modeInjections)

        store.update { it.copy(modeInjections = emptyList()) }

        assertEquals(emptyList<Any>(), reopened().modeInjections)
    }

    @Test
    fun `a deleted built-in assistant stays deleted and the selection moves to a remaining one`() = runBlocking {
        val store = open().store
        val (removed, kept) = DEFAULT_ASSISTANTS
        store.awaitLoaded()
        store.selectAssistant(removed.id)

        store.update { settings -> settings.copy(assistants = settings.assistants.filter { it.id != removed.id }) }

        assertEquals(kept.id, store.settingsFlow.value.assistantId)
        val stored = reopened()
        assertEquals(listOf(kept.id), stored.assistants.map { it.id })
        assertEquals(kept.id, stored.assistantId)
    }

    @Test
    fun `removing every assistant brings back the built-in ones`() = runBlocking {
        val store = open().store
        store.awaitLoaded()

        store.update { it.copy(assistants = emptyList()) }

        assertEquals(DEFAULT_ASSISTANTS.map { it.id }, store.settingsFlow.value.assistants.map { it.id })
    }

    @Test
    fun `settings are normalized as soon as they are updated`() = runBlocking {
        val store = open().store

        store.update {
            it.copy(providers = emptyList(), favoriteModels = listOf(Uuid.random()), searchServiceSelected = 5)
        }

        val settings = store.settingsFlow.value
        assertEquals(DEFAULT_PROVIDERS.map { it.id }, settings.providers.map { it.id })
        assertEquals(emptyList<Uuid>(), settings.favoriteModels)
        assertEquals(0, settings.searchServiceSelected)
    }

    @Test
    fun `change is still written when its caller is cancelled`() = runBlocking {
        val opened = open()
        val store = opened.store
        store.awaitLoaded()
        val gate = CompletableDeferred<Unit>()
        opened.disk.writeGate = gate

        // 页面关闭时 viewModelScope 里还没写完的修改
        val update = launch(start = CoroutineStart.UNDISPATCHED) { store.update { it.copy(titlePrompt = "kept") } }
        update.cancel()
        gate.complete(Unit)
        update.join()

        assertEquals("kept", reopened().titlePrompt)
    }
}

private class OpenedStore(
    file: File,
    loadGate: CompletableDeferred<Unit>?,
    backgroundErrors: CoroutineExceptionHandler,
    logError: (String, Throwable) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + backgroundErrors)
    val disk = GatedDataStore(PreferenceDataStoreFactory.create(scope = scope) { file }, loadGate)
    val store = SettingsStore(disk, scope, logError)

    suspend fun close() = scope.coroutineContext.job.cancelAndJoin()
}

// 可以卡住或拖慢读写的磁盘，用来确定地制造「内存已经改了、盘还没写完」的时刻
private class GatedDataStore(
    private val delegate: DataStore<Preferences>,
    private val loadGate: CompletableDeferred<Unit>?,
) : DataStore<Preferences> {
    val writes = AtomicInteger()

    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null

    @Volatile
    var writeDelayMillis = 0L

    override val data: Flow<Preferences> = flow {
        loadGate?.await()
        emitAll(delegate.data)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
        writes.incrementAndGet()
        writeGate?.await()
        delay(writeDelayMillis)
        return delegate.updateData(transform)
    }
}

private class MemoryDataStore(
    initial: Preferences,
    private val loadGate: CompletableDeferred<Unit>? = null,
) : DataStore<Preferences> {
    private val state = MutableStateFlow(initial)
    private val lock = Mutex()

    @Volatile
    var failWrites = false

    @Volatile
    var writeGate: CompletableDeferred<Unit>? = null
    val writeStarted = CompletableDeferred<Unit>()

    override val data: Flow<Preferences> = flow {
        loadGate?.await()
        emitAll(state)
    }

    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
        lock.withLock {
            if (failWrites) throw IOException("disk is read-only")
            writeStarted.complete(Unit)
            writeGate?.await()
            transform(state.value).also { state.value = it }
        }
}
