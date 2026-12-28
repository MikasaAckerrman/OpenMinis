@file:Suppress("MagicNumber")

package com.openminis.app.tools

import com.openminis.app.data.repository.SkillRepository
import com.openminis.app.engine.MutationKind
import com.openminis.app.engine.PlanModePolicy
import com.openminis.app.engine.PreflightValue
import com.openminis.app.engine.RiskLevel
import com.openminis.app.engine.SkillCatalogContract
import com.openminis.app.engine.SkillCatalogMatcher
import com.openminis.app.engine.SkillCatalogPort
import com.openminis.app.engine.SkillContent
import com.openminis.app.engine.SkillLoadOutcome
import com.openminis.app.engine.SkillMetadata
import com.openminis.app.engine.SkillNotFoundError
import com.openminis.app.engine.SkillRoots
import com.openminis.app.engine.SkillSource
import com.openminis.app.engine.ToolArgsNormalizer
import com.openminis.app.engine.ToolCapabilitiesCatalog
import com.openminis.app.engine.ToolContext
import com.openminis.app.engine.ToolErrorCode
import com.openminis.app.engine.ToolPreflight
import com.openminis.app.engine.ToolRegistry
import com.openminis.app.engine.ToolScheduler
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-54] Android/PRoot skill bridge, Skills UI model compatibility, Skill tool adapter. */
class SkillCatalogBridgeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun normalized(file: File): String =
        file.toPath().toAbsolutePath().normalize().toString()

    private class StaticPort(val metadata: SkillMetadata) : SkillCatalogPort {
        val outcome = SkillLoadOutcome(listOf(metadata), emptyList(), 1)
        override fun currentCatalog(): SkillLoadOutcome = outcome
        override suspend fun flush(): SkillLoadOutcome = outcome
        override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
            val match = SkillCatalogMatcher.find(outcome.skills, name)
                ?: throw SkillNotFoundError(name)
            return SkillContent(
                metadata = match,
                content = "Skill body",
                baseDirectory = match.directory,
                bytesRead = 10,
                sizeBytes = 10,
                truncated = false,
            )
        }
    }

    private class FakeObserverHandle(
        val directory: File,
        private val onEvent: (Int, String?) -> Unit,
    ) : SkillDirectoryObserverHandle {
        var starts = 0
        var stops = 0

        override fun start() {
            starts++
        }

        override fun stop() {
            stops++
        }

        fun fire(event: Int, path: String? = null) {
            onEvent(event, path)
        }
    }

    private class FakeObserverFactory : SkillDirectoryObserverFactory {
        val created = ArrayList<FakeObserverHandle>()

        override fun create(
            directory: File,
            onEvent: (Int, String?) -> Unit,
        ): SkillDirectoryObserverHandle {
            val handle = FakeObserverHandle(directory, onEvent)
            created.add(handle)
            return handle
        }

        fun latest(directory: File): FakeObserverHandle =
            created.last { it.directory.path == directory.absolutePath }
    }

    @Test
    fun `watcher rebinds anchors when roots are created deleted and recreated`() {
        val filesDir = File(tmp.root, "files").also { it.mkdirs() }
        val minisGlobal = File(filesDir, "minis-global").also { it.mkdirs() }
        val minisRoot = File(minisGlobal, "skills")
        val roots = listOf(SkillRoots.minisRoot(minisRoot))
        val factory = FakeObserverFactory()
        val watcher = AndroidSkillCatalogWatcher(roots, factory)
        var changes = 0
        val handle = watcher.start { changes++ }
        try {
            assertEquals(
                listOf(normalized(minisGlobal)),
                factory.created.map { normalized(it.directory) },
            )
            val initial = factory.latest(minisGlobal)
            minisRoot.mkdirs()
            initial.fire(0x100, "skills")
            assertEquals(
                listOf(normalized(minisGlobal), normalized(minisRoot)),
                factory.created.map { normalized(it.directory) },
            )
            assertEquals(1, initial.stops)
            assertEquals(1, changes)
            val rootHandle = factory.latest(minisRoot)
            File(minisRoot, "demo").mkdirs()
            rootHandle.fire(0x100, "demo")
            assertEquals(2, changes)
            minisRoot.deleteRecursively()
            rootHandle.fire(0x400, null)
            assertEquals(normalized(minisGlobal), normalized(factory.created.last().directory))
            assertEquals(1, rootHandle.stops)
            assertEquals(3, changes)
            val rebound = factory.latest(minisGlobal)
            minisRoot.mkdirs()
            rebound.fire(0x100, "skills")
            assertEquals(normalized(minisRoot), normalized(factory.created.last().directory))
            assertEquals(4, changes)
            handle.close()
            val latest = factory.created.last()
            assertEquals(1, latest.stops)
            val before = changes
            latest.fire(0x100, "late")
            assertEquals(before, changes)
        } finally {
            handle.close()
        }
    }

    @Test
    fun `rootsFor maps minis user and project roots to PRoot guest paths`() {
        val filesDir = File(tmp.root, "files").also { it.mkdirs() }
        val rootfs = File(tmp.root, "alpine-rootfs").also { it.mkdirs() }
        val workspace = File(tmp.root, "session/workspace").also { it.mkdirs() }
        val roots = SkillCatalogBridge.rootsFor(filesDir, rootfs, workspace)
        assertEquals(listOf(5, 10, 20, 30, 40), roots.map { it.priority })
        assertEquals(
            listOf(
                normalized(File(filesDir, "minis-global/skills")),
                normalized(File(rootfs, "root/.zcode/skills")),
                normalized(File(rootfs, "root/.agents/skills")),
                normalized(File(workspace, ".zcode/skills")),
                normalized(File(workspace, ".agents/skills")),
            ),
            roots.map { normalizeExisting(it.path) },
        )
        assertEquals(
            listOf(
                "/var/minis/skills",
                "/root/.zcode/skills",
                "/root/.agents/skills",
                "/var/minis/workspace/.zcode/skills",
                "/var/minis/workspace/.agents/skills",
            ),
            roots.map { it.guestPath },
        )
        assertEquals(SkillSource.MINIS, roots[0].source)
        assertEquals(SkillSource.ZCODE, roots[1].source)
        assertEquals(SkillSource.AGENTS, roots[2].source)
        assertEquals(1, SkillCatalogBridge.rootsFor(filesDir).size)
    }

    @Test
    fun `repository skill conversion matches minis paths and enabled filter`() {
        val hostDir = File(tmp.root, "files/minis-global/skills")
        val skill = SkillRepository.Skill(
            id = "my-skill",
            name = "My Skill",
            description = "desc",
            version = "1.2.0",
        )
        val metadata = SkillCatalogBridge.metadataFromRepositorySkill(skill, hostDir)
        assertEquals("My Skill", metadata.name)
        assertEquals("my-skill", metadata.id)
        assertEquals("/var/minis/skills/my-skill/SKILL.md", metadata.path)
        assertEquals("/var/minis/skills/my-skill", metadata.directory)
        assertEquals("/var/minis/skills", metadata.rootPath)
        assertEquals(normalized(File(hostDir, "my-skill/SKILL.md")), normalized(File(metadata.hostPath)))
        assertEquals(normalized(hostDir), normalized(File(metadata.boundaryPath!!)))
        assertEquals(SkillSource.MINIS, metadata.source)
        assertEquals(
            listOf("name", "description", "version"),
            metadata.frontmatterKeys,
        )
        val outcome = SkillCatalogBridge.snapshotFromRepository(
            skills = listOf(
                skill,
                skill.copy(id = "beta", name = "Beta"),
                skill.copy(id = "skip", name = "Skip"),
            ),
            hostSkillsDirectory = hostDir,
            enabled = { it.id != "skip" },
        )
        assertEquals(listOf("Beta", "My Skill"), outcome.skills.map { it.name })
        assertEquals(2, outcome.totalDiscovered)
    }

    @Test
    fun `watcher anchors on nearest existing ancestor up to and including boundary`() {
        val filesDir = File(tmp.root, "files").also { it.mkdirs() }
        val workspace = File(tmp.root, "workspace").also { it.mkdirs() }
        val watcher = AndroidSkillCatalogWatcher(emptyList())
        val projectRoot = File(workspace, ".zcode/skills")
        assertEquals(
            normalized(workspace),
            normalized(watcher.anchorDirectory(projectRoot, workspace.path)!!),
        )
        File(workspace, ".zcode").mkdirs()
        assertEquals(
            normalized(File(workspace, ".zcode")),
            normalized(watcher.anchorDirectory(projectRoot, workspace.path)!!),
        )
        val missingWorkspace = File(tmp.root, "missing-workspace")
        assertNull(
            watcher.anchorDirectory(
                File(missingWorkspace, ".agents/skills"),
                missingWorkspace.path,
            ),
        )

        val minisRoot = File(filesDir, "minis-global/skills")
        assertNull(watcher.anchorDirectory(minisRoot, minisRoot.path))
        val minisGlobal = File(filesDir, "minis-global").also { it.mkdirs() }
        assertEquals(
            normalized(minisGlobal),
            normalized(watcher.anchorDirectory(minisRoot, minisRoot.path)!!),
        )

        val home = File(tmp.root, "rootfs/root").also { it.mkdirs() }
        val userRoot = File(home, ".zcode/skills")
        assertEquals(
            normalized(home),
            normalized(watcher.anchorDirectory(userRoot, home.path)!!),
        )
        val existingRoot = File(home, ".agents/skills").also { it.mkdirs() }
        assertEquals(
            normalized(existingRoot),
            normalized(watcher.anchorDirectory(existingRoot, home.path)!!),
        )
    }

    @Test
    fun `legacy name alias normalizes and passes preflight after registration`() {
        val metadata = SkillCatalogBridge.metadataFromRepositorySkill(
            SkillRepository.Skill(id = "my-skill", name = "My Skill", description = "desc"),
            File(tmp.root, "files/minis-global/skills"),
        )
        val registry = ToolRegistry()
        registry.register(SkillTool.EngineToolAdapter(StaticPort(metadata)))
        try {
            val normalized = ToolArgsNormalizer.normalize(
                "Skill",
                """{"name":"My Skill"}""",
            )
            assertEquals("Skill", normalized.toolName)
            assertEquals("""{"skill":"My Skill"}""", normalized.argsJson)
            assertNull(
                ToolPreflight.validate(
                    "Skill",
                    mapOf("name" to PreflightValue.Text("My Skill")),
                    SkillTool.definition(),
                ),
            )
            assertNull(
                ToolPreflight.validate(
                    "Skill",
                    mapOf("skill" to PreflightValue.Text("My Skill")),
                    SkillTool.definition(),
                ),
            )
        } finally {
            ToolCapabilitiesCatalog.unregister("Skill")
        }
        assertNull(ToolCapabilitiesCatalog.find("Skill"))
    }

    @Test
    fun `skill tool definition and capabilities match read-only contract`() {
        val def = SkillTool.definition()
        assertEquals(SkillCatalogContract.SKILL_TOOL_NAME, def.name)
        assertEquals(listOf("skill"), def.required)
        assertEquals(setOf("skill", "args"), def.parameters.keys)
        assertTrue(def.description.contains("Invoke a skill"))
        val caps = SkillTool.capabilities()
        assertEquals("Skill", caps.name)
        assertTrue(caps.readOnly)
        assertFalse(caps.destructive)
        assertFalse(caps.needsApproval)
        assertFalse(caps.alwaysAsk)
        assertEquals(RiskLevel.LOW, caps.risk)
        assertEquals(ToolScheduler.Effect.READ, caps.effect)
        assertTrue(caps.io)
        assertEquals(PlanModePolicy.ALLOW, caps.planPolicy)
        assertEquals("system", caps.categoryKey)
    }

    @Test
    fun `skill tool adapter maps success invalid and unknown results`() = runBlocking {
        val hostDir = File(tmp.root, "files/minis-global/skills")
        val metadata = SkillCatalogBridge.metadataFromRepositorySkill(
            SkillRepository.Skill(id = "my-skill", name = "My Skill", description = "desc"),
            hostDir,
        )
        val port = StaticPort(metadata)
        val ok = SkillTool.execute(
            """{"skill":"My Skill"}""",
            port,
            sessionId = "s1",
        )
        assertTrue(ok.success)
        assertTrue(ok.output.contains("<skill_content name=\"My Skill\">"))
        assertTrue(ok.output.contains("Skill body"))
        assertEquals("Load skill", ok.toolTitle)
        val invalid = SkillTool.execute("""{"skill":""}""", port)
        assertFalse(invalid.success)
        assertEquals(ToolErrorCode.INVALID_ARGUMENTS, invalid.errorCode)
        val unknown = SkillTool.execute("""{"skill":"mystery"}""", port)
        assertFalse(unknown.success)
        assertEquals(ToolErrorCode.EXECUTION_FAILED, unknown.errorCode)
        assertEquals("Unknown skill: mystery", unknown.output)

        val adapter = SkillTool.EngineToolAdapter(port)
        assertEquals("Skill", adapter.name)
        assertEquals(MutationKind.READ, adapter.mutation)
        assertEquals(caps(), adapter.capabilities)
        val viaEngine = adapter.execute(
            """{"skill":"My Skill"}""",
            ToolContext("s1"),
        )
        assertTrue(viaEngine.success)
        assertTrue(viaEngine.output.contains("Skill body"))
    }

    @Test
    fun `skill tool timeout returns timedOut with timeout error code`() = runBlocking {
        val metadata = SkillCatalogBridge.metadataFromRepositorySkill(
            SkillRepository.Skill(id = "slow", name = "Slow", description = "desc"),
            File(tmp.root, "files/minis-global/skills"),
        )
        val slowPort = object : SkillCatalogPort {
            val outcome = SkillLoadOutcome(listOf(metadata), emptyList(), 1)
            override fun currentCatalog(): SkillLoadOutcome = outcome
            override suspend fun flush(): SkillLoadOutcome = outcome
            override suspend fun loadSkill(name: String, maxBytes: Int): SkillContent {
                delay(1_000)
                return SkillContent(metadata, "late", metadata.directory, 4, 4, false)
            }
        }
        val result = SkillTool.execute("""{"skill":"Slow"}""", slowPort, timeoutMs = 10)
        assertFalse(result.success)
        assertTrue(result.timedOut)
        assertEquals(ToolErrorCode.TIMEOUT, result.errorCode)
        assertEquals("Skill loading timed out", result.output)
    }

    private fun caps() = SkillTool.capabilities()

    private fun normalizeExisting(path: String): String = normalized(File(path))
}
