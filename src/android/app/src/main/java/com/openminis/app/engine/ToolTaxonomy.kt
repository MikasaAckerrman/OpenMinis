package com.openminis.app.engine

/**
 * [P-25] Permission/taxonomy lookup — delegates to the central
 * [ToolCapabilitiesCatalog] metadata. The old name-table in this file is
 * gone: aliases resolve through the same catalogue and any new tool gets
 * its mutation axis from its [ToolCapabilities].
 *
 * Unknown names stay conservative (EXECUTE) so policy fails closed until
 * metadata is declared.
 */
object ToolTaxonomy {

    fun kindOf(toolName: String): MutationKind =
        ToolCapabilitiesCatalog.find(toolName)?.mutation ?: MutationKind.EXECUTE
}
