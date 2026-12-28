@file:Suppress("MagicNumber")

package com.openminis.app.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-54] Append-only skills_listing: 20k budget, 250 desc cap, fingerprints. */
class SkillListingTest {

    private fun skill(
        name: String,
        description: String = "$name skill",
        path: String = "/skills/$name/SKILL.md",
        whenToUse: String? = null,
        qualifiedName: String? = null,
    ): SkillMetadata = SkillMetadata(
        name = name,
        id = name,
        description = description,
        whenToUse = whenToUse,
        qualifiedName = qualifiedName,
        path = path,
        directory = "/skills/$name",
        rootPath = "/skills",
        hostPath = path,
        hostDirectory = "/skills/$name",
        scope = SkillScope.USER,
        source = SkillSource.ZCODE,
    )

    private fun outcome(vararg skills: SkillMetadata): SkillLoadOutcome =
        SkillLoadOutcome(skills.toList(), emptyList(), skills.size)

    @Test
    fun `first listing is byte-identical and no announcement without Skill tool`() {
        val outcome = outcome(skill("beta"), skill("alpha"))
        val entry = SkillListing.collect(outcome, emptyList(), listOf("Skill"))
            ?: error("expected listing entry")
        assertEquals(
            "The following skills are available for use with the Skill tool:\n\n" +
                "- alpha: alpha skill (file: /skills/alpha/SKILL.md)\n" +
                "- beta: beta skill (file: /skills/beta/SKILL.md)",
            entry.content,
        )
        assertEquals("skills_listing", entry.metadata.source)
        assertEquals(listOf("alpha", "beta"), entry.metadata.delta?.names)
        assertEquals(2, entry.metadata.delta?.fingerprints?.size)
        assertNull(SkillListing.collect(outcome, listOf(entry), listOf("Skill")))
        assertNull(
            SkillListing.collect(
                SkillLoadOutcome(emptyList(), emptyList(), 0),
                emptyList(),
                listOf("Skill"),
            ),
        )
        assertNull(SkillListing.collect(outcome, emptyList(), listOf("Read")))
    }

    @Test
    fun `announces only new or changed lines and stays silent on removal and restore`() {
        val initial = SkillListing.collect(outcome(skill("alpha"), skill("beta")), emptyList())!!
        val gamma = skill("gamma")
        val added = SkillListing.collect(
            outcome(skill("alpha"), skill("beta"), gamma),
            listOf(initial),
        )!!
        assertEquals(
            "The following skills are available for use with the Skill tool:\n\n" +
                "- gamma: gamma skill (file: /skills/gamma/SKILL.md)",
            added.content,
        )
        assertEquals(listOf("gamma"), added.metadata.delta?.names)
        assertNull(SkillListing.collect(outcome(skill("alpha")), listOf(initial, added)))
        assertNull(
            SkillListing.collect(
                outcome(skill("alpha"), skill("beta")),
                listOf(initial, added),
            ),
        )
        val changed = SkillListing.collect(
            outcome(skill("alpha", description = "new text"), skill("beta")),
            listOf(initial, added),
        )!!
        assertEquals(listOf("alpha"), changed.metadata.delta?.names)
        assertTrue(changed.content.contains("- alpha: new text (file: /skills/alpha/SKILL.md)"))
    }

    @Test
    fun `over-budget batch degrades to names and is not re-announced when budget grows`() {
        val skills = listOf(
            skill("alpha", description = "x".repeat(200)),
            skill("beta", description = "y".repeat(200)),
        )
        val entry = SkillListing.collect(
            outcome(*skills.toTypedArray()),
            emptyList(),
            metadataBudget = 200,
        )!!
        assertTrue(entry.content.contains("- alpha (file: /skills/alpha/SKILL.md)"))
        assertTrue(entry.content.contains("- beta (file: /skills/beta/SKILL.md)"))
        assertFalse(entry.content.contains("xxx"))
        assertNull(SkillListing.collect(outcome(*skills.toTypedArray()), listOf(entry), metadataBudget = 200))
        assertNull(
            SkillListing.collect(
                outcome(*skills.toTypedArray()),
                listOf(entry),
                metadataBudget = SkillCatalogContract.MAX_LISTING_CHARS,
            ),
        )
    }

    @Test
    fun `default 20k budget degrades a large listing to names and paths`() {
        val skills = (1..250).map { index ->
            skill("skill-%03d".format(index), description = "d".repeat(200))
        }
        val entry = SkillListing.collect(outcome(*skills.toTypedArray()), emptyList())!!
        assertTrue(entry.content.length <= SkillCatalogContract.MAX_LISTING_CHARS)
        assertFalse(entry.content.contains("dddd"))
        assertTrue(entry.content.contains("- skill-001 (file: /skills/skill-001/SKILL.md)"))
        assertEquals(250, entry.metadata.delta?.fingerprints?.size)
        assertEquals(20_000, SkillCatalogContract.MAX_LISTING_CHARS)
    }

    @Test
    fun `names-only degradation respects 20k budget and later batches announce the rest`() {
        val skills = (1..500).map { index ->
            val name = "skill-%03d".format(index)
            skill(
                name = name,
                description = "d".repeat(200),
                path = "/var/minis/skills/$name/SKILL.md",
            )
        }
        val outcome = outcome(*skills.toTypedArray())
        val entries = ArrayList<SkillListingEntry>()
        val fingerprints = HashSet<String>()
        var batches = 0
        while (true) {
            val entry = SkillListing.collect(outcome, entries) ?: break
            assertTrue(entry.content.length <= SkillCatalogContract.MAX_LISTING_CHARS)
            assertFalse(entry.content.contains("dddd"))
            assertTrue(entry.content.startsWith(SkillCatalogContract.LISTING_HEADING))
            val delta = entry.metadata.delta ?: error("delta missing")
            assertEquals(delta.names.size, delta.fingerprints.size)
            fingerprints.addAll(delta.fingerprints)
            entries.add(entry)
            batches++
            if (batches > 10) error("listing did not converge")
        }
        assertEquals(500, fingerprints.size)
        assertTrue(batches >= 2)
        assertTrue(
            entries.first().content.contains(
                "- skill-001 (file: /var/minis/skills/skill-001/SKILL.md)",
            ),
        )
        assertEquals(500, SkillListing.announcedFingerprints(entries).size)
        assertNull(SkillListing.collect(outcome, entries))
    }

    @Test
    fun `overlong names-only row does not starve later rows`() {
        val longName = "a".repeat(80)
        val first = skill(
            longName,
            description = "d".repeat(200),
            path = "/s/$longName/SKILL.md",
        )
        val second = skill("b", description = "d".repeat(200), path = "/s/b/SKILL.md")
        val outcome = outcome(first, second)
        val entry = SkillListing.collect(outcome, emptyList(), metadataBudget = 100)
            ?: error("shorter row must still be announced")
        assertTrue(entry.content.length <= 100)
        assertTrue(entry.content.contains("- b (file: /s/b/SKILL.md)"))
        assertEquals(listOf("b"), entry.metadata.delta?.names)
        assertNull(SkillListing.collect(outcome, listOf(entry), metadataBudget = 100))
    }

    @Test
    fun `format includes when_to_use alias suffix and truncates description`() {
        val aliased = skill(
            "pptx",
            description = "Create slides",
            whenToUse = "when asked",
            qualifiedName = "docs:pptx",
        )
        assertEquals(
            "- docs:pptx: Create slides - when asked" +
                " (also loadable as pptx) (file: /skills/pptx/SKILL.md)",
            SkillListing.formatSkillLine(aliased),
        )
        assertEquals(
            "- demo: desc (file: /skills/demo/SKILL.md)",
            SkillListing.formatSkillLine(skill("demo", description = "desc", whenToUse = "")),
        )
        val long = skill("long", description = "x".repeat(300))
        val line = SkillListing.formatSkillLine(long)
        assertTrue(line.startsWith("- long: ${"x".repeat(249)}..."))
        assertEquals(250, SkillCatalogContract.MAX_LISTING_DESCRIPTION_CHARS)
    }

    @Test
    fun `legacy malformed and duplicate-fingerprint entries are ignored`() {
        val skills = outcome(skill("alpha"), skill("beta"))
        val legacy = SkillListingEntry(
            content = "legacy",
            metadata = SkillListingMetadata(source = "skills_listing", delta = null),
        )
        val malformed = SkillListingEntry(
            content = "bad",
            metadata = SkillListingMetadata(
                source = "skills_listing",
                delta = SkillListingDelta(names = listOf("alpha"), fingerprints = emptyList()),
            ),
        )
        val duplicate = SkillListingEntry(
            content = "dup",
            metadata = SkillListingMetadata(
                source = "skills_listing",
                delta = SkillListingDelta(
                    names = listOf("a", "b"),
                    fingerprints = listOf("f", "f"),
                ),
            ),
        )
        val entry = SkillListing.collect(skills, listOf(legacy, malformed, duplicate))!!
        assertEquals(listOf("alpha", "beta"), entry.metadata.delta?.names)
    }

    @Test
    fun `compact replay fills missing lines from the kept segment only`() {
        val initial = SkillListing.collect(outcome(skill("alpha"), skill("beta")), emptyList())!!
        val added = SkillListing.collect(
            outcome(skill("alpha"), skill("beta"), skill("gamma")),
            listOf(initial),
        )!!
        val compacted = SkillListing.collect(
            outcome(skill("alpha"), skill("beta"), skill("gamma")),
            listOf(added),
        )!!
        assertEquals(listOf("alpha", "beta"), compacted.metadata.delta?.names)
        assertNull(
            SkillListing.collect(
                outcome(skill("alpha"), skill("beta"), skill("gamma")),
                listOf(initial, added),
            ),
        )
    }

    @Test
    fun `fingerprints are 16 hex chars and context variables expand`() {
        val fingerprint = SkillListing.fingerprintOf("- a: b (file: /x)")
        assertEquals(16, fingerprint.length)
        assertTrue(fingerprint.all { it in "0123456789abcdef" })
        assertEquals(
            "Read /skills/demo/ref and /skills/demo/notes; keep /skills/other?",
            SkillListing.expandSkillContextVariables(
                "Read \${CLAUDE_SKILL_DIR}/ref and \${ZCODE_SKILL_DIR}/notes; " +
                    "keep /skills/other?",
                "/skills/demo",
            ),
        )
        assertEquals(
            "Read /skills/demo/a and \${OTHER_SKILL_DIR}/b",
            SkillListing.expandSkillContextVariables(
                "Read \${CLAUDE_SKILL_DIR}/a and \${OTHER_SKILL_DIR}/b",
                "/skills/demo",
            ),
        )
    }
}
