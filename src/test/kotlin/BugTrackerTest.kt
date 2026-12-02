package com.team.bugtracker

import org.junit.Assert.*
import org.junit.Test

class BugTrackerTest {

    @Test
    fun q1_roomSchemaAndOfflineCrudWithBidirectionalRetrofitSync() {
        val dao = InMemoryIssueTicketDao()
        val api = FakeRemoteBackendService().apply { isOnline = false }
        val repo = IssueRepository(dao, api)

        // Pre-seed an existing remote ticket that the client hasn't pulled yet
        val remoteExisting = IssueTicketEntity(
            id = "srv-101", title = "Login OAuth timeout", description = "504 on token refresh",
            priority = "HIGH", status = "OPEN", syncStatus = "SYNCED"
        )
        api.serverStore[remoteExisting.id] = remoteExisting

        // Offline CREATE & UPDATE
        val created = repo.createIssueOffline("Room migration crash", "Missing fallback migration", "CRITICAL")
        repo.updateIssueOffline(created.id, newStatus = "IN_PROGRESS", newPriority = "HIGH")
        assertEquals("PENDING_CREATE", dao.getUnsyncedTickets().first().syncStatus)

        // Reconnect and execute bidirectional sync (push local + pull remote)
        api.isOnline = true
        repo.syncBidirectional()

        assertEquals(0, dao.getUnsyncedTickets().size)
        assertEquals(2, repo.getVisibleIssues().size)
        assertEquals("IN_PROGRESS", api.serverStore[created.id]?.status)

        // Offline DELETE (tombstone) -> sync removes from both local Room and remote server
        api.isOnline = false
        repo.deleteIssueOffline(created.id)
        assertEquals(1, repo.getVisibleIssues().size)

        api.isOnline = true
        repo.syncBidirectional()
        assertNull(api.serverStore[created.id])
        assertEquals(0, dao.getUnsyncedTickets().size)
    }

    @Test
    fun q2_lifecycleRotationPauseAndProcessKillPreservesData() {
        val sharedDao = InMemoryIssueTicketDao()
        val api = FakeRemoteBackendService().apply { isOnline = false }
        val repo = IssueRepository(sharedDao, api)

        // User starts typing a bug report before rotation / onPause
        val savedState = SavedStateHandle()
        val vmBeforeRotation = TicketFormViewModel(savedState, repo)
        vmBeforeRotation.title = "Memory leak in RecyclerView"
        vmBeforeRotation.description = "Adapter holds Activity context"
        vmBeforeRotation.priority = "HIGH"

        // Simulate Activity recreation (screen rotation / onPause -> onResume)
        val restoredBundle = SavedStateHandle(savedState.exportBundle().toMutableMap())
        val vmAfterRotation = TicketFormViewModel(restoredBundle, repo)
        assertEquals("Memory leak in RecyclerView", vmAfterRotation.title)
        assertEquals("HIGH", vmAfterRotation.priority)

        // Submit offline -> simulate OS process kill (new Repository instance over persistent DB)
        val persistedTicket = vmAfterRotation.submitDraft()
        val repoAfterProcessKill = IssueRepository(sharedDao, api)
        assertEquals(1, repoAfterProcessKill.getVisibleIssues().size)
        assertEquals(persistedTicket.id, repoAfterProcessKill.getVisibleIssues().first().id)
    }

    @Test
    fun q2a_exponentialBackoffRetriesSucceedAfterTransientFailures() {
        val dao = InMemoryIssueTicketDao()
        val api = FakeRemoteBackendService().apply {
            isOnline = true
            transientFailuresRemaining = 3 // Fail first 3 sync attempts with HTTP 503
        }
        val repo = IssueRepository(dao, api)
        repo.createIssueOffline("Offline attachment upload", "Queue PNG logs", "MEDIUM")

        val worker = TicketSyncWorker(repository = repo, maxAttempts = 5, baseBackoffSeconds = 10L)
        val synced = worker.executeWithExponentialBackoff()

        assertTrue(synced)
        assertEquals(listOf(10L, 20L, 40L), worker.backoffHistorySeconds)
        assertEquals(0, dao.getUnsyncedTickets().size)
    }
}
