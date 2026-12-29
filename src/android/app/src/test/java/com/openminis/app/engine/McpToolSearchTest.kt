@file:Suppress("MagicNumber")

package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-57] Deferred ToolSearch ranking, select syntax and MCP diagnostics. */
class McpToolSearchTest {

    private fun candidate(
        server: String,
        tool: String,
        description: String = "",
        hint: String? = null,
        deferred: Boolean = true,
    ): McpSearchCandidate = McpSearchCandidate(
        name = McpToolNaming.modelName(server, tool),
        serverName = server,
        toolName = tool,
        description = description,
        searchHint = hint,
        deferred = deferred,
    )

    @Test
    fun `select matches exact names and original tool names`() {
        val candidates = listOf(
            candidate("github", "create_issue"),
            candidate("gmail", "send"),
            candidate("github", "list_issues"),
        )
        val result = McpToolSearchEngine.search(
            "select:mcp__github__create_issue,list_issues",
            candidates,
        )
        assertEquals(
            listOf("mcp__github__create_issue", "mcp__github__list_issues"),
            result.matches.map { it.name },
        )
        assertEquals(3, result.totalDeferred)
        assertTrue(McpToolSearchEngine.search("select:missing", candidates).matches.isEmpty())
    }

    @Test
    fun `keyword search ranks names over descriptions and caps results`() {
        val candidates = listOf(
            candidate("github", "create_issue", "Open a new issue"),
            candidate("github", "search_issues", "Search issues by keyword"),
            candidate("slack", "post_message", "Post a message", "chat"),
        )
        val issue = McpToolSearchEngine.search("issue", candidates)
        assertEquals(2, issue.matches.size)
        assertTrue(issue.matches.any { it.name == "mcp__github__create_issue" })
        val search = McpToolSearchEngine.search("search", candidates)
        assertEquals("mcp__github__search_issues", search.matches.first().name)
        assertEquals(1, search.matches.size)

        val chat = McpToolSearchEngine.search("chat", candidates)
        assertEquals(listOf("mcp__slack__post_message"), chat.matches.map { it.name })

        val capped = McpToolSearchEngine.search("issue", candidates, maxResults = 1)
        assertEquals(1, capped.matches.size)
    }

    @Test
    fun `loaded tools are not searchable and miss carries pending and failed servers`() {
        val candidates = listOf(
            candidate("github", "create_issue"),
            candidate("always", "tool", deferred = false),
        )
        val loaded = McpToolSearchEngine.search("tool", candidates)
        assertTrue(loaded.matches.isEmpty())
        assertEquals(1, loaded.totalDeferred)

        val miss = McpToolSearchEngine.search(
            "missing",
            candidates,
            pendingServers = listOf("slack"),
            failedServers = listOf(McpSearchFailure("gitlab", "401 unauthorized")),
        )
        assertTrue(miss.matches.isEmpty())
        assertEquals(listOf("slack"), miss.pendingServers)
        assertEquals("401 unauthorized", miss.failedServers.single().message)

        val hit = McpToolSearchEngine.search(
            "github",
            candidates,
            pendingServers = listOf("slack"),
            failedServers = listOf(McpSearchFailure("gitlab")),
        )
        assertTrue(hit.pendingServers.isEmpty())
        assertTrue(hit.failedServers.isEmpty())
    }

    @Test
    fun `plan candidates keep alwaysLoad resident out of deferred search`() {
        val output = org.json.JSONObject().apply {
            put("tools", org.json.JSONArray(listOf(
                org.json.JSONObject().apply {
                    put("name", "pinned")
                    put("description", "p")
                    put("inputSchema", org.json.JSONObject().put("type", "object"))
                    put("alwaysLoad", true)
                },
                org.json.JSONObject().apply {
                    put("name", "lazy")
                    put("description", "l")
                    put("inputSchema", org.json.JSONObject().put("type", "object"))
                },
            )))
        }.toString()
        val snap = (McpLiveRecheck.parseToolsOutput(output) as McpToolsParseResult.Ok).snapshot
        val plan = McpToolSurfacePlanner.plan(mapOf("srv" to snap))
        val candidates = McpToolSearchEngine.candidates(plan)
        assertFalse(candidates.first { it.toolName == "pinned" }.deferred)
        assertTrue(candidates.first { it.toolName == "lazy" }.deferred)
        assertTrue(McpToolSearchEngine.search("pinned", candidates).matches.isEmpty())
        assertEquals(1, McpToolSearchEngine.search("lazy", candidates).matches.size)
    }
}
