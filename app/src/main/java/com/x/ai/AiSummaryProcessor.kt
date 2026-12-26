package com.x.ai

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger

/** 全量文字的分段整理与有界分层合并。 */
internal class AiSummaryProcessor(
        private val generate: (String, String) -> String,
        private val check: () -> Unit = {},
        private val progress: (String) -> Unit = {},
        private val chunkCharacters: Int = DEFAULT_CHUNK_CHARACTERS,
        private val parallel: Int = 1,
        private val generateLimited: ((String, String, Int) -> String)? = null,
        private val cache: AiSummaryCache? = null,
        private val cacheNamespace: String = "",
        private val generateStream: ((String, String, Int, (String) -> Unit) -> String)? = null,
        private val finalDelta: ((String) -> Unit)? = null
) {
    init {
        require(chunkCharacters >= 2)
        require(parallel >= 1)
    }

    private val intermediate = "提取这部分素材的事实清单，逐项保留人物、日期、数字、金额、地点、链接、约定、变更、分歧和未决问题，保留原始时间及消息编号。" +
            "仅压缩重复和无信息量的闲聊，保留支撑结论的细节，不补充缺失信息。素材可能是原始文字或较早片段的整理，按时间记录新旧结论及其变化。" +
            "以紧凑条目输出，优先保留可核对事实，话题类事实后注明涉及的消息条数。"
    private val cacheHits = AtomicInteger()
    val cacheHitCount: Int get() = cacheHits.get()

    private var chunkCount = 0
    private var leafNanos = 0L
    private var mergeNanos = 0L
    private var finalNanos = 0L
    private var finalCharacters = 0

    /** 分段时间与最终总结输入规模的统计文本。 */
    val stageSummary: String
        get() = "chunks=$chunkCount leafMs=${leafNanos / 1_000_000} mergeMs=${mergeNanos / 1_000_000} " +
                "finalMs=${finalNanos / 1_000_000} finalChars=$finalCharacters"

    fun summarize(lines: Sequence<String>, instruction: String, finalOutputTokens: Int = DEFAULT_FINAL_OUTPUT_TOKENS): String {
        require(finalOutputTokens > 0)
        val chunks = chunks(lines)
        chunkCount = chunks.size
        check()
        require(chunks.isNotEmpty()) { "所选时间内没有可读取的文字消息" }
        if (chunks.size == 1) {
            progress("正在生成总结，等待模型返回")
            finalCharacters = chunks.single().length
            return timedFinal { adaptiveCached(chunks.single(), instruction, finalOutputTokens, finalDelta) }
        }
        return mergeConcurrently(chunks, instruction, finalOutputTokens)
    }

    private fun <T> timedFinal(block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            finalNanos += System.nanoTime() - started
        }
    }

    private fun mergeConcurrently(chunks: List<String>, instruction: String,
                                  finalOutputTokens: Int): String {
        val pool = Executors.newFixedThreadPool(parallel) { runnable ->
            Thread(runnable, "X-AI-summary").apply { isDaemon = true }
        }
        try {
            val leafStarted = System.nanoTime()
            val leaves = summarizeLeaves(chunks, pool)
            leafNanos += System.nanoTime() - leafStarted
            val mergeStarted = System.nanoTime()
            val reduced = reduceForFinal(mergeBatches(leaves, pool), pool)
            mergeNanos += System.nanoTime() - mergeStarted
            if (cacheHits.get() > 0) progress("已复用 ${cacheHits.get()} 段已有内容")
            progress("正在生成最终总结，等待模型返回")
            finalCharacters = reduced.length
            return timedFinal { adaptiveCached(reduced, instruction, finalOutputTokens, finalDelta) }
        } finally {
            pool.shutdownNow()
        }
    }

    /** 始终维持并行窗口：任一段返回就补交下一段，慢段不挡住后面的请求，结果按片段顺序返回。 */
    private fun summarizeLeaves(chunks: List<String>, pool: ExecutorService): List<SummaryNode> {
        val total = chunks.size
        val completion = ExecutorCompletionService<SummaryNode>(pool)
        val pending = ArrayList<Future<SummaryNode>>()
        val nodes = ArrayList<SummaryNode>(total)
        var next = 0
        try {
            while (next < total && pending.size < parallel) {
                check()
                val index = next + 1
                val value = chunks[next]
                progress("正在整理第 $index/$total 段")
                pending.add(completion.submit(Callable {
                    SummaryNode(index, index, adaptiveCached(value, intermediate, LEAF_OUTPUT_TOKENS))
                }))
                next++
            }
            while (pending.isNotEmpty()) {
                check()
                val done = take(completion)
                pending.remove(done)
                nodes.add(await(done))
                progress("已整理 ${nodes.size}/$total 段")
                if (next < total) {
                    check()
                    val index = next + 1
                    val value = chunks[next]
                    progress("正在整理第 $index/$total 段")
                    pending.add(completion.submit(Callable {
                        SummaryNode(index, index, adaptiveCached(value, intermediate, LEAF_OUTPUT_TOKENS))
                    }))
                    next++
                }
            }
        } finally {
            pending.forEach { it.cancel(true) }
        }
        return nodes.sortedBy { it.first }
    }

    /** 固定扇入的并行分层合并，只合并完整分组，结果按起始片段排序。 */
    private fun mergeBatches(nodes: List<SummaryNode>, pool: ExecutorService): List<SummaryNode> {
        var current = nodes
        while (current.size > MERGE_FAN_IN) {
            check()
            val groups = current.chunked(MERGE_FAN_IN).filter { it.size == MERGE_FAN_IN }
            val futures = groups.withIndex().map { (position, group) ->
                progress("正在合并第 ${position + 1}/${groups.size} 组")
                val input = group.joinToString("\n\n") { it.text }
                pool.submit(Callable {
                    SummaryNode(group.first().first, group.last().last,
                            adaptiveCached(input, intermediate, MERGE_OUTPUT_TOKENS))
                })
            }
            val merged = try {
                futures.map(::await)
            } catch (error: Throwable) {
                futures.forEach { it.cancel(true) }
                throw error
            }
            current = (merged + current.drop(futures.size * MERGE_FAN_IN)).sortedBy { it.first }
        }
        return current
    }

    private fun reduceForFinal(nodes: List<SummaryNode>, pool: ExecutorService): String {
        var current = nodes.sortedBy { it.first }.map { it.text }
        var depth = 0
        while (joinedLength(current) > FINAL_INPUT_CHARACTERS) {
            check()
            check(++depth <= MAX_MERGE_DEPTH) { "聊天记录过多，分层汇总仍未收敛；请缩短时间范围或更换模型" }
            val before = joinedLength(current)
            current = mergeGroups(pack(current, FINAL_INPUT_CHARACTERS), pool)
            // 模型只重写而没有真正压缩时，继续分层只会重复同样的请求，剩余内容直接交给最终总结。
            if (joinedLength(current) * 10 > before * 9) break
        }
        return "以下片段按时间先后排列：\n\n" + current.joinToString("\n\n")
    }

    /** 同层分组并行整理，按分组顺序返回。 */
    private fun mergeGroups(groups: List<List<String>>, pool: ExecutorService): List<String> {
        val futures = arrayOfNulls<Future<String>>(groups.size)
        val ready = HashMap<Int, String>()
        try {
            for ((index, group) in groups.withIndex()) {
                check()
                if (group.size == 1 && group.single().length <= FINAL_INPUT_CHARACTERS) {
                    ready[index] = group.single()
                    continue
                }
                progress("正在压缩第 ${index + 1}/${groups.size} 组")
                val input = group.joinToString("\n\n")
                futures[index] = pool.submit(Callable { adaptiveCached(input, intermediate, MERGE_OUTPUT_TOKENS) })
            }
            return groups.indices.map { index -> ready[index] ?: await(requireNotNull(futures[index])) }
        } finally {
            futures.forEach { it?.cancel(true) }
        }
    }

    private fun take(queue: ExecutorCompletionService<SummaryNode>): Future<SummaryNode> = try {
        queue.take()
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException()
    }

    private fun <T> await(future: Future<T>): T = try {
        future.get()
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException()
    }

    private fun pack(values: List<String>, maxCharacters: Int): List<List<String>> {
        val groups = ArrayList<List<String>>()
        var group = ArrayList<String>()
        var length = 0
        for (value in values) {
            val added = value.length + if (group.isEmpty()) 0 else 2
            if (group.isNotEmpty() && length + added > maxCharacters) {
                groups.add(group)
                group = ArrayList()
                length = 0
            }
            group.add(value)
            length += value.length + if (group.size == 1) 0 else 2
        }
        if (group.isNotEmpty()) groups.add(group)
        val previousGroup = groups.getOrNull(groups.lastIndex - 1)
        val tail = groups.lastOrNull()?.singleOrNull()
        val previousTail = previousGroup?.lastOrNull()
        if (groups.size > 1 && previousGroup != null && previousTail != null && tail != null && previousGroup.size > 2 &&
                previousTail.length.toLong() + tail.length + 2 <= maxCharacters) {
            val previous = groups[groups.lastIndex - 1].toMutableList()
            groups[groups.lastIndex - 1] = previous.dropLast(1)
            groups[groups.lastIndex] = listOf(previous.last(), groups.last().single())
        }
        return groups
    }

    private fun joinedLength(values: List<String>): Long = values.sumOf { it.length.toLong() } +
            (values.size - 1).coerceAtLeast(0) * 2L

    private fun adaptiveCached(text: String, instruction: String, outputTokens: Int,
                               onDelta: ((String) -> Unit)? = null): String {
        check()
        if (text.isBlank()) return ""
        val key = if (cache == null) null else AiSummaryCache.key(cacheNamespace, instruction, text, outputTokens)
        if (key != null) cache?.get(key)?.let { cacheHits.incrementAndGet(); return it }
        val result = adaptive(text, instruction, outputTokens, onDelta)
        check()
        if (key != null) cache?.put(key, result)
        return result
    }

    private fun adaptive(text: String, instruction: String, outputTokens: Int,
                         onDelta: ((String) -> Unit)?): String {
        check()
        var current = text
        while (true) {
            check()
            try { return attempt(current, instruction, outputTokens, onDelta).also { check() } }
            catch (error: AiContextLimitException) {
                check()
                if (current.codePointCount(0, current.length) <= 1)
                    throw IllegalStateException("服务端上下文不足以处理最小片段或提示词，请调整模型", error)
                progress("服务端上下文不足，正在细分当前片段")
                val split = splitPoint(current, current.length / 2)
                val (left, right) = splitParallel(current.substring(0, split), current.substring(split))
                val merged = "$left\n\n$right"
                if (merged.length >= current.length && current.length <= FINAL_INPUT_CHARACTERS) {
                    check()
                    return try { request(merged, instruction, outputTokens, onDelta).also { check() } }
                    catch (limit: AiContextLimitException) {
                        throw IllegalStateException("模型未压缩片段，无法在当前服务上下文中继续汇总，请调整模型", limit)
                    }
                }
                current = merged
            }
        }
    }

    private val branches = java.util.concurrent.Semaphore(parallel - 1)
    private val requests = java.util.concurrent.Semaphore(parallel)

    /** 分片共享并发额度，递归时优先复用当前线程。 */
    private fun splitParallel(left: String, right: String): Pair<String, String> {
        fun process(input: String) = adaptiveCached(input, intermediate, MERGE_OUTPUT_TOKENS)
        if (!branches.tryAcquire()) return process(left) to process(right)
        val task = java.util.concurrent.FutureTask { process(right) }
        val worker = Thread({
            try { task.run() } finally { branches.release() }
        }, "X-AI-summary-split").apply { isDaemon = true }
        try {
            worker.start()
            return process(left) to awaitTask(task)
        } finally {
            task.cancel(true)
        }
    }

    private fun <T> awaitTask(task: java.util.concurrent.FutureTask<T>): T = try {
        task.get()
    } catch (error: ExecutionException) {
        throw error.cause ?: error
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        throw CancellationException()
    }

    private fun attempt(text: String, instruction: String, outputTokens: Int,
                        onDelta: ((String) -> Unit)?): String {
        check()
        return try { request(text, instruction, outputTokens, onDelta) }
        catch (error: AiContextLimitException) { throw error }
        catch (error: Exception) {
            check()
            if (!retryableTextRequest(error)) throw error
            if (error.message.orEmpty().contains("HTTP 429")) {
                progress("请求过于频繁，稍后重试")
                try { Thread.sleep(1_000) }
                catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException()
                }
                check()
            }
            progress("本次请求没有返回正文，正在重试")
            request(text, instruction, outputTokens, onDelta)
        }
    }

    private fun request(text: String, instruction: String, outputTokens: Int,
                        onDelta: ((String) -> Unit)? = null): String {
        check()
        try { requests.acquire() } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException()
        }
        try {
            check()
            if (onDelta != null && generateStream != null) return generateStream(text, instruction, outputTokens, onDelta)
            return generateLimited?.invoke(text, instruction, outputTokens) ?: generate(text, instruction)
        } finally {
            requests.release()
        }
    }

    /** 按非空消息的总长度决定分块数，再均分成同样大小的有界片段。 */
    private fun chunks(lines: Sequence<String>): List<String> {
        val values = ArrayList<String>()
        var total = 0L
        var ticks = 0
        for (line in lines) {
            if (++ticks % 128 == 0) check()
            if (line.isBlank()) continue
            total += line.length + if (values.isEmpty()) 0 else 1
            values.add(line)
        }
        if (values.isEmpty()) return emptyList()
        val count = ((total + chunkCharacters - 1) / chunkCharacters).coerceAtLeast(1L).coerceAtMost(Int.MAX_VALUE.toLong())
        val limit = ((total + count - 1) / count).coerceIn(2L, chunkCharacters.toLong()).toInt()
        val chunks = ArrayList<String>(count.toInt())
        val buffer = StringBuilder()
        var firstLine = true
        for (line in values) {
            var offset = 0
            val value = if (firstLine) line else "\n$line"
            firstLine = false
            if (value.length <= limit && buffer.isNotEmpty() && buffer.length + value.length > limit) {
                chunks.add(buffer.toString()); buffer.setLength(0)
            }
            while (offset < value.length) {
                check()
                val room = limit - buffer.length
                if (room <= 1 && offset + room < value.length && value[offset].isHighSurrogate()) {
                    chunks.add(buffer.toString()); buffer.setLength(0); continue
                }
                var end = minOf(value.length, offset + room)
                if (end < value.length && end > offset && value[end - 1].isHighSurrogate() && value[end].isLowSurrogate()) end--
                buffer.append(value, offset, end)
                offset = end
                if (buffer.length >= limit || end < value.length && buffer.length == limit - 1) {
                    chunks.add(buffer.toString()); buffer.setLength(0)
                }
            }
        }
        if (buffer.isNotBlank()) chunks.add(buffer.toString())
        return chunks
    }

    private fun splitPoint(text: String, preferred: Int): Int {
        val newline = text.lastIndexOf('\n', preferred).takeIf { it in (preferred / 2).coerceAtLeast(1)..preferred }
        var point = (newline?.plus(1) ?: preferred).coerceIn(1, text.length - 1)
        if (text[point - 1].isHighSurrogate() && text[point].isLowSurrogate()) {
            point += if (point + 1 < text.length) 1 else -1
        }
        return point
    }

    private data class SummaryNode(val first: Int, val last: Int, val text: String)

    private companion object {
        const val DEFAULT_CHUNK_CHARACTERS = 20_000
        const val FINAL_INPUT_CHARACTERS = 20_000
        const val MERGE_FAN_IN = 4
        const val MAX_MERGE_DEPTH = 16
        const val LEAF_OUTPUT_TOKENS = 8_192
        const val MERGE_OUTPUT_TOKENS = 4_096
        const val DEFAULT_FINAL_OUTPUT_TOKENS = 4_096
    }
}


private val httpRetryCode = Regex("HTTP (429|5[0-9]{2})\\b")

internal fun retryableTextRequest(error: Exception): Boolean {
    val message = error.message.orEmpty()
    return error is java.net.SocketTimeoutException || message.startsWith("模型响应超时") ||
            httpRetryCode.containsMatchIn(message.substringBefore('：'))
}
