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

        val sections = listOf(
            "Available tools:" to "Shared directory /var/minis/",
            "Shared directory /var/minis/" to "The minis:// URL scheme:",
            "The minis:// URL scheme:" to "File creation guidelines:",
            "File creation guidelines:" to "Tool call style:",
            "Tool call style:" to "Tone and style:",
            "Tone and style:" to "Android-only tools",
            "Android-only tools" to "Environment variables:",
            "Environment variables:" to "Scheduled tasks:",
            "Scheduled tasks:" to "Engineering discipline",
            "Engineering discipline" to "Background monitoring",
            "Background monitoring" to "Parallel tool discipline",
            "Parallel tool discipline" to "\n\nRuntime context:\n",
        )
        for ((a, b) in sections) {
            val start = basePrompt.indexOf(a)
            val end = if (start >= 0) basePrompt.indexOf(b, start + a.length) else -1
            if (start >= 0 && end > start) {
                val len = end - start
                println("AUDIT prompt-section '${a.take(28)}' chars=$len tokens=${TokenEstimator.ofChars(len.toLong())}")
            }
        }
        val runtimeStart = basePrompt.indexOf("\n\nRuntime context:\n")
        if (runtimeStart >= 0) {
            val len = basePrompt.length - runtimeStart
            println("AUDIT prompt-section 'Runtime context' chars=$len tokens=${TokenEstimator.ofChars(len.toLong())}")
        }

        // 2. Tool schemas: default gates vs all optional gates.
        val defaultTools = AgentTools.makeAgentTools(
            supportsImageInput = true,
            memoryEnabled = true,
            allowedTools = null,
            subagentsEnabled = false,
            coreMemoryEnabled = false,
            rootShellEnabled = false,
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
        val gatewayOverhead = ProviderModelGateway(AuditProvider(), systemPrompt = basePrompt)
            .contextOverheadTokens(defaultTools)
        org.junit.Assert.assertEquals(
            "ProviderModelGateway [Context] overhead must match the audited prompt+schema bytes",
            defaultOverhead,
            gatewayOverhead,
        )
        println(
            "AUDIT TOTAL default systemChars=${basePrompt.length} schemaBytes=${defaultWire.totalBytes} " +
                "overheadTokens=$defaultOverhead [Context]overhead=$gatewayOverhead",
        )

        // 3. Real fragment builders at their caps.
        val memoryDir = File(ctx.filesDir, "minis-global/memory")
        memoryDir.mkdirs()
        // GLOBAL is uncapped in code; use a realistic 4K fixture.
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
        report("fragment-daily-budget", memoryRepo.loadRecentDailyMemoryFragment())
        report("fragment-relevant-max", memoryRepo.getMemory("needle", "all"))

        val promptMemory = buildPrompt(ctx, memoryRepo, null, null)
        report("prompt-memory-only", promptMemory.prompt, basePrompt.length)

        // Skills: bundled default (6) then a max-cap 20 skills list.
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
        report("fragment-skills-max20", skillRepo.skillPromptFragment("__new__overhead-audit"))
        val promptSkillsMax = buildPrompt(ctx, null, skillRepo, null)
        report("prompt-skills-max20", promptSkillsMax.prompt, basePrompt.length)

        // MCP: max 20 servers with notes over the 200-char truncation cap.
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
        report("fragment-mcp-max20", mcpRepo.mcpPromptFragment("__new__overhead-audit"))
        val promptMcp = buildPrompt(ctx, null, null, mcpRepo)
        report("prompt-mcp-max20", promptMcp.prompt, basePrompt.length)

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

        // Acceptance target for the default profile (base + default schemas).
        org.junit.Assert.assertTrue(
            "default constant start must stay <= 25K tokens, got $defaultOverhead",
            defaultOverhead <= 25_000,
        )
    }
}
