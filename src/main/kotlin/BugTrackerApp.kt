package com.team.bugtracker

import java.io.IOException
import java.util.UUID

// --- Lightweight Room & Retrofit Annotations (mirrors AndroidX / Retrofit2 APIs) ---
@Target(AnnotationTarget.CLASS) annotation class Entity(val tableName: String)
@Target(AnnotationTarget.PROPERTY) annotation class PrimaryKey
@Target(AnnotationTarget.PROPERTY) annotation class ColumnInfo(val name: String)
@Target(AnnotationTarget.CLASS) annotation class Dao
@Target(AnnotationTarget.FUNCTION) annotation class Query(val value: String)
@Target(AnnotationTarget.FUNCTION) annotation class Insert
@Target(AnnotationTarget.FUNCTION) annotation class Update
@Target(AnnotationTarget.FUNCTION) annotation class Delete
@Target(AnnotationTarget.FUNCTION) annotation class GET(val value: String)
@Target(AnnotationTarget.FUNCTION) annotation class POST(val value: String)
@Target(AnnotationTarget.FUNCTION) annotation class PUT(val value: String)
@Target(AnnotationTarget.FUNCTION) annotation class DELETE(val value: String)

// --- Q1a: Room Entity Schema ---
@Entity(tableName = "issue_tickets")
data class IssueTicketEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "description") val description: String,
    @ColumnInfo(name = "priority") val priority: String,
    @ColumnInfo(name = "status") val status: String,
    @ColumnInfo(name = "created_at") val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "updated_at") val updatedAt: Long = System.currentTimeMillis(),
    @ColumnInfo(name = "sync_status") val syncStatus: String = "PENDING_CREATE",
    @ColumnInfo(name = "is_deleted") val isDeleted: Boolean = false
)

// --- Q1b: DAO Interface & Local SQLite-Backed Implementation ---
@Dao
interface IssueTicketDao {
    @Query("SELECT * FROM issue_tickets WHERE is_deleted = 0 ORDER BY created_at DESC")
    fun getActiveTickets(): List<IssueTicketEntity>

    @Query("SELECT * FROM issue_tickets WHERE sync_status != 'SYNCED'")
    fun getUnsyncedTickets(): List<IssueTicketEntity>

    @Insert fun upsertTicket(ticket: IssueTicketEntity)
    @Update fun updateTicket(ticket: IssueTicketEntity)
    @Delete fun hardDeleteTicket(ticket: IssueTicketEntity)
}

class InMemoryIssueTicketDao : IssueTicketDao {
    private val table = LinkedHashMap<String, IssueTicketEntity>()

    override fun getActiveTickets(): List<IssueTicketEntity> =
        table.values.filter { !it.isDeleted }.sortedByDescending { it.createdAt }

    override fun getUnsyncedTickets(): List<IssueTicketEntity> =
        table.values.filter { it.syncStatus != "SYNCED" }

    override fun upsertTicket(ticket: IssueTicketEntity) { table[ticket.id] = ticket }
    override fun updateTicket(ticket: IssueTicketEntity) { table[ticket.id] = ticket }
    override fun hardDeleteTicket(ticket: IssueTicketEntity) { table.remove(ticket.id) }
}

// --- Q1b: Retrofit Service Interface & Simulated Backend ---
data class ApiResponse<T>(val code: Int, val body: T?) {
    val isSuccessful: Boolean get() = code in 200..299
}

interface BugTrackerApiService {
    @GET("api/v1/issues") fun fetchRemoteTickets(): ApiResponse<List<IssueTicketEntity>>
    @POST("api/v1/issues") fun createRemoteTicket(ticket: IssueTicketEntity): ApiResponse<IssueTicketEntity>
    @PUT("api/v1/issues/{id}") fun updateRemoteTicket(id: String, ticket: IssueTicketEntity): ApiResponse<IssueTicketEntity>
    @DELETE("api/v1/issues/{id}") fun deleteRemoteTicket(id: String): ApiResponse<Unit>
}

class FakeRemoteBackendService : BugTrackerApiService {
    val serverStore = LinkedHashMap<String, IssueTicketEntity>()
    var isOnline: Boolean = true
    var transientFailuresRemaining: Int = 0

    private fun checkNetwork() {
        if (!isOnline) throw IOException("Network unreachable (Offline Mode)")
        if (transientFailuresRemaining > 0) {
            transientFailuresRemaining--
            throw IOException("HTTP 503 Service Unavailable (Transient Server Error)")
        }
    }

    override fun fetchRemoteTickets(): ApiResponse<List<IssueTicketEntity>> {
        checkNetwork()
        return ApiResponse(200, serverStore.values.toList())
    }

    override fun createRemoteTicket(ticket: IssueTicketEntity): ApiResponse<IssueTicketEntity> {
        checkNetwork()
        val synced = ticket.copy(syncStatus = "SYNCED")
        serverStore[synced.id] = synced
        return ApiResponse(201, synced)
    }

    override fun updateRemoteTicket(id: String, ticket: IssueTicketEntity): ApiResponse<IssueTicketEntity> {
        checkNetwork()
        val synced = ticket.copy(syncStatus = "SYNCED")
        serverStore[id] = synced
        return ApiResponse(200, synced)
    }

    override fun deleteRemoteTicket(id: String): ApiResponse<Unit> {
        checkNetwork()
        serverStore.remove(id)
        return ApiResponse(204, Unit)
    }
}

// --- Q1b: Repository Pattern with Offline-First CRUD & Bidirectional Sync ---
class IssueRepository(
    private val dao: IssueTicketDao,
    private val api: BugTrackerApiService
) {
    fun getVisibleIssues(): List<IssueTicketEntity> = dao.getActiveTickets()

    fun createIssueOffline(title: String, description: String, priority: String, status: String = "OPEN"): IssueTicketEntity {
        val entity = IssueTicketEntity(
            title = title, description = description, priority = priority, status = status, syncStatus = "PENDING_CREATE"
        )
        dao.upsertTicket(entity)
        return entity
    }

    fun updateIssueOffline(id: String, newStatus: String, newPriority: String) {
        val current = dao.getActiveTickets().first { it.id == id }
        val nextSync = if (current.syncStatus == "PENDING_CREATE") "PENDING_CREATE" else "PENDING_UPDATE"
        dao.updateTicket(current.copy(status = newStatus, priority = newPriority, updatedAt = System.currentTimeMillis() + 10, syncStatus = nextSync))
    }

    fun deleteIssueOffline(id: String) {
        val current = dao.getActiveTickets().first { it.id == id }
        if (current.syncStatus == "PENDING_CREATE") {
            dao.hardDeleteTicket(current)
        } else {
            dao.updateTicket(current.copy(isDeleted = true, syncStatus = "PENDING_DELETE", updatedAt = System.currentTimeMillis() + 20))
        }
    }

    fun syncBidirectional() {
        // 1. Push local pending mutations
        for (item in dao.getUnsyncedTickets()) {
            when (item.syncStatus) {
                "PENDING_CREATE" -> {
                    val res = api.createRemoteTicket(item)
                    if (res.isSuccessful && res.body != null) dao.upsertTicket(res.body)
                }
                "PENDING_UPDATE" -> {
                    val res = api.updateRemoteTicket(item.id, item)
                    if (res.isSuccessful && res.body != null) dao.upsertTicket(res.body)
                }
                "PENDING_DELETE" -> {
                    val res = api.deleteRemoteTicket(item.id)
                    if (res.isSuccessful) dao.hardDeleteTicket(item)
                }
            }
        }
        // 2. Pull remote updates with Last-Write-Wins conflict check
        val remoteRes = api.fetchRemoteTickets()
        if (remoteRes.isSuccessful && remoteRes.body != null) {
            val localById = dao.getActiveTickets().associateBy { it.id }
            for (remote in remoteRes.body) {
                val local = localById[remote.id]
                if (local == null || (local.syncStatus == "SYNCED" && remote.updatedAt >= local.updatedAt)) {
                    dao.upsertTicket(remote.copy(syncStatus = "SYNCED"))
                }
            }
        }
    }
}

// --- Q2: Lifecycle-Aware Form State & SavedStateHandle Bundle ---
class SavedStateHandle(private val bundle: MutableMap<String, Any?> = LinkedHashMap()) {
    operator fun set(key: String, value: Any?) { bundle[key] = value }
    @Suppress("UNCHECKED_CAST") fun <T> get(key: String): T? = bundle[key] as? T
    fun exportBundle(): Map<String, Any?> = bundle.toMap()
}

class TicketFormViewModel(
    private val state: SavedStateHandle,
    private val repository: IssueRepository
) {
    var title: String
        get() = state.get("title") ?: ""
        set(value) { state["title"] = value }

    var description: String
        get() = state.get("description") ?: ""
        set(value) { state["description"] = value }

    var priority: String
        get() = state.get("priority") ?: "MEDIUM"
        set(value) { state["priority"] = value }

    fun submitDraft(): IssueTicketEntity {
        val saved = repository.createIssueOffline(title, description, priority)
        title = ""; description = ""; priority = "MEDIUM"
        return saved
    }
}

// --- Q2a: WorkManager-Style Exponential Backoff Sync Worker ---
class TicketSyncWorker(
    private val repository: IssueRepository,
    private val maxAttempts: Int = 5,
    private val baseBackoffSeconds: Long = 10L
) {
    val backoffHistorySeconds = mutableListOf<Long>()

    fun executeWithExponentialBackoff(): Boolean {
        var attempt = 0
        while (attempt < maxAttempts) {
            try {
                repository.syncBidirectional()
                return true
            } catch (e: IOException) {
                attempt++
                if (attempt >= maxAttempts) return false
                val delaySec = baseBackoffSeconds * (1L shl (attempt - 1)) // 10s, 20s, 40s, 80s
                backoffHistorySeconds.add(delaySec)
            }
        }
        return false
    }
}
