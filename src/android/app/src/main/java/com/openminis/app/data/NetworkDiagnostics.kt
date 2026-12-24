package com.openminis.app.data

/**
 * [P-48] App-side diagnostics seam for the engine driver.
 *
 * The engine loop is deliberately free of Android/context/network imports:
 * it reports structured transient-failure events here, and the production
 * implementation ([com.openminis.app.diagnostics.NetworkDiagnosticsRecorder])
 * fills the device context (streams/screen/connectivity) and writes the
 * always-on [NetworkJournal]. Tests inject a recording fake.
 *
 * The five methods mirror the journal records that the legacy driver used to
 * call before B39 removed it: FAIL, RETRY, OK, GIVEUP and FALLBACK.
 */
interface NetworkDiagnostics {
    /** Mirrors [NetworkJournal.recordFailure]'s fields one-to-one. */
    @Suppress("LongParameterList")
    fun recordFailure(
        sessionId: String,
        host: String?,
        kind: String,
        attempt: Int,
        maxAttempts: Int,
        message: String?,
    )

    @Suppress("LongParameterList")
    fun recordRetry(
        sessionId: String,
        host: String?,
        kind: String,
        attempt: Int,
        waitedMs: Long,
        evictedPool: Boolean,
    )

    fun recordRecovery(
        sessionId: String,
        host: String?,
        kind: String,
        attempts: Int,
    )

    fun recordGiveUp(
        sessionId: String,
        host: String?,
        kind: String,
        attempts: Int,
        message: String?,
    )

    @Suppress("LongParameterList")
    fun recordFallback(
        sessionId: String,
        fromHost: String?,
        toHost: String?,
        modelId: String,
        sameModel: Boolean,
        reason: String?,
    )

    companion object {
        /** Headless callers and pure tests: no diagnostics sink. */
        val NONE: NetworkDiagnostics = object : NetworkDiagnostics {
            override fun recordFailure(
                sessionId: String,
                host: String?,
                kind: String,
                attempt: Int,
                maxAttempts: Int,
                message: String?,
            ) = Unit

            override fun recordRetry(
                sessionId: String,
                host: String?,
                kind: String,
                attempt: Int,
                waitedMs: Long,
                evictedPool: Boolean,
            ) = Unit

            override fun recordRecovery(
                sessionId: String,
                host: String?,
                kind: String,
                attempts: Int,
            ) = Unit

            override fun recordGiveUp(
                sessionId: String,
                host: String?,
                kind: String,
                attempts: Int,
                message: String?,
            ) = Unit

            override fun recordFallback(
                sessionId: String,
                fromHost: String?,
                toHost: String?,
                modelId: String,
                sameModel: Boolean,
                reason: String?,
            ) = Unit
        }
    }
}
