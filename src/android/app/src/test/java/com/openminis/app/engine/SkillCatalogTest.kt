@file:Suppress("MagicNumber")

package com.openminis.app.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** [P-54] Skill catalog parser/scanner: roots, frontmatter, limits, symlinks. */
class SkillCatalogTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeSkill(root: File, relative: String, content: String): File {
        val dir = if (relative.isEmpty()) root else File(root, relative)
        dir.mkdirs()
        val file = File(dir, "SKILL.md")
        file.writeText(content)
        return file
    }

    private fun root(path: File, guest: String? = null, boundary: File? = null): SkillRoot =
        SkillRoot(
            path = path.absolutePath,
            scope = SkillScope.USER,
            source = SkillSource.ZCODE,
            priority = 10,
            guestPath = guest,
            boundaryPath = boundary?.absolutePath,
        )

    @Test
    fun `discover parses frontmatter block scalars guest paths and unknown-key safety`() {
        val skillsDir = File(tmp.root, "skills")
        writeSkill(
            skillsDir,
            "alpha",
            "---\nname: Alpha\ndescription: >-\n  folded one\n  folded two\n" +
                "when_to_use: |\n  when A\n  when B\n---\nBody alpha",
        )
        writeSkill(
            skillsDir,
            "beta",
            "---\nname: Beta\ndescription: beta desc\nversion: 2.0.0\n" +
                "badline\n---\nBody beta",
        )
        val outcome = SkillCatalogScanner.discover(listOf(root(skillsDir, "/var/minis/skills")))
        assertEquals(listOf("Alpha", "Beta"), outcome.skills.map { it.name })
        val alpha = outcome.skills.first { it.name == "Alpha" }
        assertEquals("folded one folded two", alpha.description)
        assertEquals("when A\nwhen B", alpha.whenToUse)
        assertEquals("/var/minis/skills/alpha/SKILL.md", alpha.path)
        assertEquals("/var/minis/skills/alpha", alpha.directory)
        assertEquals("/var/minis/skills", alpha.rootPath)
        assertEquals("alpha", alpha.id)
        assertTrue(alpha.safeToAutoLoad)
        assertEquals(listOf("name", "description", "when_to_use"), alpha.frontmatterKeys)
        val beta = outcome.skills.first { it.name == "Beta" }
        assertFalse("unknown frontmatter key disables auto-load safety", beta.safeToAutoLoad)
        assertEquals(listOf("name", "description", "version"), beta.frontmatterKeys)
        assertTrue(
            outcome.diagnostics.any { it.code == SkillDiagnosticCode.SKILL_INVALID_FRONTMATTER },
        )
        assertEquals(2, outcome.totalDiscovered)
    }

    @Test
    fun `missing frontmatter uses directory name while bad frontmatter requires fields`() {
        val skillsDir = File(tmp.root, "skills")
        writeSkill(skillsDir, "plain-skill", "Body without frontmatter")
        writeSkill(skillsDir, "missing-name", "---\ndescription: no name\n---\nBody")
        writeSkill(skillsDir, "missing-desc", "---\nname: Missing Desc\n---\nBody")
        val outcome = SkillCatalogScanner.discover(listOf(root(skillsDir)))
        assertEquals(listOf("plain-skill"), outcome.skills.map { it.name })
        val plain = outcome.skills.single()
        assertEquals("", plain.description)
        assertTrue(plain.safeToAutoLoad)
        assertTrue(
            outcome.diagnostics.any {
                it.code == SkillDiagnosticCode.SKILL_MISSING_NAME &&
                    it.severity == SkillDiagnosticSeverity.ERROR
            },
        )
        assertTrue(
            outcome.diagnostics.any {
                it.code == SkillDiagnosticCode.SKILL_MISSING_DESCRIPTION &&
                    it.skillName == "Missing Desc" &&
                    it.severity == SkillDiagnosticSeverity.ERROR
            },
        )
        assertEquals(1, outcome.totalDiscovered)
    }

    @Test
    fun `description truncates at 1024 chars and preserves surrogate pairs`() {
        val skillsDir = File(tmp.root, "skills")
        writeSkill(
            skillsDir,
            "long-desc",
            "---\nname: Long\ndescription: " + "a".repeat(1024) + "Z\n---\nBody",
        )
        writeSkill(
            skillsDir,
            "surrogate",
            "---\nname: Surrogate\ndescription: " + "b".repeat(1023) + "\uD83D\uDE00\n---\nBody",
        )
        val outcome = SkillCatalogScanner.discover(listOf(root(skillsDir)))
        val long = outcome.skills.first { it.name == "Long" }
        assertEquals(1024, long.description.length)
        assertEquals("a".repeat(1024), long.description)
        val surrogate = outcome.skills.first { it.name == "Surrogate" }
        assertEquals(1023, surrogate.description.length)
        assertEquals("b".repeat(1023), surrogate.description)
        assertEquals(
            2,
            outcome.diagnostics.count {
                it.code == SkillDiagnosticCode.SKILL_DESCRIPTION_TOO_LONG
            },
        )
    }

    @Test
    fun `disabled paths match canonical target and duplicate paths dedupe`() {
        val skillsDir = File(tmp.root, "skills")
        val realFile = writeSkill(skillsDir, "real", "---\nname: Real\ndescription: d\n---\nBody")
        Files.createSymbolicLink(
            File(skillsDir, "alias").toPath(),
            File(skillsDir, "real").toPath(),
        )
        val disabled = setOf(realFile.absolutePath)
        val skipped = SkillCatalogScanner.discover(listOf(root(skillsDir)), disabled)
        assertTrue(skipped.skills.isEmpty())
        assertEquals(0, skipped.totalDiscovered)

        Files.delete(File(skillsDir, "alias").toPath())
        val duplicateRoot = listOf(root(skillsDir), root(skillsDir))
        val deduped = SkillCatalogScanner.discover(duplicateRoot)
        assertEquals(listOf("Real"), deduped.skills.map { it.name })
        assertEquals(2, deduped.totalDiscovered)
    }

    @Test
    fun `root scan includes root-level and dot-system skills but skips hidden and escaped links`() {
        val skillsDir = File(tmp.root, "skills")
        val boundary = File(tmp.root, "boundary").also { it.mkdirs() }
        val inside = File(boundary, "skills")
        writeSkill(inside, "", "---\nname: Root Skill\ndescription: root\n---\nBody")
        writeSkill(inside, "real", "---\nname: Real\ndescription: real\n---\nBody")
        writeSkill(inside, ".system", "---\nname: System\ndescription: sys\n---\nBody")
        writeSkill(inside, ".hidden", "---\nname: Hidden\ndescription: hidden\n---\nBody")
        writeSkill(inside, "node_modules", "---\nname: Skip\ndescription: skip\n---\nBody")
        val outside = File(tmp.root, "outside").also { it.mkdirs() }
        writeSkill(outside, "escape", "---\nname: Escape\ndescription: escape\n---\nBody")
        Files.createSymbolicLink(
            File(inside, "escape-link").toPath(),
            File(outside, "escape").toPath(),
        )
        val outcome = SkillCatalogScanner.discover(
            listOf(root(inside, guest = "/g", boundary = boundary)),
        )
        assertEquals(
            setOf("Root Skill", "Real", "System"),
            outcome.skills.map { it.name }.toSet(),
        )
        assertEquals("/g/SKILL.md", outcome.skills.first { it.name == "Root Skill" }.path)
        assertFalse(outcome.skills.any { it.name == "Escape" })
    }

    @Test
    fun `roots map zcode priorities worktree boundary and guest paths`() {
        val home = File(tmp.root, "home").also { it.mkdirs() }
        val workspace = File(tmp.root, "workspace").also { it.mkdirs() }
        File(workspace, ".git").mkdirs()
        val nested = File(workspace, "nested").also { it.mkdirs() }
        val userRoots = SkillRoots.userRoots(home, guestHome = "/root")
        assertEquals(listOf(10, 20), userRoots.map { it.priority })
        assertEquals(
            listOf("/root/.zcode/skills", "/root/.agents/skills"),
            userRoots.map { it.guestPath },
        )
        assertEquals(
            listOf(SkillSource.ZCODE, SkillSource.AGENTS),
            userRoots.map { it.source },
        )
        assertTrue(userRoots.all { it.boundaryPath == home.canonicalPath })

        val project = SkillRoots.projectRoots(nested, guestWorkspace = "/var/minis/workspace")
        assertEquals(listOf(30, 40, 50, 60), project.map { it.priority })
        assertEquals("/var/minis/workspace/.zcode/skills", project[0].guestPath)
        assertNull(project[2].guestPath)
        val at = SkillRoots.projectRootsAt(workspace, guestWorkspace = "/var/minis/workspace")
        assertEquals(listOf(30, 40), at.map { it.priority })
        assertEquals(
            File(workspace, ".zcode/skills").toPath().toAbsolutePath().normalize().toString(),
            at[0].path,
        )
        val minis = SkillRoots.minisRoot(File(tmp.root, "minis-global/skills"))
        assertEquals(5, minis.priority)
        assertEquals(SkillSource.MINIS, minis.source)
        assertEquals("/var/minis/skills", minis.guestPath)
    }

    @Test
    fun `empty frontmatter is treated like absent frontmatter`() {
        val skillsDir = File(tmp.root, "skills")
        writeSkill(skillsDir, "empty-fm", "---\n---\nBody without fm")
        assertNull(SkillCatalogParser.extractFrontmatter("---\n---\nbody"))
        val outcome = SkillCatalogScanner.discover(listOf(root(skillsDir)))
        assertEquals(listOf("empty-fm"), outcome.skills.map { it.name })
        assertEquals("", outcome.skills.single().description)
        assertFalse(outcome.diagnostics.any { it.code == SkillDiagnosticCode.SKILL_MISSING_NAME })
        val loaded = SkillCatalogParser.readContent(outcome.skills.single())
        assertNotNull(loaded)
        assertEquals("Body without fm", loaded!!.content)
    }

    @Test
    fun `readContent rechecks canonical boundary after snapshot`() {
        val boundary = File(tmp.root, "boundary").also { it.mkdirs() }
        val skillsDir = File(boundary, "skills")
        val skillFile = writeSkill(
            skillsDir,
            "alpha",
            "---\nname: Alpha\ndescription: d\n---\nBody",
        )
        val outside = File(tmp.root, "outside.md").also { it.writeText("TOP SECRET") }
        val roots = listOf(root(skillsDir, "/g", boundary))
        val metadata = SkillCatalogScanner.discover(roots).skills.single()
        assertNotNull(SkillCatalogParser.readContent(metadata))
        skillFile.delete()
        Files.createSymbolicLink(skillFile.toPath(), outside.toPath())
        assertNull(SkillCatalogParser.readContent(metadata))
        assertNull(SkillCatalogScanner.load("Alpha", roots))
        val inside = File(boundary, "inside.md").also {
            it.writeText("---\nname: Alpha\ndescription: d\n---\nInside")
        }
        skillFile.delete()
        Files.createSymbolicLink(skillFile.toPath(), inside.toPath())
        val reloaded = SkillCatalogParser.readContent(metadata)
        assertNotNull(reloaded)
        assertEquals("Inside", reloaded!!.content)
    }

    @Test
    fun `root unreadable reports scan failed and drops root skill`() {
        val skillsDir = File(tmp.root, "blocked").also { it.mkdirs() }
        writeSkill(skillsDir, "", "---\nname: Root\ndescription: root\n---\nBody")
        writeSkill(skillsDir, "child", "---\nname: Child\ndescription: child\n---\nBody")
        Assume.assumeTrue("chmod read bit required", skillsDir.setReadable(false, false))
        try {
            Assume.assumeFalse(
                "permission bits must be enforced (not root)",
                Files.isReadable(skillsDir.toPath()),
            )
            val outcome = SkillCatalogScanner.discover(listOf(root(skillsDir)))
            assertTrue(outcome.skills.isEmpty())
            assertTrue(
                outcome.diagnostics.any {
                    it.code == SkillDiagnosticCode.SKILL_SCAN_FAILED &&
                        it.path == skillsDir.absolutePath
                },
            )
        } finally {
            skillsDir.setReadable(true, false)
        }
    }

    @Test
    fun `root probe error reports scan failed and returns empty root`() {
        val loop = File(tmp.root, "loop-link")
        Files.createSymbolicLink(loop.toPath(), loop.toPath())
        val outcome = SkillCatalogScanner.discover(listOf(root(loop)))
        assertTrue(outcome.skills.isEmpty())
        assertTrue(
            outcome.diagnostics.any {
                it.code == SkillDiagnosticCode.SKILL_SCAN_FAILED &&
                    it.path == loop.absolutePath
            },
        )
    }

    @Test
    fun `child skill probe error skips only that child with diagnostic`() {
        val boundary = File(tmp.root, "boundary").also { it.mkdirs() }
        val skillsDir = File(boundary, "skills")
        writeSkill(skillsDir, "good", "---\nname: Good\ndescription: good\n---\nBody")
        val badDir = File(skillsDir, "bad").also { it.mkdirs() }
        val loop = File(badDir, "SKILL.md")
        Files.createSymbolicLink(loop.toPath(), loop.toPath())
        val outcome = SkillCatalogScanner.discover(
            listOf(root(skillsDir, boundary = boundary)),
        )
        assertEquals(listOf("Good"), outcome.skills.map { it.name })
        assertTrue(
            outcome.diagnostics.any {
                it.code == SkillDiagnosticCode.SKILL_SCAN_FAILED &&
                    it.path == badDir.absolutePath
            },
        )
    }

    @Test
    fun `load strips frontmatter caps bytes and returns null for unknown skill`() {
        val skillsDir = File(tmp.root, "skills")
        val body = "0123456789".repeat(10)
        writeSkill(
            skillsDir,
            "alpha",
            "---\nname: Alpha\ndescription: alpha desc\n---\n$body",
        )
        val full = SkillCatalogScanner.load("alpha", listOf(root(skillsDir)))
        assertNotNull(full)
        assertEquals(body, full!!.content)
        assertEquals("alpha", full.metadata.id)
        assertFalse(full.truncated)
        val prefix = "---\nname: Alpha\ndescription: alpha desc\n---\n"
        val cap = prefix.length + 10
        val capped = SkillCatalogScanner.load("alpha", listOf(root(skillsDir)), maxBytes = cap)
        assertNotNull(capped)
        assertEquals(File(skillsDir, "alpha/SKILL.md").length(), capped!!.sizeBytes)
        assertEquals(cap, capped.bytesRead)
        assertTrue(capped.truncated)
        assertEquals("0123456789", capped.content)
        assertNull(SkillCatalogScanner.load("missing", listOf(root(skillsDir))))
        assertTrue(
            SkillCatalogScanner.discover(listOf(root(File(tmp.root, "absent")))).skills.isEmpty(),
        )
    }
}
