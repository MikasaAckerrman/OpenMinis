package com.openminis.app.offload

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.openminis.app.engine.PermissionMode
import com.openminis.app.tools.BgTaskPolicy
import com.openminis.app.tools.BgTaskTools
import com.openminis.app.tools.SubagentPermissionAndroid
import com.openminis.app.tools.SubagentPermissionPolicy
import com.openminis.app.tools.SubagentPermissionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [P-44] End-to-end restore regression on the Android SharedPreferences
 * adapters: permission snapshots, BG task registry and background subagent
 * runs must survive "process death" and be restored by [SubagentStartup.restore].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SubagentStartupRestoreTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        SubagentPermissionStore.resetForTests()
        SubagentBackgroundStore.resetForTests()
        BgTaskTools.resetForTest()
        AgentBoardLogic.markProcessStart(0L)
        context.getSharedPreferences(SubagentPermissionAndroid.PREFS, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("permission_mode_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("minis_bg_tasks", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("minis_subagent_runs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @After
    fun tearDown() {
        SubagentPermissionStore.resetForTests()
        SubagentBackgroundStore.resetForTests()
        BgTaskTools.resetForTest()
        AgentBoardLogic.markProcessStart(0L)
        context.getSharedPreferences(SubagentPermissionAndroid.PREFS, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("permission_mode_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("minis_bg_tasks", Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("minis_subagent_runs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun `markProcessStart only stamps the process start without touching prefs`() {
        val before = System.currentTimeMillis()
        SubagentStartup.markProcessStart()
        assertTrue(AgentBoardLogic.processStartMs >= before)
        assertFalse(
            context.getSharedPreferences(SubagentPermissionAndroid.PREFS, Context.MODE_PRIVATE).all.isNotEmpty(),
        )
    }

    @Test
    fun `restore brings back permission snapshot bg task and interrupted background run`() {
        val snapshot = SubagentPermissionPolicy.ChildPermissionSnapshot(
            sessionId = "child-restore",
            parentSessionId = "parent-1",
            mode = PermissionMode.EDIT,
            allowedTools = listOf("file_read", "shell_execute"),
            plugin = true,
        )
        SubagentPermissionAndroid.register(context, snapshot)
        SubagentBackgroundAndroid.attachTo(context)
        SubagentBackgroundStore.start(
            BackgroundRunRecord("bg-restore", null, "EXPLORE", "read memory", 1234L),
        )
        val bgJson = BgTaskPolicy.encodeSnapshots(
            listOf(
                BgTaskPolicy.Snapshot(
                    id = "task-restore",
                    sessionId = "session-1",
                    command = "sleep 1",
                    startedAtMs = 1234L,
                    state = BgTaskPolicy.STATE_RUNNING,
                    exitCode = null,
                    guestLogPath = "/var/minis/workspace/.bg/task-restore.log",
                    hostLogPath = "${context.cacheDir}/bg-tasks/task-restore.log",
                ),
            ),
        )
        context.getSharedPreferences("minis_bg_tasks", Context.MODE_PRIVATE)
            .edit().putString("tasks_json", bgJson).commit()

        // Simulate process death: in-memory stores and persistence bindings vanish.
        SubagentPermissionStore.resetForTests()
        SubagentBackgroundStore.resetForTests()
        BgTaskTools.resetForTest()

        SubagentStartup.restore(context)

        val restored = SubagentPermissionStore.snapshotFor("child-restore")
        assertNotNull(restored)
        assertEquals(PermissionMode.EDIT, restored!!.mode)
        assertEquals(listOf("file_read", "shell_execute"), restored.allowedTools)
        assertTrue(restored.plugin)
        assertEquals(
            PermissionMode.EDIT.name,
            context.getSharedPreferences("permission_mode_prefs", Context.MODE_PRIVATE)
                .getString("mode_child-restore", null),
        )
        assertEquals(BgTaskPolicy.STATE_LOST, BgTaskTools.get("task-restore")?.state)
        assertTrue(SubagentBackgroundStore.active().isEmpty())
        val cleared = context.getSharedPreferences("minis_subagent_runs", Context.MODE_PRIVATE)
            .getString("active_runs_json", "")
        assertTrue(cleared!!.contains("\"runs\":[]"))
    }
}
