package com.openminis.app.diagnostics

import com.openminis.app.BuildConfig

/**
 * [P-38 / ZC-UP-030] Single release gate for developer-only tooling. The
 * runtime default follows [BuildConfig.DEBUG] (false in release, true in
 * debug/clone); the parameters exist so the release decision is unit-pinned
 * without building an APK.
 */
object DevGates {
    const val PRIMARY_RPC_PORT = 5321
    const val CLONE_RPC_PORT = 5322

    fun debugToolsEnabled(debugBuild: Boolean = BuildConfig.DEBUG): Boolean = debugBuild

    fun rpcAllowed(debugBuild: Boolean = BuildConfig.DEBUG): Boolean = debugBuild

    fun allocProbeEnabled(debugBuild: Boolean = BuildConfig.DEBUG): Boolean = debugBuild

    /** Debug RPC port, or null when the build must not expose the server. */
    fun rpcPort(
        applicationId: String,
        debugBuild: Boolean = BuildConfig.DEBUG,
    ): Int? = when {
        !debugBuild -> null
        applicationId.endsWith(".clone") -> CLONE_RPC_PORT
        else -> PRIMARY_RPC_PORT
    }
}
