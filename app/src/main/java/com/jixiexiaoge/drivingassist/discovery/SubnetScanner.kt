package com.jixiexiaoge.drivingassist.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * 网段并发探测内核。
 *
 * 从 [CarrotWebDiscovery] 里拆出来的原因只有一个：**可测**。
 * 真实的 TCP 探测没法在单测里跑，但「候选生成 / 命中即停 / 超时收敛」
 * 这三条逻辑才是真正容易写错的地方，值得单独覆盖。
 */
internal object SubnetScanner {

    /**
     * 由网段前缀（前三段）生成候选地址，跳过本机地址。
     *
     * 固定按 /24 展开：车机永远和手机在同一个二层网段，
     * 更大的范围（/16）扫起来是 6 万多个地址，没有实际意义。
     */
    fun candidatesFor(prefixes: List<String>, exclude: Set<String>): List<String> = buildList {
        prefixes.forEach { base ->
            if (base.isBlank()) return@forEach
            for (last in 1..254) {
                val ip = "$base.$last"
                if (ip !in exclude) add(ip)
            }
        }
    }

    /**
     * 并发探测，返回第一个命中的地址。
     *
     * @param probe 阻塞式探测（内部已在 IO 调度器），返回 true 表示命中
     * @param onProgress 每完成 16 个回调一次，用于界面进度
     * @param budgetMs 整体预算，超时返回 null（不抛异常）
     */
    suspend fun firstMatch(
        candidates: List<String>,
        parallel: Int = 48,
        budgetMs: Long = 15_000L,
        onProgress: ((done: Int, total: Int) -> Unit)? = null,
        probe: (String) -> Boolean,
    ): String? = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext null
        val total = candidates.size
        val done = AtomicInteger(0)
        // 命中标记：让还在排队的探测直接返回，不再真的发请求
        val hit = AtomicReference<String?>(null)
        val gate = Semaphore(parallel.coerceAtLeast(1))

        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                val jobs = candidates.map { ip ->
                    async {
                        if (hit.get() != null) return@async
                        gate.withPermit {
                            if (hit.get() != null) return@withPermit
                            val ok = probe(ip)
                            val n = done.incrementAndGet()
                            if (n % 16 == 0 || n == total) onProgress?.invoke(n, total)
                            if (ok && hit.compareAndSet(null, ip)) {
                                // 命中即停，不陪跑剩下两百多个地址
                                coroutineContext.cancelChildren()
                            }
                        }
                    }
                }
                // 被 cancelChildren 取消的 async 在 await 时抛 CancellationException。
                // 取消的是 children、scope 本身没被取消，所以逐个兜住是安全的；
                // 不兜的话一个取消会让整个 coroutineScope 抛上去，丢掉已命中的结果。
                jobs.forEach { job -> runCatching { job.await() } }
            }
        }
        hit.get()
    }
}
