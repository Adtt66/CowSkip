package com.sheepskip.app.engine

import li.gkd.app.matching.input.MatchEventKey
import li.gkd.app.matching.input.MatchEventKind
import li.gkd.app.matching.input.MatchEventQueue

/** Owns service event clones until the engine consumes them; a pause invalidates taken batches too. */
internal class GkdServiceEventQueue<T : Any>(
    capacity: Int,
    private val key: (T) -> MatchEventKey,
    private val discard: (T) -> Unit,
    private val post: (Runnable) -> Boolean,
    private val consume: (T, () -> Boolean) -> Unit,
    private val onFailure: (Exception) -> Unit,
) {
    private class Entry<T>(val value: T, val epoch: Any)
    private val queue = MatchEventQueue<Entry<T>>(capacity, { key(it.value) }, { discard(it.value) })
    private var epoch = Any()
    private var closed = false
    private var posted = false

    /** Clone creation and admission share the pause lock, so an old clone cannot acquire a new epoch. */
    @Synchronized fun offer(accept: () -> Boolean = { true }, create: () -> T) {
        if (closed || !accept()) return
        queue.offer(Entry(create(), epoch))
        if (posted) return
        posted = true
        if (!post(Runnable { drain() })) {
            posted = false
            queue.clear()
        }
    }

    @Synchronized fun invalidate() {
        epoch = Any()
        queue.clear()
    }

    @Synchronized fun close() {
        closed = true
        invalidate()
    }

    @Synchronized private fun current(entry: Entry<T>) = !closed && epoch === entry.epoch

    private fun drain() {
        while (true) {
            val batch = synchronized(this) {
                val head = queue.firstOrNull()
                if (head == null) { posted = false; return }
                queue.takeBatch(head)
            }
            try {
                // Content duplicates may merge. State transitions and recording clicks may not.
                val selected = if (key(batch.last().value).kind == MatchEventKind.Content)
                    listOf(batch.last()) else batch
                for (entry in selected) {
                    if (!current(entry)) continue
                    try { consume(entry.value) { current(entry) } }
                    catch (error: Exception) { onFailure(error) }
                }
            } finally { batch.forEach { discard(it.value) } }
        }
    }
}
