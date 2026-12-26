package com.x.data

import com.x.core.ModuleLogEntry
import com.x.core.XLogHistory
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 跨进程共享的模块日志异步写入器。 */
internal object ModuleLogStore : XLogHistory {

    private const val BATCH_SIZE = 64
    private const val MAX_PENDING = 4096

    private val queue = ConcurrentLinkedQueue<ModuleLogEntry>()
    private val pending = AtomicInteger()
    private val draining = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "X-Log").apply { isDaemon = true }
    }

    override fun record(entry: ModuleLogEntry) {
        if (pending.incrementAndGet() > MAX_PENDING) {
            pending.decrementAndGet()
            return
        }
        queue.offer(entry)
        if (draining.compareAndSet(false, true)) {
            try {
                executor.execute(::drain)
            } catch (_: Throwable) {
                draining.set(false)
            }
        }
    }

    private fun drain() {
        while (true) {
            val batch = ArrayList<ModuleLogEntry>(BATCH_SIZE)
            while (batch.size < BATCH_SIZE) {
                val next = queue.poll() ?: break
                pending.decrementAndGet()
                batch.add(next)
            }
            if (batch.isEmpty()) {
                draining.set(false)
                if (queue.isEmpty() || !draining.compareAndSet(false, true)) return
                continue
            }
            writeBatch(batch)
        }
    }

    private fun writeBatch(batch: List<ModuleLogEntry>) {
        if (XDataStore.appendModuleLogs(batch)) return
        if (!XDataStore.isOpen()) return
        try {
            Thread.sleep(30L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return
        }
        XDataStore.appendModuleLogs(batch)
    }

    /** 清空全部进程的模块日志。 */
    fun clearLogs(): Int = XDataStore.clearModuleLogs()
}
