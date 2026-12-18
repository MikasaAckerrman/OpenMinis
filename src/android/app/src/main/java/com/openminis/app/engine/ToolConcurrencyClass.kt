package com.openminis.app.engine

/**
 * [P1-io-concurrency] Which tools are DISK/NETWORK I/O rather than
 * CPU-bound work. [P-25] The class now comes from [ToolCapabilities.io]
 * in the central metadata catalogue — no second name table to drift.
 *
 * Consumers: EngineAgentLoop acquires from the I/O semaphore for these
 * tools and from the CPU semaphore for everything else — shell, browser,
 * spawn_*, mcp: anything with shared session state or ordered side
 * effects stays on the conservative CPU gate regardless.
 */
object ToolConcurrencyClass {

    /** Disk/network tools: high fan-out is safe and desirable. */
    val IO_TOOLS: Set<String>
        get() = ToolCapabilitiesCatalog.allRegistered()
            .filter { it.io }
            .map { it.name }
            .toSet()

    fun isIo(toolName: String): Boolean =
        ToolCapabilitiesCatalog.find(toolName)?.io == true
}
