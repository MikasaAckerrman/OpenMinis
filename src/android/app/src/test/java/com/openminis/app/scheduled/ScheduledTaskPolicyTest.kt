package com.openminis.app.scheduled

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** [P-32 / ZC-RT-029] Scheduled task creation cap (20). */
class ScheduledTaskPolicyTest {

    @Test
    fun `cap is twenty tasks`() {
        assertEquals(20, ScheduledTaskPolicy.MAX_TASKS)
    }

    @Test
    fun `create is allowed below the cap and refused at or above it`() {
        assertTrue(ScheduledTaskPolicy.canCreate(0))
        assertTrue(ScheduledTaskPolicy.canCreate(19))
        assertFalse(ScheduledTaskPolicy.canCreate(20))
        assertFalse(ScheduledTaskPolicy.canCreate(21))
    }

    @Test
    fun `refusal is a human-readable text naming the limit`() {
        val msg = ScheduledTaskPolicy.refusalMessage(20)
        assertTrue(msg.contains("20"))
        assertTrue(msg.contains("limit reached"))
    }
}
