package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.ai.agent.AgentFinishReason
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.cancelInterruptedTools
import me.rerere.rikkahub.data.model.isAwaitingToolApproval
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

private const val TAG = "ConversationSession"
private const val IDLE_TIMEOUT_MS = 5_000L

/** 会话的持久化，由 ChatService 实现 */
interface ConversationStore {
    /**
     * 落库前对会话的补全（比如把助手配置固定到会话上），结果同样写回内存。
     * 返回的变换在最新状态上原子执行，不能挂起。
     */
    suspend fun prepareWrite(): (Conversation) -> Conversation

    /**
     * 落库并返回实际写入的内容；抛出异常时必须是没有写入。
     * [previous] 是上次落库或加载时的状态，从未落库的新会话为 null。
     * 写入时可以把 part 换成存储用的形式（比如 data: 图片转存成本地文件），只能在同一条消息里一对一替换，
     * 会话据此把内存里的这些 part 也换掉，之后内存和数据库一致，不会每次落库都重新转换
     */
    suspend fun write(previous: Conversation?, current: Conversation): Conversation
}

/**
 * 一个会话在内存中的状态，加载之后它就是唯一的权威：所有修改都在最新状态上做变换，
 * 落库时写入内存此刻的内容，不接受外部传入的整份快照，数据库里的旧版本也不会再读回来覆盖内存。
 */
class ConversationSession(
    val id: Uuid,
    initial: Conversation,
    private val scope: CoroutineScope,
    private val store: ConversationStore,
    private val onIdle: (Uuid) -> Unit,
    private val onGenerationFinished: (Uuid, Throwable?) -> Unit = { _, _ -> },
) {
    // 会话状态
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<Conversation> = _state.asStateFlow()
    private val initializationMutex = Mutex()
    private val writeMutex = Mutex()

    @Volatile
    var isInitialized = false
        private set

    // 上次落库、加载或新建时的状态，内存还是这个实例就说明没有要落库的修改；只在 writeMutex 内修改
    private var lastWritten: Conversation = initial

    @Volatile
    var existsInDatabase = false
        private set

    // 每次 [replace] 加一：跨挂起点的操作据此发现会话已经被删除或整条换掉，不再把结果写进去
    @Volatile
    var incarnation = 0
        private set

    val inbox = ConversationInbox()

    /**
     * 页面切换和 SSE 重连只加载一次。[load] 返回 null 表示数据库里没有这个会话，改用 [create] 新建。
     * 加载完成前会话不接受修改，所以不会出现加载结果覆盖新内容的情况。
     */
    suspend fun initialize(
        load: suspend () -> Conversation?,
        create: suspend () -> Conversation = { throw IllegalStateException("Conversation $id not found") },
    ) {
        initializationMutex.withLock {
            if (isInitialized) return
            val loaded = load()
            val conversation = loaded ?: create()
            require(conversation.id == id)
            writeMutex.withLock {
                lastWritten = conversation
                existsInDatabase = loaded != null
            }
            synchronized(this) {
                _state.value = conversation
                isInitialized = true
            }
        }
    }

    /** 在最新状态上修改会话，只改内存；需要落库时之后调用 [flush] */
    fun update(transform: (Conversation) -> Conversation): Conversation = checkNotNull(tryUpdate(transform))

    /** 同 [update]，[transform] 返回 null 表示没什么可改的，这时不修改并返回 null */
    @Synchronized
    fun tryUpdate(transform: (Conversation) -> Conversation?): Conversation? {
        check(isInitialized) { "Conversation $id is not loaded yet" }
        var updated = transform(_state.value) ?: return null
        require(updated.id == id)
        val current = turn
        if (current != null && current.ownedReplyIds.isNotEmpty()) {
            val continuation = getJob()?.takeIf { activeSlot?.owner === current.owner }
            val reply = current.currentReply(updated)
            if (reply == null || (continuation == null && reply.getTools().none { it.isPending })) {
                // A queued approval owns its replies, never the replacement branch or a compression job.
                current.cancelled = true
                turn = null
                updated = current.cancelTools(updated)
                _state.value = updated
                current.owner.reply?.cancel()
                continuation?.cancel()
                return updated
            }
            if (current.cancelled) updated = current.cancelTools(updated)
        }
        _state.value = updated
        return updated
    }

    /**
     * 把内存此刻的状态落库。落库串行执行，每次都读取最新状态，后执行的一定带着更新的内容；
     * 和上次落库相比没有修改，或者是还没内容的新会话时不写。
     */
    suspend fun flush(): Conversation {
        if (!isInitialized) return state.value
        return writeMutex.withLock {
            val latest = state.value
            if (latest === lastWritten) return@withLock latest
            // 还没内容的新会话不落库，也不能提前固定配置：会话开始前聊天页的修改要写回助手
            if (!existsInDatabase && latest.title.isBlank() && latest.messageNodes.isEmpty()) {
                return@withLock latest
            }
            val current = update(store.prepareWrite())
            // 写库和把写入结果换进内存一旦开始就执行到底，调用方取消也不会停在写了库、内存还是旧状态的中间
            withContext(NonCancellable) {
                val stored = store.write(previous = lastWritten.takeIf { existsInDatabase }, current = current)
                adoptStored(written = current, stored = stored)
                lastWritten = stored
                existsInDatabase = true
                stored
            }
        }
    }

    // 落库期间会话可能又被修改（比如还在流式生成），这时只按消息 id 换掉写入时转换过的 part
    private fun adoptStored(written: Conversation, stored: Conversation) {
        if (stored === written) return
        synchronized(this) {
            val latest = _state.value
            _state.value = if (latest === written) stored else latest.withStoredParts(written, stored)
        }
    }

    /**
     * 只修改还没落库的新会话，只改内存，首次落库时一并写入；会话已经落库时不修改，返回 false。
     * 在 [flush] 的锁内判断，不会和首次落库交错
     */
    internal suspend fun updateDraft(transform: (Conversation) -> Conversation): Boolean {
        return writeMutex.withLock {
            if (existsInDatabase) return@withLock false
            update(transform)
            true
        }
    }

    /**
     * 只更新部分列的元数据：改内存，再按列落库，不重写消息节点。
     * 修改和落库都在 [flush] 的锁内进行，落库的先后与内存修改的先后一致。
     *
     * @param expectedIncarnation 跨挂起点的操作在开始时记下的 [incarnation]。[replace] 在同一把锁内递增它，
     * 所以在锁内比较才可靠：会话在这期间被删除或整条换掉时不写入，返回 false
     */
    internal suspend fun updateMetadata(
        transform: (Conversation) -> Conversation,
        persist: suspend (Conversation) -> Unit,
        expectedIncarnation: Int = incarnation,
    ): Boolean {
        return writeMutex.withLock {
            if (incarnation != expectedIncarnation) return@withLock false
            val (before, updated) = synchronized(this) {
                val before = _state.value
                before to update(transform)
            }
            persist(updated)
            // 改之前内存和数据库一致，按列写完两边又一致了，回收时不必整份重写；
            // 之后如果又有别的修改，内存已经不是 updated 这个实例，仍然算作没落库
            if (existsInDatabase && lastWritten === before) lastWritten = updated
            true
        }
    }

    /**
     * 整条替换会话（删除、撤销删除）：先停止并等待所有任务，在锁内改写数据库，再把内存换成与之一致的状态。
     * 页面和 SSE 仍然持有同一个会话对象，直接看到新状态，引用计数也不受影响。
     *
     * @param write 改写数据库；参数是替换前的内存状态，会话还没加载时为 null
     */
    internal suspend fun replace(
        conversation: Conversation,
        existsInDatabase: Boolean,
        write: suspend (previous: Conversation?) -> Unit,
    ) {
        require(conversation.id == id)
        cancelJobs().forEach { it.join() }
        // 正在进行的加载结束后才替换，否则加载结果会盖掉替换后的状态
        initializationMutex.withLock {
            writeMutex.withLock {
                write(state.value.takeIf { isInitialized })
                synchronized(this) {
                    _state.value = conversation
                    isInitialized = true
                    incarnation++
                }
                lastWritten = conversation
                this.existsInDatabase = existsInDatabase
            }
        }
        processingStatus.value = null
        replyMessageId.value = null
        generationStartedAt.value = null
    }

    // 失败和取消也必须保存已收到的内容，且保存完成前不能释放生成任务。
    suspend fun finishGeneration(): Conversation = withContext(NonCancellable) {
        update { current ->
            current.copy(
                messageNodes = current.messageNodes.map { node ->
                    node.copy(messages = node.messages.map { it.finishReasoning() })
                },
                updateAt = Instant.now(),
            )
        }
        flush()
    }

    // 从队列取出到写入会话历史之间，附件仍需作为有效引用保留。
    @Volatile
    @set:Synchronized
    var submittingMessage: QueuedMessage? = null

    /** MOD r14: 这一轮来自早安简报通知；完成后据此附带语音和偶尔的日常照片 */
    @Volatile
    var pendingMorningCompanion: Boolean = false
        internal set

    // 原子引用计数
    private val refCount = AtomicInteger(0)

    // 处理状态（如 OCR 识别中）
    val processingStatus = MutableStateFlow<String?>(null)

    // 最近一轮正在写的助手消息，这一轮还没有输出时为空。重新生成较早的消息时它不在会话末尾，
    // 生成期间那个节点还可能被切到别的分支，只能按 id 找
    val replyMessageId = MutableStateFlow<Uuid?>(null)

    // 最近一次生成任务开始的时间，用来认出这一轮报的错。在任务启动前同步记下，任务里报的错不会早于它
    val generationStartedAt = MutableStateFlow<Long?>(null)

    // 生成任务（内聚在 session 中）
    private val _generationJob = MutableStateFlow<Job?>(null)

    // A checkpoint starts a new reply, not a new turn. Keep ownership until the last save drains.
    private class AssistantTurn(val owner: QueuedMessage) {
        val ownedReplyIds = linkedSetOf<Uuid>()
        var cancelled = false

        fun currentReply(conversation: Conversation): UIMessage? {
            val expected = ownedReplyIds.iterator()
            var latest: UIMessage? = null
            for (reply in conversation.voiceTurnReplies(owner.id)) {
                if (!expected.hasNext() || expected.next() != reply.id) return null
                latest = reply
            }
            return if (expected.hasNext()) null else latest
        }

        fun cancelTools(current: Conversation): Conversation = ownedReplyIds.fold(current) { conversation, id ->
            conversation.editApprovalReply(id, Conversation::cancelInterruptedTools) ?: conversation
        }
    }

    @Volatile
    private var turn: AssistantTurn? = null
    internal val assistantTurn: QueuedMessage? get() = turn?.owner

    private val awaitingAssistantTurn: QueuedMessage?
        get() = assistantTurn?.takeUnless { activeSlot?.owner === it }

    // Both the suspended waiter and the never-started job must use the same ownership decision.
    internal fun sharesCancellationWith(owner: QueuedMessage?): Boolean = owner == null || activeSlot?.owner === owner

    // Bind before emitting state: an approval can arrive while the publisher is still saving.
    @Synchronized
    internal fun publishReply(job: Job, nodeId: Uuid, message: UIMessage) {
        val owner = activeJobs[job]?.owner
        if (owner != null) {
            // A final stream flush must not recreate a deleted reply or replace a different branch.
            val current = turn?.takeIf { it.owner === owner } ?: return
            if (!message.isNoticeOnly) current.ownedReplyIds.add(message.id)
        }
        update { it.upsertMessage(nodeId, message) }
        replyMessageId.value = message.id
    }

    // Dispatch and approval coroutines capture the original immutable message. The live
    // slot, not that snapshot, determines where their results go once the assistant leaves.
    @Synchronized
    internal fun isHandedOff(message: QueuedMessage): Boolean = message.assistantOwned &&
        activeJobs.values.any { it.turnId == message.id && it.owner == null }

    // ChatPage approvals no longer carry an owner after a handoff, including partial decisions.
    private var handedOffVoiceApprovalActive = false

    // Approval and compression jobs can outlive the overlay owner and the voice reply waiter.
    internal data class AssistantInput(val id: Uuid, val spokenVoice: Boolean)

    private val queuedInputs = mutableMapOf<Uuid, AssistantInput>()
    private var activeInput: AssistantInput? = null

    @Synchronized
    internal fun assistantInputFor(history: List<UIMessage>): AssistantInput? = activeInput?.takeIf { input ->
        history.lastOrNull { it.isVoiceTurnInput }?.id == input.id
    }

    @Synchronized
    internal fun consumeHandedOffVoiceDelivery(message: QueuedMessage?, result: TurnResult?): Boolean {
        val fromHandoff = if (message == null) {
            handedOffVoiceApprovalActive
        } else {
            message.handedOffFromVoice || isHandedOff(message)
        }
        if (fromHandoff) {
            handedOffVoiceApprovalActive = when (result) {
                is TurnResult.Finished -> result.reason is AgentFinishReason.AwaitingApproval
                is TurnResult.Failed -> false
                null -> state.value.isAwaitingToolApproval
            }
        }
        return fromHandoff
    }

    @Synchronized
    internal fun canResumeAssistantTurn(owner: QueuedMessage): Boolean =
        isHandedOff(owner) || (assistantTurn === owner && turn?.cancelled == false &&
            activeJobs.none { (job, slot) -> slot.owner === owner && job.isCancelled })

    @Synchronized
    internal fun bindAssistantApproval(owner: QueuedMessage, toolCallId: String): Uuid? {
        val reply = when {
            isHandedOff(owner) -> state.value.voiceTurnReplies(owner.id).lastOrNull()
            canResumeAssistantTurn(owner) -> turn?.currentReply(state.value)
            else -> null
        } ?: return null
        if (reply.getTools().none { it.toolCallId == toolCallId && it.isPending }) return null
        return reply.id
    }

    private class JobSlot(
        val turnId: Uuid?,
        var owner: QueuedMessage?,
        var activity: SessionActivity,
        // 助手自己的回合和在助手里批准的任务，助手离开时清掉
        var hideFromFloatingOverlay: Boolean,
        val startedAt: Long = System.currentTimeMillis(),
    )

    private val activeJobs = mutableMapOf<Job, JobSlot>()
    private val activeSlot get() = getJob()?.let(activeJobs::get)
    val generationJob: StateFlow<Job?> = _generationJob.asStateFlow()
    private val _backgroundTrackableJob = MutableStateFlow<Job?>(null)
    val backgroundTrackableJob: StateFlow<Job?> = _backgroundTrackableJob.asStateFlow()

    // 能不能在悬浮窗显示跟着具体的任务走，恢复保留下来的任务时也一样
    private fun publishJob(job: Job?) {
        _generationJob.value = job
        _backgroundTrackableJob.value = job?.takeUnless { activeJobs.getValue(it).hideFromFloatingOverlay }
    }

    val isGenerating: Boolean get() = _generationJob.value?.isActive == true

    // 任务槽里的任务在做什么；槽空着时是 null。界面靠它区分生成回复和压缩上下文
    private val _activity = MutableStateFlow<SessionActivity?>(null)
    val activity: StateFlow<SessionActivity?> = _activity.asStateFlow()

    // MOD r18: 插话接收入口。生成期间开启；压缩、终态收尾、取消后原子关闭，UI 与准入函数共读。
    private val _steerGateOpen = MutableStateFlow(false)
    val steerGateOpen: StateFlow<Boolean> = _steerGateOpen.asStateFlow()

    @Synchronized
    internal fun openSteerGate() {
        _steerGateOpen.value = true
    }

    @Synchronized
    internal fun closeSteerGate(): Boolean {
        val wasOpen = _steerGateOpen.value
        _steerGateOpen.value = false
        return wasOpen
    }

    /**
     * 能否自动开始下一轮（收件箱派发、自动压缩）：任务槽空着，且这一轮没有在等工具审批。
     * 压缩也占任务槽，所以压缩期间同样不会开始。
     */
    val canStartNextTurn: Boolean
        get() = _generationJob.value == null && !state.value.isAwaitingToolApproval

    // 自动压缩已经为哪条回复试过；压缩失败后不再为同一条回复反复重试
    @Volatile
    var autoCompressedReplyId: Uuid? = null

    val isInUse: Boolean
        get() = refCount.get() > 0 || _generationJob.value != null || assistantTurn != null ||
            inbox.state.value.items.isNotEmpty()

    // 空闲检查任务
    private var idleCheckJob: Job? = null

    internal fun acquire(): Int = refCount.incrementAndGet().also {
        cancelIdleCheck()
    }

    internal fun release(): Int = refCount.decrementAndGet().also {
        if (it <= 0) scheduleIdleCheck()
    }

    @Synchronized
    fun setJob(
        job: Job?,
        cancelPrevious: Boolean = true,
        activity: SessionActivity = SessionActivity.Generating,
        message: QueuedMessage? = null,
        hideFromFloatingOverlay: Boolean = false,
    ) {
        val previous = _generationJob.value
        val owner = message?.takeIf { it.assistantOwned }
        val chained = !cancelPrevious && sharesCancellationWith(owner)
        if (job != null) {
            if (cancelPrevious && activity == SessionActivity.Generating) {
                activeInput = message?.let { queuedInputs.remove(it.id) }
            }
            if (message != null && !message.handedOffFromVoice && !message.assistantOwned) {
                handedOffVoiceApprovalActive = false
            }
            val slot = JobSlot(
                message?.id, owner, activity,
                hideFromFloatingOverlay = owner != null || hideFromFloatingOverlay,
            )
            activeJobs[job] = slot
            generationStartedAt.value = slot.startedAt
        }
        // 先于任务槽更新，界面看到新任务时类型已经对了
        _activity.value = activity.takeIf { job != null }
        // 只有真正生成回复的任务接纳插话；压缩与任务槽清除都不接纳。
        _steerGateOpen.value = job != null && activity == SessionActivity.Generating
        val keepWaiting = activity == SessionActivity.Compressing && awaitingAssistantTurn != null
        if (!keepWaiting && assistantTurn !== owner) {
            cancelAssistantTurn()
            turn = owner?.let(::AssistantTurn)
        }
        publishJob(job)
        if (cancelPrevious) previous?.cancel()
        job?.invokeOnCompletion { cause ->
            synchronized(this) {
                activeJobs.remove(job)
                // Also propagate cancellation when a queued coroutine never entered its body.
                if (chained && cause is CancellationException) previous?.cancel()
                // A replaced job must not clear or advance its successor.
                if (_generationJob.value === job) {
                    // A withdrawn waiter can leave a publisher draining its save or a separate compression running.
                    val retained = if (!cancelPrevious && owner != null && cause is CancellationException) {
                        activeJobs.entries.lastOrNull { (other, slot) ->
                            if (slot.owner === owner) !other.isCompleted else other.isActive
                        }
                    } else null
                    _activity.value = retained?.value?.activity
                    if (retained != null) generationStartedAt.value = retained.value.startedAt
                    publishJob(retained?.key)
                    if (owner != null && assistantTurn === owner) {
                        val reply = checkNotNull(owner.reply)
                        // 等结果的一方可能早就失败了，这一轮有没有结束只看回复里还有没有待审批的工具
                        val waiting = turn?.currentReply(state.value)?.getTools().orEmpty().any { it.isPending }
                        when {
                            cause is CancellationException -> cancelAssistantTurn()
                            cause != null -> reply.completeExceptionally(cause)
                            !waiting -> reply.cancel()
                        }
                        if (!waiting && assistantTurn === owner && retained?.value?.owner !== owner) turn = null
                    }
                    if (retained == null) notifyGenerationFinished(cause)
                }
            }
        }
        job?.start()
    }

    private fun notifyGenerationFinished(cause: Throwable?) {
        onGenerationFinished(id, cause)
        if (refCount.get() <= 0) scheduleIdleCheck()
    }

    fun getJob(): Job? = _generationJob.value

    @Synchronized
    internal fun enqueueVoiceTurn(
        parts: List<UIMessagePart>,
        assistantOwned: Boolean = true,
        queueHint: QueueHint = QueueHint.NONE,
        spokenVoice: Boolean = true,
    ): VoiceTurnHandle {
        val reply = CompletableDeferred<String?>()
        val id = requireNotNull(
            inbox.enqueue(parts, reply = reply, assistantOwned = assistantOwned, queueHint = queueHint)
        )
        // Handoff clears ownership and the reply waiter but keeps the input ID.
        queuedInputs.keys.retainAll(inbox.state.value.messages.mapTo(hashSetOf()) { it.id })
        queuedInputs[id] = AssistantInput(id, spokenVoice)
        return VoiceTurnHandle(id, reply)
    }

    /**
     * 助手窗口结束或按下停止：撤回它排队的输入，取消正在跑或等审批的自有回合并撤销待审批的工具，
     * 普通任务不受影响；返回助手有没有东西可取消。派发在同一把锁里把输入从队列移进任务槽，不会漏掉
     */
    internal fun cancelFromAssistant(onWithdrawn: (QueuedMessage) -> Unit): Boolean {
        val (withdrawn, owner) = synchronized(this) {
            val withdrawn = inbox.removeAssistantMessages()
            val owner = assistantTurn
            if (owner != null) {
                val job = getJob()?.takeIf { activeSlot?.owner === owner }
                cancelAssistantTurn()
                if (job != null) job.cancel() else notifyGenerationFinished(CancellationException())
            }
            withdrawn to owner
        }
        withdrawn.forEach(onWithdrawn)
        return owner != null || withdrawn.isNotEmpty()
    }

    /**
     * 助手窗口离开：自己的回合不取消，移交给对话，待审批的工具也留着；
     * 正在跑的任务重新可以在悬浮窗显示
     */
    @Synchronized
    internal fun releaseAssistantOwnership() {
        inbox.handoffVoiceTurns()
        val owner = turn?.takeUnless { it.cancelled }?.owner
        if (owner != null) {
            submittingMessage?.takeIf { it.id == owner.id }?.let { submittingMessage = it.forFullChat() }
            handedOffVoiceApprovalActive = true
            turn = null
        }
        activeJobs.forEach { (job, slot) ->
            // 没有自己的回合时，处理的是在助手里批准的普通任务
            // 已经取消、还在收尾的任务维持原样，否则悬浮窗会显示一个刚停掉的任务
            if (job.isActive && slot.owner === owner) {
                slot.owner = null
                slot.hideFromFloatingOverlay = false
            }
        }
        publishJob(getJob())
        owner?.reply?.complete(null)
    }

    /** 占着任务槽的普通任务在做什么；助手自己的回合和已经取消的任务不算 */
    @get:Synchronized
    internal val ordinaryTask: SessionActivity?
        get() = activeSlot?.takeIf { it.owner == null && isGenerating }?.activity

    // Called under the job-slot lock. Revoke pending actions before a late approval can resume them.
    private fun cancelAssistantTurn() {
        val current = turn ?: return
        current.cancelled = true
        val before = state.value
        val updated = current.cancelTools(before)
        if (activeSlot?.owner !== current.owner) turn = null
        _state.value = updated
        current.owner.reply?.cancel()
        // A non-cancellable write may already hold an older snapshot. Flush behind it.
        if (updated !== before) scope.launch { flush() }
    }

    internal suspend fun syncAssistantSelection(syncGlobalAssistantSelection: Boolean, select: suspend (Uuid) -> Unit) {
        if (syncGlobalAssistantSelection) select(state.value.assistantId)
    }

    /** 占着任务槽的任务中途换了在做的事（生成回复的中途压缩上下文）；槽空着时不改 */
    @Synchronized
    fun setActivity(activity: SessionActivity) {
        val slot = activeSlot ?: return
        slot.activity = activity
        _activity.value = activity
        _steerGateOpen.value = activity == SessionActivity.Generating
    }

    @Synchronized
    fun cancelJobs(): List<Job> = activeJobs.keys.toList().also { jobs ->
        _steerGateOpen.value = false
        cancelAssistantTurn()
        // 移交出去的回合也停了，之后重新生成的回复不算语音回合
        handedOffVoiceApprovalActive = false
        activeInput = null
        // Cancel waiters first so a predecessor finishing cannot start the next approval.
        jobs.asReversed().forEach { it.cancel() }
    }

    private fun scheduleIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = scope.launch {
            delay(IDLE_TIMEOUT_MS)
            if (refCount.get() <= 0 && !isGenerating) {
                // 回收前把只改了内存的内容落库；落库失败就留在内存里，等下次释放引用或生成结束时再检查。
                // 还没落过库的会话不在这里新建：只打开过、没发过消息的新会话不该留下记录
                try {
                    if (existsInDatabase) flush()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to persist conversation $id before eviction", e)
                    return@launch
                }
                onIdle(id)
            }
        }
    }

    private fun cancelIdleCheck() {
        idleCheckJob?.cancel()
        idleCheckJob = null
    }

    @Synchronized
    fun cleanup() {
        _steerGateOpen.value = false
        publishJob(null)
        cancelJobs()
        idleCheckJob?.cancel()
        idleCheckJob = null
    }
}

/** Approval binds the selected reply. Cancellation must also reach an owned reply just switched away from. */
internal fun Conversation.editApprovalReply(replyId: Uuid, edit: (Conversation) -> Conversation?): Conversation? {
    val node = getMessageNodeByMessageId(replyId) ?: return null
    val reply = node.messages.first { it.id == replyId }
    val isolated = node.copy(messages = listOf(reply), selectIndex = 0)
    val edited = edit(copy(messageNodes = listOf(isolated))) ?: return null
    return upsertMessage(node.id, edited.messageNodes.single().currentMessage)
}

/** Notices and compression checkpoints use the user role but do not begin a new voice turn. */
internal val UIMessage.isVoiceTurnInput: Boolean
    get() = role == MessageRole.USER && !isNoticeOnly && !isContextCheckpoint

internal fun Conversation.voiceTurnReplies(turnId: Uuid): Sequence<UIMessage> = currentMessages.asSequence()
    .dropWhile { it.id != turnId }.drop(1)
    .takeWhile { !it.isVoiceTurnInput }
    .filter { it.role == MessageRole.ASSISTANT && !it.isNoticeOnly }

/**
 * 只用来等结果：成功时是这一条的回复文本，撤回或移交给对话时是 null，取消或生成失败时抛出。
 * 前一个任务失败或等审批时也会抛出，这一条仍在排队，之后可能照常运行
 */
internal class VoiceTurnHandle(val turnId: Uuid, val completion: Deferred<String?>)

/**
 * 把 [stored] 相对 [written] 换掉的 part 同样换进这个会话：按消息 id 找到同一条消息，替换内容相同的 part。
 * 这条消息在 [written] 之后被删掉时不处理
 */
internal fun Conversation.withStoredParts(written: Conversation, stored: Conversation): Conversation {
    val replacements = storedPartReplacements(written, stored)
    if (replacements.isEmpty()) return this
    return copy(
        messageNodes = messageNodes.map { node ->
            if (node.messages.none { it.id in replacements }) return@map node
            node.copy(
                messages = node.messages.map { message ->
                    val byPart = replacements[message.id] ?: return@map message
                    message.copy(parts = message.parts.map { byPart[it] ?: it })
                }
            )
        }
    )
}

private fun storedPartReplacements(
    written: Conversation,
    stored: Conversation,
): Map<Uuid, Map<UIMessagePart, UIMessagePart>> = buildMap {
    val writtenNodes = written.messageNodes.associateBy { it.id }
    stored.messageNodes.forEach { storedNode ->
        val writtenNode = writtenNodes[storedNode.id] ?: return@forEach
        if (writtenNode === storedNode) return@forEach
        val writtenMessages = writtenNode.messages.associateBy { it.id }
        storedNode.messages.forEach { storedMessage ->
            val writtenMessage = writtenMessages[storedMessage.id] ?: return@forEach
            if (writtenMessage.parts.size != storedMessage.parts.size) return@forEach
            val changed = writtenMessage.parts.zip(storedMessage.parts).filter { (before, after) -> before != after }
            if (changed.isNotEmpty()) put(storedMessage.id, changed.toMap())
        }
    }
}

/** Serialize approval saves without cancelling earlier decisions; stopping cancels the whole chain. */
/** 会话任务槽里的任务类型 */
enum class SessionActivity {
    /** 生成回复：发送、重新生成、审批后继续 */
    Generating,

    /** 压缩上下文：手动或自动 */
    Compressing,
}

/** Only approvals in the same chain share cancellation. A foreign job is a wait barrier. */
internal suspend fun afterPreviousGeneration(
    previous: Job?,
    cancelOnStop: Boolean = true,
    block: suspend () -> Unit,
) {
    try {
        previous?.join()
        block()
    } catch (e: CancellationException) {
        if (cancelOnStop) {
            previous?.cancel()
            withContext(NonCancellable) { previous?.join() }
        }
        throw e
    }
}
