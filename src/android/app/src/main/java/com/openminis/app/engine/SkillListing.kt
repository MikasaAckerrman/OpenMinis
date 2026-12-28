package com.openminis.app.engine

import java.security.MessageDigest
import java.util.Locale

/** [P-54] Persisted announcement metadata: skill display names + line fingerprints. */
data class SkillListingDelta(
    val names: List<String> = emptyList(),
    val fingerprints: List<String> = emptyList(),
)

data class SkillListingMetadata(
    val source: String = SkillCatalogContract.LISTING_SOURCE,
    val delta: SkillListingDelta? = null,
)

/** One history record; [content] is immutable once persisted. */
data class SkillListingEntry(
    val content: String,
    val metadata: SkillListingMetadata = SkillListingMetadata(),
    val kind: String = "attachment",
)

/**
 * [P-54] Append-only skills listing contract (ZCode `skills_listing`):
 * - heading and line format match the previous full listing byte-for-byte;
 * - fingerprints are the first 16 hex chars of SHA-256 over the full line;
 * - only new/changed lines are announced, removals produce nothing;
 * - a batch over the 20 000-char budget degrades to names+paths for all rows;
 * - fingerprints stay based on the full line so a bigger budget later does
 *   not re-announce an already announced batch.
 */
@Suppress("TooManyFunctions")
object SkillListing {
    private const val HEX_CHARS = "0123456789abcdef"
    private const val ELLIPSIS = "..."
    private const val ELLIPSIS_DROP = 1
    private const val NIBBLE_MASK = 0x0F
    private const val NIBBLE_SHIFT = 4

    fun displayName(skill: SkillMetadata): String = skill.qualifiedName ?: skill.name

    fun bareAliasSuffix(skill: SkillMetadata): String =
        if (skill.qualifiedName != null && skill.qualifiedName != skill.name) {
            " (also loadable as ${skill.name})"
        } else {
            ""
        }

    fun formatSkillLine(
        skill: SkillMetadata,
        maxDescriptionChars: Int = SkillCatalogContract.MAX_LISTING_DESCRIPTION_CHARS,
    ): String {
        val whenToUse = skill.whenToUse
        val description = if (!whenToUse.isNullOrEmpty()) {
            "${skill.description} - $whenToUse"
        } else {
            skill.description
        }
        val trimmed = if (description.length > maxDescriptionChars) {
            description.substring(0, maxDescriptionChars - ELLIPSIS_DROP) + ELLIPSIS
        } else {
            description
        }
        return "- ${displayName(skill)}: $trimmed${bareAliasSuffix(skill)} (file: ${skill.path})"
    }

    fun sortSkillsForListing(skills: List<SkillMetadata>): List<SkillMetadata> =
        skills.sortedWith(
            compareBy<SkillMetadata> { displayName(it).lowercase(Locale.ROOT) }
                .thenBy { displayName(it) },
        )

    fun buildSkillsContent(
        skills: List<SkillMetadata>,
        budget: Int = SkillCatalogContract.MAX_LISTING_CHARS,
    ): String = buildListing(skills, budget).content

    private fun buildListing(skills: List<SkillMetadata>, budget: Int): SkillListingContent {
        val safeBudget = budget.coerceAtLeast(0)
        val header = listOf(SkillCatalogContract.LISTING_HEADING, "")
        val sorted = sortSkillsForListing(skills)
        val full = (header + sorted.map { formatSkillLine(it) }).joinToString("\n")
        if (full.length <= safeBudget) return SkillListingContent(sorted, full)
        val namesOnly = header.joinToString("\n")
        val selected = ArrayList<SkillMetadata>()
        val rows = ArrayList<String>()
        var length = namesOnly.length
        for (skill in sorted) {
            val row = "- ${displayName(skill)}${bareAliasSuffix(skill)} (file: ${skill.path})"
            val nextLength = length + 1 + row.length
            // An overlong row is skipped instead of starving every later row.
            if (nextLength > safeBudget) continue
            rows.add(row)
            selected.add(skill)
            length = nextLength
        }
        val content = (header + rows).joinToString("\n").take(safeBudget)
        return SkillListingContent(selected, content)
    }

    fun fingerprintOf(line: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(line.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(SkillCatalogContract.FINGERPRINT_LENGTH)
        for (index in 0 until SkillCatalogContract.FINGERPRINT_LENGTH) {
            val byte = digest[index / 2].toInt()
            val nibble = if (index % 2 == 0) {
                (byte ushr NIBBLE_SHIFT) and NIBBLE_MASK
            } else {
                byte and NIBBLE_MASK
            }
            out.append(HEX_CHARS[nibble])
        }
        return out.toString()
    }

    fun parseSkillsListingDelta(
        names: List<String>?,
        fingerprints: List<String>?,
    ): SkillListingDelta? {
        if (names == null || fingerprints == null) return null
        val valid = names.size == fingerprints.size &&
            fingerprints.toSet().size == fingerprints.size
        return if (valid) {
            SkillListingDelta(names = names.toList(), fingerprints = fingerprints.toList())
        } else {
            null
        }
    }

    fun announcedFingerprints(entries: Iterable<SkillListingEntry>): Set<String> {
        val announced = HashSet<String>()
        for (entry in entries) {
            val valid = if (entry.kind == "attachment" &&
                entry.metadata.source == SkillCatalogContract.LISTING_SOURCE
            ) {
                entry.metadata.delta?.let {
                    parseSkillsListingDelta(it.names, it.fingerprints)
                }
            } else {
                null
            }
            if (valid != null) announced.addAll(valid.fingerprints)
        }
        return announced
    }

    @Suppress("ReturnCount")
    fun collect(
        outcome: SkillLoadOutcome,
        entries: List<SkillListingEntry> = emptyList(),
        tools: Collection<String> = listOf(SkillCatalogContract.SKILL_TOOL_NAME),
        metadataBudget: Int = SkillCatalogContract.MAX_LISTING_CHARS,
    ): SkillListingEntry? {
        if (outcome.skills.isEmpty() ||
            SkillCatalogContract.SKILL_TOOL_NAME !in tools
        ) {
            return null
        }
        val announced = announcedFingerprints(entries)
        val pending = sortSkillsForListing(outcome.skills).map { skill ->
            val line = formatSkillLine(skill)
            PendingSkill(skill = skill, fingerprint = fingerprintOf(line))
        }.filter { it.fingerprint !in announced }
        val unique = LinkedHashMap<String, PendingSkill>()
        for (item in pending) unique.putIfAbsent(item.fingerprint, item)
        if (unique.isEmpty()) return null
        val batch = unique.values.toList()
        val listing = buildListing(batch.map { it.skill }, metadataBudget)
        if (listing.skills.isEmpty()) return null
        val pendingBySkill = batch.associateBy { it.skill }
        val selected = listing.skills.mapNotNull { pendingBySkill[it] }
        val delta = SkillListingDelta(
            names = selected.map { displayName(it.skill) },
            fingerprints = selected.map { it.fingerprint },
        )
        return SkillListingEntry(
            content = listing.content,
            metadata = SkillListingMetadata(
                source = SkillCatalogContract.LISTING_SOURCE,
                delta = delta,
            ),
        )
    }

    fun expandSkillContextVariables(content: String, baseDirectory: String): String =
        SKILL_DIR_VARIABLE.replace(content) { baseDirectory }

    private val SKILL_DIR_VARIABLE =
        Regex("""\$\{(CLAUDE_SKILL_DIR|ZCODE_SKILL_DIR)\}""")

    private data class PendingSkill(val skill: SkillMetadata, val fingerprint: String)

    private data class SkillListingContent(
        val skills: List<SkillMetadata>,
        val content: String,
    )
}
