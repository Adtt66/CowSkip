package com.sheepskip.app.ai

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class AiQueueFull : Exception("AI queue capacity or input budget exceeded")
enum class AiTaskPhase { Queued, Running, Completed, Failed, Cancelled }

class AiRequestTask private constructor(
    val id: Long,
    private val result: CompletableDeferred<AiReply>,
    val phase: StateFlow<AiTaskPhase>,
    private val cancelTask: () -> Unit,
) {
    fun cancel() = cancelTask()

    /** Cancelling a waiting caller cancels its queued/running request as well. */
    suspend fun await(): AiReply = try {
        result.await()
    } catch (e: CancellationException) {
        cancel()
        throw e
    }

    companion object {
        fun create(id: Long, result: CompletableDeferred<AiReply>, phase: StateFlow<AiTaskPhase>, cancel: () -> Unit) =
            AiRequestTask(id, result, phase, cancel)
    }
}

/** Serial, lifecycle-owned queue; bounds include the active request. No persistent history or secrets. */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
class AiRequestQueue(
    scope: CoroutineScope,
    private val capacity: Int = 8,
    private val maxInputBytes: Long = 4L * 1024 * 1024,
    private val process: suspend (AiTextRequest) -> AiReply,
) : AutoCloseable {
    private class Entry(val id: Long, val request: AiTextRequest) {
        val result = CompletableDeferred<AiReply>()
        val phase = MutableStateFlow(AiTaskPhase.Queued)
        var job: Job? = null
    }

    private val lock = Any()
    private val pending = ArrayDeque<Entry>()
    private val entries = mutableMapOf<Long, Entry>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val workerScope = CoroutineScope(scope.coroutineContext + owner)
    private var nextId = 0L
    private var bytes = 0L
    private var closed = false
    private val pendingCountState = MutableStateFlow(0)
    val pendingCount: StateFlow<Int> = pendingCountState
    private val inputBytesState = MutableStateFlow(0L)
    val inputBytes: StateFlow<Long> = inputBytesState

    init {
        require(capacity > 0 && maxInputBytes > 0)
        owner.invokeOnCompletion { close() }
        workerScope.launch {
            try {
                for (ignored in wake) {
                    while (true) {
                        val entry = synchronized(lock) {
                            pending.removeFirstOrNull()?.also { current ->
                                current.phase.value = AiTaskPhase.Running
                                // Enter try/finally even if cancelled before its first dispatch.
                                current.job = workerScope.launch(start = CoroutineStart.ATOMIC) {
                                    try {
                                        currentCoroutineContext().ensureActive()
                                        val reply = process(current.request)
                                        currentCoroutineContext().ensureActive()
                                        synchronized(lock) {
                                            if (current.result.complete(reply)) current.phase.value = AiTaskPhase.Completed
                                        }
                                    } catch (e: CancellationException) {
                                        current.result.cancel(e)
                                        current.phase.value = AiTaskPhase.Cancelled
                                    } catch (e: Exception) {
                                        synchronized(lock) {
                                            if (current.result.completeExceptionally(e)) current.phase.value = AiTaskPhase.Failed
                                        }
                                    } finally {
                                        synchronized(lock) { release(current) }
                                    }
                                }
                            }
                        } ?: break
                        entry.job!!.join()
                    }
                }
            } finally {
                close()
            }
        }
    }

    fun submit(request: AiTextRequest): AiRequestTask = synchronized(lock) {
        check(!closed && owner.isActive) { "AI queue is closed" }
        if (entries.size >= capacity || request.byteSize > maxInputBytes - bytes) throw AiQueueFull()
        val entry = Entry(++nextId, request)
        entries[entry.id] = entry
        pending.addLast(entry)
        bytes += request.byteSize
        updateCounts()
        wake.trySend(Unit)
        val id = entry.id
        AiRequestTask.create(id, entry.result, entry.phase) { cancel(id) }
    }

    private fun cancel(id: Long) = synchronized(lock) {
        val entry = entries[id] ?: return@synchronized
        if (entry.result.isCompleted) return@synchronized
        entry.result.cancel()
        entry.phase.value = AiTaskPhase.Cancelled
        if (entry.job == null) {
            pending.remove(entry)
            release(entry)
        } else {
            entry.job!!.cancel()
        }
    }

    private fun release(entry: Entry) {
        if (entries.remove(entry.id) != null) bytes -= entry.request.byteSize
        updateCounts()
    }

    private fun updateCounts() {
        pendingCountState.value = entries.size
        inputBytesState.value = bytes
    }

    override fun close() = synchronized(lock) {
        if (closed) return@synchronized
        closed = true
        entries.values.forEach {
            it.phase.value = AiTaskPhase.Cancelled
            it.result.cancel()
            it.job?.cancel()
        }
        entries.clear()
        pending.clear()
        bytes = 0
        updateCounts()
        wake.cancel()
        owner.cancel()
    }
}
