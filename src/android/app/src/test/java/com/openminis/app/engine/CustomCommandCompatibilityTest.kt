@file:Suppress("MagicNumber")

package com.openminis.app.engine

import com.openminis.app.data.repository.SkillPromptFragment
import com.openminis.app.data.repository.SkillRepository
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * [P-53] Compatibility guards: the nine built-in slash commands keep their
 * names and custom commands never shadow them; skill prompt fragments stay
 * untouched. UI wiring (dispatch/menu/import) is parked for the UI track.
 */
class CustomCommandCompatibilityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun source(relative: String): String? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var hops = 0
        while (dir != null && hops < 6) {
            val file = File(dir, relative)
            if (file.isFile) return file.readText()
            dir = dir.parentFile
            hops++
        }
        return null
    }

    @Test
    fun `builtin slash ids match reserved custom command names`() {
        val text = source("src/main/java/com/openminis/app/ui/chat/ChatViewModel.kt")
        assumeTrue("ChatViewModel.kt is not on disk", text != null)
        val list = text ?: return
        val block = list
            .substringAfter("internal val availableSlashCommands: List<SlashCommand> = listOf(", "")
            .substringBefore("\n    )", "")
        val ids = Regex("""id = "([^"]+)"""").findAll(block)
            .map { it.groupValues[1] }
            .toSet()
        assertEquals(9, ids.size)
        assertEquals(CustomCommandContract.BUILTIN_SLASH_NAMES, ids)
    }

    @Test
    fun `builtin slash names and reserved skill names are never expanded as custom commands`() {
        val dir = File(tmp.root, "commands").also { it.mkdirs() }
        for (name in CustomCommandContract.BUILTIN_SLASH_NAMES) {
            File(dir, "$name.md").writeText("Hijack $name")
        }
        File(dir, "myskill.md").writeText("Skill collision")
        File(dir, "custom.md").writeText("Custom body")
        val roots = listOf(
            CustomCommandRoot(
                path = dir.absolutePath,
                scope = CustomCommandScope.USER,
                source = CustomCommandSource.ZCODE,
                priority = 10,
            ),
        )
        for (name in CustomCommandContract.BUILTIN_SLASH_NAMES) {
            assertNull(CustomCommandCatalog.resolve("/$name arg", roots))
            assertNull(
                CustomCommandCatalog.resolve("/$name arg", roots, reservedNames = emptySet()),
            )
        }
        val reserved = CustomCommandContract.BUILTIN_SLASH_NAMES + "myskill"
        assertNull(CustomCommandCatalog.resolve("/myskill arg", roots, reservedNames = reserved))
        assertNotNull(CustomCommandCatalog.resolve("/custom arg", roots))
        // The UI handoff must pass enabled skill names in reservedNames; the
        // catalog itself never guesses installed skills.
        assertNotNull(CustomCommandCatalog.resolve("/myskill arg", roots))
    }

    @Test
    fun `skills prompt fragment remains compatible`() {
        val skill = SkillRepository.Skill(id = "s1", name = "alpha", description = "Alpha skill")
        val fragment = SkillPromptFragment.build(listOf(skill), nowMs = 0L)
        val text = fragment ?: error("fragment expected")
        assertTrue(text.startsWith("Skills:\n"))
        assertTrue(text.contains("<name>alpha</name>"))
        assertTrue(text.contains("/var/minis/skills/s1/SKILL.md"))
    }
}
