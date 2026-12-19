package com.openminis.app.scheduled

/**
 * [P-32 / ZC-RT-029] Explicit cap on scheduled-task creation.
 *
 * The scheduled list had no ceiling: repeated automation/tool calls could
 * register unbounded AlarmManager entries and tasks. ZCode caps automation
 * creation at 20 and answers with text instead of silently growing; the
 * Android port enforces the same cap on create (CLI returns the refusal text,
 * the manager refuses to persist beyond it).
 */
object ScheduledTaskPolicy {

    const val MAX_TASKS = 20

    fun canCreate(existingCount: Int): Boolean = existingCount < MAX_TASKS

    fun refusalMessage(existingCount: Int): String =
        "Scheduled task limit reached ($MAX_TASKS tasks, currently $existingCount). " +
            "Delete an existing scheduled task before creating another — " +
            "automation creation is capped at $MAX_TASKS."
}
