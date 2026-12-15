package uiam.p5g

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uiam.p5g.data.model.TestSession
import uiam.p5g.telemetry.AutoSyncPlanner
import uiam.p5g.telemetry.RemoteSessionState
import uiam.p5g.telemetry.RemoteSyncState

class AutoSyncPlannerTest {

    private fun session(id: Long, name: String = "S$id", endTime: Long = 0L) =
        TestSession(id = id, name = name, startTime = 1000L, endTime = endTime)

    private val emptyRemote = RemoteSyncState(emptyMap(), emptySet())

    @Test
    fun emptyServerGetsEverything() {
        val plan = AutoSyncPlanner.plan(
            localSessions = listOf(session(1), session(2)),
            localMaxSampleId = mapOf(1L to 10L),
            localQoeIds = listOf(5L, 6L),
            remote = emptyRemote
        )
        assertEquals(listOf(1L, 2L), plan.sessions.map { it.session.id })
        assertTrue(plan.sessions.all { it.afterSampleId == 0L })
        assertEquals(listOf(5L, 6L), plan.qoeIds)
    }

    @Test
    fun upToDateServerNeedsNothing() {
        val remote = RemoteSyncState(
            sessions = mapOf(1L to RemoteSessionState(maxSampleId = 10L, endTime = 99L, name = "S1")),
            qoeIds = setOf(5L)
        )
        val plan = AutoSyncPlanner.plan(listOf(session(1, endTime = 99L)), mapOf(1L to 10L), listOf(5L), remote)
        assertTrue(plan.isEmpty)
    }

    @Test
    fun recordingSessionUploadsOnlyNewSamples() {
        val remote = RemoteSyncState(mapOf(1L to RemoteSessionState(10L, 0L, "S1")), emptySet())
        val plan = AutoSyncPlanner.plan(listOf(session(1)), mapOf(1L to 25L), emptyList(), remote)
        assertEquals(1, plan.sessions.size)
        assertEquals(10L, plan.sessions[0].afterSampleId)
    }

    @Test
    fun closedOrRenamedSessionResendsMetadata() {
        val remote = RemoteSyncState(
            mapOf(
                1L to RemoteSessionState(10L, 0L, "S1"),
                2L to RemoteSessionState(20L, 50L, "old name")
            ),
            emptySet()
        )
        val plan = AutoSyncPlanner.plan(
            localSessions = listOf(session(1, endTime = 77L), session(2, name = "new name", endTime = 50L)),
            localMaxSampleId = mapOf(1L to 10L, 2L to 20L),
            localQoeIds = emptyList(),
            remote = remote
        )
        assertEquals(listOf(1L, 2L), plan.sessions.map { it.session.id })
        assertEquals(listOf(10L, 20L), plan.sessions.map { it.afterSampleId })
    }

    @Test
    fun onlyMissingQoeResultsAreSent() {
        val remote = RemoteSyncState(emptyMap(), setOf(1L, 3L))
        val plan = AutoSyncPlanner.plan(emptyList(), emptyMap(), listOf(1L, 2L, 3L, 4L), remote)
        assertEquals(listOf(2L, 4L), plan.qoeIds)
    }
}
