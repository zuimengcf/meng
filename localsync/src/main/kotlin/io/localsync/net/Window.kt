package io.localsync.net

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class AimdWindow(start: Int = 4, val min: Int = 1, val max: Int = 16) {
    @Volatile var size: Int = start.coerceIn(min, max)
        private set
    private var streak = 0

    @Synchronized fun onSuccess() {
        if (++streak >= size) { streak = 0; if (size < max) size++ }
    }

    @Synchronized fun onFailure() {
        streak = 0
        size = maxOf(min, size / 2)
    }

    companion object {
        fun fixed(n: Int) = AimdWindow(n, n, n)
    }
}

object Pipeline {
    val io: ExecutorService by lazy {
        ThreadPoolExecutor(0, 64, 30, TimeUnit.SECONDS, SynchronousQueue()) { r ->
            Thread(r, "localsync-window").apply { isDaemon = true }
        }.apply { rejectedExecutionHandler = ThreadPoolExecutor.CallerRunsPolicy() }
    }

    fun <T, R> run(
        items: List<T>,
        win: AimdWindow,
        task: (T) -> R,
        handle: (T, R) -> Boolean = { _, _ -> true },
        exec: ExecutorService = io,
        onError: (Throwable) -> Unit = {}
    ) {
        if (items.isEmpty()) return
        if (win.size <= 1 && win.max <= 1) {
            for (it in items) {
                val r = try { task(it) } catch (e: Exception) { win.onFailure(); onError(e); throw e }
                win.onSuccess()
                if (!handle(it, r)) return
            }
            return
        }
        //
        //
        val done = java.util.concurrent.ExecutorCompletionService<R>(exec)
        val inflight = ArrayDeque<Pair<T, java.util.concurrent.Future<R>>>()
        var next = 0
        var stop = false
        var error: Throwable? = null
        fun submitMore() {
            while (!stop && next < items.size && inflight.size < win.size) {
                val item = items[next++]
                inflight.addLast(item to done.submit(Callable { task(item) }))
            }
        }
        submitMore()
        while (inflight.isNotEmpty()) {
            val f = try { done.take() } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
            val idx = inflight.indexOfFirst { it.second === f }
            val item = if (idx >= 0) inflight.removeAt(idx).first else null
            try {
                val r = f.get()
                win.onSuccess()
                if (item != null && !handle(item, r)) stop = true
            } catch (e: ExecutionException) {
                win.onFailure()
                stop = true
                val cause = e.cause ?: e
                if (error == null) { error = cause; onError(cause) }
            }
            submitMore()
        }
        error?.let { throw it }
    }
}
