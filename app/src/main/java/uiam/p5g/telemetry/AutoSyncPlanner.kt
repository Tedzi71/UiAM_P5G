package uiam.p5g.telemetry

import uiam.p5g.data.model.TestSession

/** A session to upload, together with the samples whose id is greater than [afterSampleId]. */
data class SessionUpload(val session: TestSession, val afterSampleId: Long)

data class SyncPlan(val sessions: List<SessionUpload>, val qoeIds: List<Long>) {
    val isEmpty: Boolean get() = sessions.isEmpty() && qoeIds.isEmpty()
}

/**
 * Compares the local database with what the statistics server reports it already holds
 * and decides what still has to be uploaded. Kept free of Android dependencies so it can be unit tested.
 */
object AutoSyncPlanner {

    fun plan(
        localSessions: List<TestSession>,
        localMaxSampleId: Map<Long, Long>,
        localQoeIds: List<Long>,
        remote: RemoteSyncState
    ): SyncPlan {
        val sessionUploads = localSessions.mapNotNull { session ->
            val remoteSession = remote.sessions[session.id]
                ?: return@mapNotNull SessionUpload(session, afterSampleId = 0L)
            val localMax = localMaxSampleId[session.id] ?: 0L
            val hasNewSamples = localMax > remoteSession.maxSampleId
            val metadataChanged = session.endTime != remoteSession.endTime || session.name != remoteSession.name
            if (hasNewSamples || metadataChanged) {
                SessionUpload(session, afterSampleId = remoteSession.maxSampleId)
            } else {
                null
            }
        }
        val qoeUploads = localQoeIds.filter { it !in remote.qoeIds }
        return SyncPlan(sessionUploads, qoeUploads)
    }
}
