package com.openminis.app.provider

import java.util.concurrent.Executors

/**
 * [W2-30] One daemon thread pool for the providers' blocking `Call.execute()`.
 *
 * Each provider (OpenAI, Anthropic, Gemini) used to start a fresh `Thread`
 * per request: `execute()` blocks and does not observe coroutine
 * cancellation, so it cannot run on the caller's dispatcher — but a new
 * thread per request pays stack + registration cost, and a request thread is
 * blocked for the WHOLE stream (minutes on long answers), so nothing was
 * reusable between consecutive turns.
 *
 * A cached pool keeps the exact runtime shape — one thread per in-flight
 * request, no queueing, unbounded (the same concurrency the providers had
 * with one thread per call) — and recycles the threads instead of destroying
 * them. Daemon threads so the pool can never pin the process.
 */
internal object BlockingCallExecutor {

    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "llm-blocking-call").apply { isDaemon = true }
    }

    /** Run [task] on a pooled blocking-call thread. */
    fun execute(task: () -> Unit) {
        pool.execute(task)
    }
}
