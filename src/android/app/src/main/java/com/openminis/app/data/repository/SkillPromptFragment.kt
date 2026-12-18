package com.openminis.app.data.repository

import com.openminis.app.data.PromptFragmentCap

/**
 * [P-16] Deterministic, bounded skill prompt-fragment builder.
 *
 * Selection priority is bundled > 7-day recent (updatedAt desc, id tiebreak)
 * > id asc. useCount is deliberately absent: reading a SKILL.md is
 * read-activity state and must never reshuffle the prompt prefix (F-A2-04).
 * Emitted entries and the omitted list are id-ordered, so repeated calls and
 * fresh repository instances produce byte-identical fragments for the same
 * store state. The result is capped at
 * [SkillRepository.MAX_SKILL_FRAGMENT_CHARS] characters including its note.
 */
object SkillPromptFragment {

    private const val RECENT_WINDOW_MS = 7L * 24 * 3600 * 1000
    private const val RECENT_SLOTS = 10
    private const val MAX_OMITTED_NAMES = 20
    private const val MAX_OMITTED_NAME_CHARS = 60

    private data class Selection(
        val selected: List<SkillRepository.Skill>,
        val omitted: List<SkillRepository.Skill>,
    )

    fun build(enabledInput: List<SkillRepository.Skill>, nowMs: Long): String? {
        val enabled = enabledInput.sortedBy { it.id }
        if (enabled.isEmpty()) return null
        val selection = select(enabled, nowMs)
        val maxChars = SkillRepository.MAX_SKILL_FRAGMENT_CHARS
        return PromptFragmentCap.cap(
            fragment(selection),
            maxChars,
            "…(skill list truncated at $maxChars chars; list /var/minis/skills/ to see all)",
        )
    }

    private fun select(enabled: List<SkillRepository.Skill>, nowMs: Long): Selection {
        val maxSkills = SkillRepository.MAX_SKILLS_IN_PROMPT
        if (enabled.size <= maxSkills) return Selection(enabled, emptyList())

        val picked = linkedMapOf<String, SkillRepository.Skill>()
        enabled.filter { it.importSource == SkillRepository.ImportSource.BUNDLED }
            .take(maxSkills)
            .forEach { picked.putIfAbsent(it.id, it) }
        val cutoff = nowMs - RECENT_WINDOW_MS
        val recentLimit = minOf(RECENT_SLOTS, maxSkills - picked.size).coerceAtLeast(0)
        enabled.asSequence()
            .filter { it.updatedAt > cutoff && it.id !in picked }
            .sortedWith(compareByDescending<SkillRepository.Skill> { it.updatedAt }.thenBy { it.id })
            .take(recentLimit)
            .forEach { picked.putIfAbsent(it.id, it) }
        val remaining = maxSkills - picked.size
        if (remaining > 0) {
            enabled.asSequence()
                .filter { it.id !in picked }
                .sortedBy { it.id }
                .take(remaining)
                .forEach { picked.putIfAbsent(it.id, it) }
        }
        val selected = picked.values.sortedBy { it.id }
        val selectedIds = selected.mapTo(HashSet(selected.size)) { it.id }
        val omitted = enabled.filter { it.id !in selectedIds }
        return Selection(selected, omitted)
    }

    private fun fragment(selection: Selection): String {
        val xml = renderXml(selection.selected)
        return buildString {
            append("Skills:\n")
            append(
                "Reusable instruction sets stored at /var/minis/skills/<name>/SKILL.md. " +
                    "Read the SKILL.md file to load full instructions before using a skill.\n\n",
            )
            append(xml)
            if (selection.omitted.isNotEmpty()) appendOmitted(selection.omitted)
        }
    }

    private fun renderXml(selected: List<SkillRepository.Skill>): String = buildString {
        append("<available_skills>\n")
        for (skill in selected) {
            var desc = skill.description
            if (desc.length > SkillRepository.MAX_SKILL_DESC_LENGTH) {
                desc = desc.substring(0, SkillRepository.MAX_SKILL_DESC_LENGTH) + "…"
            }
            append("  <skill>\n")
            append("    <name>").append(escapeXml(skill.name)).append("</name>\n")
            append("    <description>").append(escapeXml(desc)).append("</description>\n")
            append("    <path>/var/minis/skills/").append(skill.id).append("/SKILL.md</path>\n")
            append("  </skill>\n")
        }
        append("</available_skills>")
    }

    private fun StringBuilder.appendOmitted(omitted: List<SkillRepository.Skill>) {
        val names = omitted.take(MAX_OMITTED_NAMES).joinToString(", ") { skill ->
            if (skill.name.length > MAX_OMITTED_NAME_CHARS) {
                skill.name.take(MAX_OMITTED_NAME_CHARS) + "…"
            } else {
                skill.name
            }
        }
        append("\n\n")
        append(omitted.size).append(" more skills not shown above: ").append(names)
        append(". List /var/minis/skills/ or grep to search all.")
    }

    private fun escapeXml(text: String): String =
        text.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
}
