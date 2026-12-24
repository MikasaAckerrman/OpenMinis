package com.openminis.app.diagnostics

import android.content.Context
import android.os.PowerManager
import com.openminis.app.data.NetworkDiagnostics
import com.openminis.app.data.NetworkJournal
import com.openminis.app.network.NetworkMonitor
import com.openminis.app.service.SessionActivityTracker

/**
 * [P-48] Production [NetworkDiagnostics] sink backed by the always-on
 * [NetworkJournal].
 *
 * The failures themselves arrive as structured engine events (session, host,
 * kind, attempt, message). The device context that makes a failure
 * diagnosable — concurrent streams, screen on/off, connectivity mirror — is
 * read here, where Android/services are allowed; the engine and the journal
 * stay platform-light. `init` keeps only the application context; no I/O
 * happens there (the journal still creates logs/ lazily at first write).
 */
object NetworkDiagnosticsRecorder : NetworkDiagnostics {

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    internal fun resetForTest() {
        appContext = null
    }

    override fun recordFailure(
        sessionId: String,
        host: String?,
        kind: String,
        attempt: Int,
        maxAttempts: Int,
        message: String?,
    ) {
        NetworkJournal.recordFailure(
            sessionId = sessionId,
            host = host,
            kind = kind,
            attempt = attempt,
            maxAttempts = maxAttempts,
            ctx = failureContext(),
            message = message,
        )
    }

    override fun recordRetry(
        sessionId: String,
        host: String?,
        kind: String,
        attempt: Int,
        waitedMs: Long,
        evictedPool: Boolean,
    ) {
        NetworkJournal.recordRetry(
            sessionId = sessionId,
            host = host,
            kind = kind,
            attempt = attempt,
            waitedMs = waitedMs,
            onlineNow = NetworkMonitor.isOnlineNow(),
            evictedPool = evictedPool,
        )
    }

    override fun recordRecovery(
        sessionId: String,
        host: String?,
        kind: String,
        attempts: Int,
    ) {
        NetworkJournal.recordRecovery(
            sessionId = sessionId,
            host = host,
            kind = kind,
            attempts = attempts,
        )
    }

    override fun recordGiveUp(
        sessionId: String,
        host: String?,
        kind: String,
        attempts: Int,
        message: String?,
    ) {
        NetworkJournal.recordGiveUp(
            sessionId = sessionId,
            host = host,
            kind = kind,
            attempts = attempts,
            message = message,
        )
    }

    override fun recordFallback(
        sessionId: String,
        fromHost: String?,
        toHost: String?,
        modelId: String,
        sameModel: Boolean,
        reason: String?,
    ) {
        NetworkJournal.recordFallback(
            sessionId = sessionId,
            fromHost = fromHost,
            toHost = toHost,
            modelId = modelId,
            sameModel = sameModel,
            reason = reason,
        )
    }

    private fun failureContext(): NetworkJournal.FailureContext {
        val context = appContext
        val powerManager = context
            ?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return NetworkJournal.FailureContext(
            concurrentStreams = SessionActivityTracker.activeSessions.value.size,
            screenOn = powerManager?.isInteractive,
            online = NetworkMonitor.isOnlineNow(),
        )
    }
}
