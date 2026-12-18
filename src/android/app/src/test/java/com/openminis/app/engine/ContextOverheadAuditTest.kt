package com.openminis.app.engine

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.agent.SoulStore
import com.openminis.app.agent.SystemPromptBuilder
import com.openminis.app.data.TokenEstimator
import com.openminis.app.data.db.AppDatabase
import com.openminis.app.data.model.AgentToolDefinition
import com.openminis.app.data.model.LLMMessage
import com.openminis.app.data.model.LLMModel
import com.openminis.app.data.model.LLMResponse
import com.openminis.app.data.model.LLMStreamChunk
import com.openminis.app.data.model.ThinkingLevel
import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.repository.EnvVarRepository
import com.openminis.app.data.repository.MCPRepository
import com.openminis.app.data.repository.MemoryRepository
import com.openminis.app.data.repository.ProviderRepository
import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.provider.LLMProvider
import com.openminis.app.provider.openai.ToolWireCache
import com.openminis.app.sandbox.ExecutionCoordinator
import com.openminis.app.tools.AgentTools
import com.openminis.app.ui.chat.ChatViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Headless overhead audit of the constant request start: real system prompt +
 * real tool schemas + fragment caps. No production behaviour is changed; the
 * test prints a category -> chars/bytes/tokens table and asserts the working
 * target (<= 25K tokens for the default profile).
 */
private class AuditProvider : LLMProvider {
    override val name: String = "audit"
    override var model: LLMModel = LLMModel(id = "audit-model", displayName = "Audit", provider = "audit")

    override suspend fun sendMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): LLMResponse = throw UnsupportedOperationException()

    override fun streamMessageClamped(
        messages: List<LLMMessage>,
        systemPrompt: String?,
        maxTokens: Int,
        temperature: Double?,
        imageParts: List<LLMMessage.ImagePart>,
        tools: List<AgentToolDefinition>,
        thinkingLevel: ThinkingLevel,
    ): Flow<LLMStreamChunk> = flowOf(LLMStreamChunk.Finished(stopReason = "stop"))
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ContextOverheadAuditTest {

    @After
    fun clearStaticHooks() {
        ExecutionCoordinator.envVarRepository = null
    }

    private data class PromptResult(val vm: ChatViewModel, val prompt: String)

    private fun buildPrompt(
        ctx: Context,
        memory: MemoryRepository?,
        skills: SkillRepository?,
        mcp: MCPRepository?,
        userText: String? = null,
    ): PromptResult {
        val db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val chatRepo = ChatRepository(db.chatDao())
        val providerRepo = ProviderRepository(ctx)
        runBlocking {
            kotlinx.coroutines.withTimeout(10_000) { providerRepo.awaitConfigLoaded() }
        }
        val vm = ChatViewModel(
            sessionId = "__new__overhead-audit",
            chatRepository = chatRepo,
            providerRepository = providerRepo,
            context = ctx,
            memoryRepository = memory,
            skillRepository = skills,
            mcpRepository = mcp,
        )
        if (userText != null) {
            val field = ChatViewModel::class.java.getDeclaredField("agentHistory")
            field.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val history = field.get(vm) as MutableList<LLMMessage>
            history.add(LLMMessage(role = LLMMessage.Role.USER, content = userText))
        }
        val method = ChatViewModel::class.java.getDeclaredMethod("buildSystemPrompt")
        method.isAccessible = true
        val prompt = method.invoke(vm) as? String ?: error("no prompt")
        // The VM launched loadSession coroutines; do not close the in-memory DB
        // synchronously while they can still be running — the audit process
        // ends with the test. (Room close here would race loadSession.)
        return PromptResult(vm, prompt)
    }

    private fun report(name: String, s: String?, base: Int? = null) {
        val len = s?.length ?: 0
        val delta = if (base != null) " deltaChars=${len - base}" else ""
        println(
            "AUDIT $name chars=$len tokens=${TokenEstimator.ofChars(len.toLong())}$delta",
        )
    }

    @Test
    fun `constant start overhead audit`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        SoulStore.ensureExists(ctx)

        // 1. Real base system prompt (default identity + SOUL personality + runtime).
        val base = buildPrompt(ctx, null, null, null)
        val basePrompt = base.prompt
        val identity = SystemPromptBuilder.identitySection(ctx)
        report("identity", identity)
        report("basePrompt", basePrompt)

        // Print every prompt section; the segment lengths must cover the whole
        // base prompt (a silently missed marker used to make the table sum
        // disagree with basePrompt.length).
        val promptMarkers = listOf(
            "Available tools:" to "Available tools:",
            "Shared directory /var/minis/" to "Shared directory /var/minis/",
            "The minis:// URL scheme:" to "The minis:// URL scheme:",
            "File creation guidelines:" to "File creation guidelines:",
            "Tool call style:" to "Tool call style:",
            "Tone and style:" to "Tone and style:",
            "Android-only tools" to "Android-only tools",
            "Environment variables:" to "Environment variables:",
            "Scheduled tasks:" to "Scheduled tasks:",
            "Engineering discipline" to "Engineering discipline",
            "Background monitoring" to "Background monitoring",
            "Parallel tool discipline" to "Parallel tool discipline",
            "\n\nRuntime context:\n" to "Runtime context",
        )
        val starts = promptMarkers.map { (marker, _) ->
            val idx = basePrompt.indexOf(marker)
            org.junit.Assert.assertTrue(
                "prompt section marker missing from buildSystemPrompt(): $marker",
                idx >= 0,
            )
            idx
        }
        for (i in 1 until starts.size) {
            org.junit.Assert.assertTrue(
                "prompt section markers out of order at '${promptMarkers[i].second}' " +
                    "(${starts[i]} <= ${starts[i - 1]})",
                starts[i] > starts[i - 1],
            )
        }
        val boundaries = listOf(0) + starts + listOf(basePrompt.length)
        val labels = listOf("preamble (identity + SOUL)") + promptMarkers.map { it.second }
        var covered = 0
        for (i in labels.indices) {
            val len = boundaries[i + 1] - boundaries[i]
            covered += len
            println(
                "AUDIT prompt-section '${labels[i]}' chars=$len " +
                    "tokens=${TokenEstimator.ofChars(len.toLong())}",
            )
        }
        org.junit.Assert.assertEquals(
            "prompt sections must cover the whole base prompt",
            basePrompt.length,
            covered,
        )

        // 2. Tool schemas: production default gates vs all optional gates.
        // Production ChatViewModel.agentTools uses AgentTools.makeAgentTools()
        // defaults: memory on (MemoryGlobalPrefs default true), subagents /
        // core memory / root shell default OFF (their *Prefs default false).
        org.junit.Assert.assertEquals(false, com.openminis.app.data.SubagentPrefs.isEnabled())
        org.junit.Assert.assertEquals(false, com.openminis.app.data.CoreMemoryPrefs.isEnabled())
        org.junit.Assert.assertEquals(false, com.openminis.app.data.RootShellPrefs.isEnabled())
        org.junit.Assert.assertEquals(true, com.openminis.app.data.MemoryGlobalPrefs.isGlobalEnabled(ctx))
        val defaultTools = AgentTools.makeAgentTools()
        val productionGetter = ChatViewModel::class.java.getDeclaredMethod("getAgentTools")
        productionGetter.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val productionTools = productionGetter.invoke(base.vm) as List<AgentToolDefinition>
        org.junit.Assert.assertEquals(
            "AgentTools.makeAgentTools() must equal production ChatViewModel.agentTools",
            defaultTools,
            productionTools,
        )
        println(
            "AUDIT tool-gates memory=${com.openminis.app.data.MemoryGlobalPrefs.isGlobalEnabled(ctx)} " +
                "subagents=${com.openminis.app.data.SubagentPrefs.isEnabled()} " +
                "coreMemory=${com.openminis.app.data.CoreMemoryPrefs.isEnabled()} " +
                "rootShell=${com.openminis.app.data.RootShellPrefs.isEnabled()}",
        )
        val allOnTools = AgentTools.makeAgentTools(
            supportsImageInput = true,
            memoryEnabled = true,
            allowedTools = null,
            subagentsEnabled = true,
            coreMemoryEnabled = true,
            rootShellEnabled = true,
        )
        for ((name, tools) in listOf("default" to defaultTools, "all-on" to allOnTools)) {
            val wire = ToolWireCache.wire(tools)
            val bytes = wire.totalBytes
            println(
                "AUDIT tools profile=$name count=${tools.size} bytes=$bytes " +
                    "tokens=${TokenEstimator.ofChars(bytes.toLong())}",
            )
            val rows = tools.map { t ->
                val s = t.toOpenAIJson().toString()
                Triple(t.name, s.length, s.toByteArray().size)
            }.sortedByDescending { it.third }
            rows.take(12).forEach { (n, chars, b) ->
                println("AUDIT tool name=$n chars=$chars bytes=$b tokens=${TokenEstimator.ofChars(b.toLong())}")
            }
        }
        val defaultWire = ToolWireCache.wire(defaultTools)
        val allOnWire = ToolWireCache.wire(allOnTools)
        val defaultOverhead = TokenEstimator.ofChars(basePrompt.length.toLong() + defaultWire.totalBytes)
        val auditGateway = ProviderModelGateway(AuditProvider(), systemPrompt = basePrompt)
        val gatewayOverhead = auditGateway.contextOverheadTokens(defaultTools)
        org.junit.Assert.assertEquals(
            "ProviderModelGateway [Context] overhead must match the audited prompt+schema bytes",
            defaultOverhead,
            gatewayOverhead,
        )
        val auditBreakdown = auditGateway.contextBreakdown(defaultTools, historyChars = 0)
        org.junit.Assert.assertEquals(
            "breakdown prompt chars must cover the audited base prompt",
            basePrompt.length,
            auditBreakdown.promptChars,
        )
        org.junit.Assert.assertEquals(
            "breakdown total must equal the [Context] overhead",
            defaultOverhead,
            auditBreakdown.totalTokens,
        )
        org.junit.Assert.assertEquals(
            "breakdown overhead must equal provider gateway overhead",
            gatewayOverhead,
            auditBreakdown.overheadTokens,
        )
        org.junit.Assert.assertEquals(
            "breakdown categories must sum to the total",
            auditBreakdown.totalTokens,
            auditBreakdown.parts.values.sumOf { it.tokens },
        )
        println("AUDIT breakdown default=${auditBreakdown.describe()}")
        println(
            "AUDIT TOTAL default systemChars=${basePrompt.length} schemaBytes=${defaultWire.totalBytes} " +
                "overheadTokens=$defaultOverhead [Context]overhead=$gatewayOverhead",
        )

        // 3. Real fragment builders at their caps.
        val memoryDir = File(ctx.filesDir, "minis-global/memory")
        memoryDir.mkdirs()
        // GLOBAL baseline fixture: 4K (under the 8K prompt cap); the over-cap
        // 40K case is measured separately below.
        File(memoryDir, "GLOBAL.md").writeText("g".repeat(4000))
        val canonEntry = """
            |<!-- canon:c-0123456789 -->
            |id: c-0123456789
            |type: preference
            |status: active
            |pin: true
            |source: user_explicit
            |created: 2026-12-16
            |text: ${"c".repeat(4000)}
            |""".trimMargin()
        File(memoryDir, "CANON.md").writeText(canonEntry)
        val dateFmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val now = System.currentTimeMillis()
        // Up to 3 daily logs, 12K chars each, to exercise the 8000-char total budget.
        for (offset in 0..2) {
            val ds = dateFmt.format(java.util.Date(now - offset * 86_400_000L))
            File(memoryDir, "$ds.md").writeText("d".repeat(12_000) + "\nneedle " + "x".repeat(1000))
        }
        val memoryRepo = MemoryRepository(memoryDir)
        report("fragment-global-4k", memoryRepo.loadGlobalMemoryFragment())
        report("fragment-canon-cap", memoryRepo.loadCanonFragment())
        val dailyFragment = memoryRepo.loadRecentDailyMemoryFragment()
        report("fragment-daily-budget", dailyFragment)
        org.junit.Assert.assertTrue(
            "daily fragment must be a real total ceiling (<= 8000 chars)",
            (dailyFragment?.length ?: 0) <= MemoryRepository.DEFAULT_INJECT_CHARS_TOTAL,
        )
        report("fragment-relevant-max", memoryRepo.getMemory("needle", "all"))
        val relevantPrompt = memoryRepo.loadRelevantMemoryFragment("needle", "all")
        report("fragment-relevant-prompt-cap", relevantPrompt.text)
        println(
            "AUDIT relevant-prompt-cap maxChars=${relevantPrompt.maxChars} " +
                "originalChars=${relevantPrompt.originalChars} truncated=${relevantPrompt.truncated} " +
                "note=${relevantPrompt.note != null}",
        )
        org.junit.Assert.assertTrue(
            "relevant prompt API must be <= 4000 chars",
            relevantPrompt.text.length <= MemoryRepository.MAX_RELEVANT_INJECT_CHARS,
        )
        // GLOBAL.md prompt-view cap over the old fixture size (separate dir so
        // the 4K baseline fixtures above stay comparable).
        val overCapDir = File(ctx.cacheDir, "overhead-audit-global-overcap").apply {
            deleteRecursively()
            mkdirs()
        }
        File(overCapDir, "GLOBAL.md").writeText("G".repeat(40_000))
        val overCapGlobal = MemoryRepository(overCapDir).loadGlobalMemoryFragment()
        report("fragment-global-cap-40k", overCapGlobal)
        org.junit.Assert.assertTrue(
            "GLOBAL prompt cap must stay within 8000 chars",
            (overCapGlobal?.length ?: 0) <= MemoryRepository.MAX_GLOBAL_INJECT_CHARS,
        )

        val promptMemory = buildPrompt(ctx, memoryRepo, null, null)
        report("prompt-memory-only", promptMemory.prompt, basePrompt.length)

        // Skills: bundled default (6) then a max-cap 10 skills list.
        val skillRepo = SkillRepository(ctx)
        report("fragment-skills-bundled", skillRepo.skillPromptFragment("__new__overhead-audit"))
        val promptSkills = buildPrompt(ctx, null, skillRepo, null)
        report("prompt-skills-bundled", promptSkills.prompt, basePrompt.length)
        for (i in 1..20) {
            skillRepo.add(
                name = "audit-skill-$i",
                description = "s".repeat(260),
                body = "body",
            )
        }
        val skillFragmentMax = skillRepo.skillPromptFragment("__new__overhead-audit")!!
        report("fragment-skills-max10", skillFragmentMax)
        org.junit.Assert.assertTrue(
            "skills fragment must stay within ${SkillRepository.MAX_SKILL_FRAGMENT_CHARS} chars, " +
                "was ${skillFragmentMax.length}",
            skillFragmentMax.length <= SkillRepository.MAX_SKILL_FRAGMENT_CHARS,
        )
        org.junit.Assert.assertEquals(
            "skills fragment must disclose exactly the count cap",
            SkillRepository.MAX_SKILLS_IN_PROMPT,
            Regex("<name>[^<]+</name>").findAll(skillFragmentMax).count(),
        )
        val promptSkillsMax = buildPrompt(ctx, null, skillRepo, null)
        report("prompt-skills-max10", promptSkillsMax.prompt, basePrompt.length)

        // MCP: max 10 servers with notes over the 200-char truncation cap.
        val mcpRepo = MCPRepository(ctx)
        for (i in 1..20) {
            mcpRepo.add(
                MCPRepository.MCPServerConfig(
                    id = "audit-mcp-%02d".format(i),
                    note = "n".repeat(260),
                    url = "http://localhost:1234/mcp",
                ),
            )
        }
        val mcpFragmentMax = mcpRepo.mcpPromptFragment("__new__overhead-audit")!!
        report("fragment-mcp-max10", mcpFragmentMax)
        org.junit.Assert.assertTrue(
            "MCP fragment must stay within ${MCPRepository.MAX_MCP_FRAGMENT_CHARS} chars, " +
                "was ${mcpFragmentMax.length}",
            mcpFragmentMax.length <= MCPRepository.MAX_MCP_FRAGMENT_CHARS,
        )
        org.junit.Assert.assertEquals(
            "MCP fragment must disclose exactly the count cap",
            MCPRepository.MAX_MCPS_IN_PROMPT,
            mcpFragmentMax.lines().count { it.startsWith("- ") },
        )
        val promptMcp = buildPrompt(ctx, null, null, mcpRepo)
        report("prompt-mcp-max10", promptMcp.prompt, basePrompt.length)

        // Env names fragment (metadata only; values never read).
        val envEntries = JSONArray()
        for (i in 1..30) {
            envEntries.put(
                JSONObject()
                    .put("id", "env-$i")
                    .put("key", "AUDIT_ENV_VARIABLE_%02d".format(i))
                    .put("createdAt", i.toLong()),
            )
        }
        File(ctx.filesDir, "env-vars.json").writeText(envEntries.toString())
        val envRepo = EnvVarRepository(ctx)
        ExecutionCoordinator.envVarRepository = envRepo
        val promptEnv = buildPrompt(ctx, null, null, null)
        report("prompt-env-30names", promptEnv.prompt, basePrompt.length)
        ExecutionCoordinator.envVarRepository = null

        // Relevant-memory fragment via the real keyword path (user text set).
        val promptRelevant = buildPrompt(ctx, memoryRepo, null, null, userText = "needle")
        report("prompt-relevant-query", promptRelevant.prompt, promptMemory.prompt.length)

        // Plan-state digest (700-char head cap).
        val planFile = File(ctx.filesDir, "minis-global/shared/COMPACT_CHAT_PLAN.md")
        planFile.parentFile?.mkdirs()
        planFile.writeText((1..60).joinToString("\n") { "plan line $it " + "p".repeat(50) })
        val promptPlan = buildPrompt(ctx, null, null, null)
        report("prompt-plan-digest", promptPlan.prompt, basePrompt.length)

        // Env names again for the full envelope (static repo hook cleared in a
        // finally would be cleaner; this is the end of the audit).
        ExecutionCoordinator.envVarRepository = envRepo

        // [P-16] Heavy-install profile: max skills + max MCP + memory caps +
        // env/plan, WITHOUT relevant-memory (no user text). Must fit <= 25K
        // tokens with default tools after the 20->10 / fragment-char caps.
        val heavyPrompt = buildPrompt(ctx, memoryRepo, skillRepo, mcpRepo, userText = null).prompt
        val heavyTokens = TokenEstimator.ofChars(heavyPrompt.length.toLong() + defaultWire.totalBytes)
        println(
            "AUDIT TOTAL heavy-install-no-relevant systemChars=${heavyPrompt.length} " +
                "schemaBytes=${defaultWire.totalBytes} overheadTokens=$heavyTokens",
        )
        org.junit.Assert.assertTrue(
            "heavy-install without relevant must stay <= 25K tokens, got $heavyTokens",
            heavyTokens <= 25_000,
        )

        // All fragments together + all optional tools (upper envelope).
        val maxPrompt = buildPrompt(ctx, memoryRepo, skillRepo, mcpRepo, userText = "needle").prompt
        val maxChars = maxPrompt.length.toLong() + allOnWire.totalBytes
        println(
            "AUDIT TOTAL all-on+fragments systemChars=${maxPrompt.length} schemaBytes=${allOnWire.totalBytes} " +
                "overheadTokens=${TokenEstimator.ofChars(maxChars)}",
        )
        println(
            "AUDIT TOTAL defaultTools+fragments systemChars=${maxPrompt.length} schemaBytes=${defaultWire.totalBytes} " +
                "overheadTokens=${TokenEstimator.ofChars(maxPrompt.length.toLong() + defaultWire.totalBytes)}",
        )

        val maxGateway = ProviderModelGateway(AuditProvider(), systemPrompt = maxPrompt)
        val maxBreakdown = maxGateway.contextBreakdown(allOnTools, historyChars = 1_000)
        org.junit.Assert.assertEquals(
            "max breakdown prompt chars must cover the full prompt",
            maxPrompt.length,
            maxBreakdown.promptChars,
        )
        org.junit.Assert.assertEquals(
            "max breakdown categories must sum to the total",
            maxBreakdown.totalTokens,
            maxBreakdown.parts.values.sumOf { it.tokens },
        )
        org.junit.Assert.assertTrue("skills slice missing", maxBreakdown.skills.chars > 0)
        org.junit.Assert.assertTrue("mcp slice missing", maxBreakdown.mcp.chars > 0)
        org.junit.Assert.assertTrue("memory slice missing", maxBreakdown.memory.chars > 0)
        org.junit.Assert.assertTrue("runtime slice missing", maxBreakdown.runtime.chars > 0)
        println("AUDIT breakdown all-on=${maxBreakdown.describe()}")

        // Acceptance target for the default profile (base + default schemas).
        org.junit.Assert.assertTrue(
            "default constant start must stay <= 25K tokens, got $defaultOverhead",
            defaultOverhead <= 25_000,
        )
    }
}
