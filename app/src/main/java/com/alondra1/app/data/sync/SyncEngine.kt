package com.alondra1.app.data.sync

import androidx.room.withTransaction
import com.alondra1.app.auth.ApiClient
import com.alondra1.app.auth.ApiException
import com.alondra1.app.auth.SessionStore
import com.alondra1.app.core.Ids
import com.alondra1.app.core.TimeSource
import com.alondra1.app.data.local.AppDatabase
import com.alondra1.app.data.local.OutboxEntity
import com.alondra1.app.data.local.SyncIssueEntity
import com.alondra1.app.data.notifications.ReminderScheduler
import com.alondra1.app.domain.SpaceTemplates
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.time.Instant

/** Sync states shown to the user (Windows integration spec §6.6, same names on both clients). */
enum class SyncState { LOCAL_ONLY, SIGN_IN_REQUIRED, PLAN_REQUIRED, READY_OFF, BOOTSTRAPPING, SYNCING, SYNCED, OFFLINE, PAUSED, AUTH_REQUIRED, READ_ONLY_PLAN, CONFLICT, ERROR_RETRYABLE, ERROR_PERMANENT }

data class SyncStatus(val state: SyncState = SyncState.LOCAL_ONLY, val lastSynced: Instant? = null, val message: String? = null)

/** The sync issue's entity type when a Private Space claim needs the personal space. */
const val PRIVATE_SPACE_ISSUE = "private_space"

/** Shown when another account is signed in than the one this phone's data was synced with. */
const val OTHER_ACCOUNT = "The tasks on this phone were synced with another account. Sign in with that account to sync them. Nothing was changed."

const val PLAN_MESSAGE = "Cloud Sync isn't available for this space yet. Your data stays on this device; Todelora tries again later."
const val READ_ONLY_MESSAGE = "The plan ended: cloud data is read-only. New changes stay on this device."

/** Codes of a reached limit (backend PLAN-LIM-01 and the technical caps): the change is held, not retried at every sync. */
const val LIMIT_REACHED = "LIMIT_REACHED"
const val STORAGE_QUOTA_EXCEEDED = "STORAGE_QUOTA_EXCEEDED"

/** `sync_held` entity type of a task whose file the cloud had no room for (the task itself still syncs). */
const val HELD_TASK_FILE = "task_file"

data class MergePreview(val localTasks: Int, val localLists: Int, val localNotes: Int, val localEvents: Int, val cloudObjects: Long?)

/**
 * Optional paid Cloud Sync. The local database stays the source of the UI; this replicates authorized changes.
 * Push first (from the durable outbox), then pull (ordered change feed); a pulled change never overwrites an item
 * with unsent local edits. Conflicts keep both versions: the server copy under the original id, the local version as
 * a conflict copy, plus a "Sync issues" entry. Nothing here ever deletes local data because of a server error.
 */
class SyncEngine(
    private val db: AppDatabase,
    private val api: ApiClient,
    private val session: SessionStore,
    private val time: TimeSource,
    private val reminders: ReminderScheduler,
    private val backupDir: File?,
    /** Pictures in notes (null: notes sync without pictures, e.g. in tests that do not need them). */
    private val assets: com.alondra1.app.data.repository.NoteAssets? = null,
    /** Files attached to tasks (null: tasks sync with their attachment metadata only). */
    private val taskFiles: com.alondra1.app.data.repository.TaskFiles? = null,
) {
    private val lock = Mutex()
    private val sync = db.sync()
    private val _status = MutableStateFlow(SyncStatus())
    val status: StateFlow<SyncStatus> = _status

    // ------------------------------------------------------------------------------------------- adaptive sync (BL-098)

    /**
     * True while the last heartbeat reported `capabilities.auto_resolve`: task mutations then ask the server to merge a
     * stale base (`conflict_policy: auto`) instead of answering a conflict. Off by default, so old servers see nothing new.
     */
    @Volatile var autoResolve: Boolean = false
    /** Server time minus this phone's time, from the last heartbeat: added to local edit times when they are stamped. */
    @Volatile var clockOffsetMillis: Long = 0
    /** Told about a push answer's `sync_hint` (the scheduler shortens the interval for a while). */
    @Volatile var onSyncHint: ((SyncHint) -> Unit)? = null
    /** A `sync_hint` asked for a pull after this run's pull already ran. */
    private var pullAgain = false
    /** Mutation ids sent in the current push with conflict_policy auto. */
    private val autoSent = mutableSetOf<String>()
    /** The space of the current run, and its entitlements once a limit refused something in it (asked at most once). */
    private var runTenant: String? = null
    private var runEntitlements: com.alondra1.app.auth.Entitlements? = null
    private var runEntitlementsAsked = false

    /** Tasks on this phone that no cloud has yet (made without an account, or before sync started). */
    suspend fun unsyncedTaskCount(): Int = db.tasks().all().count { it.serverVersion == null }

    /** Queued local changes not yet acknowledged by the server. */
    suspend fun pendingCount(): Int = sync.outbox().size

    /** The event stream said access to the space ended (`revoked`): the same as TENANT_NOT_FOUND. */
    suspend fun revoked(): SyncStatus = lock.withLock { fail(ApiException(404, "TENANT_NOT_FOUND", "Access to this space ended.")) }

    private fun set(state: SyncState, message: String? = null, synced: Boolean = false) {
        _status.value = SyncStatus(state, if (synced) time.now() else _status.value.lastSynced, message)
    }

    // ------------------------------------------------------------------------------------------- enable / disable

    suspend fun preview(cloudObjects: Long?): MergePreview = MergePreview(
        localTasks = db.tasks().all().size,
        localLists = db.taskLists().active().size,
        localNotes = db.notes().all().size,
        localEvents = db.events().all().size,
        cloudObjects = cloudObjects,
    )

    /**
     * First sync for [tenantId] (after the user confirmed the merge preview): back up the local database, download the
     * cloud copy, merge it, queue everything local the cloud does not have, then sync.
     */
    suspend fun enable(tenantId: String): SyncStatus = lock.withLock {
        if (otherAccount()) {
            set(SyncState.ERROR_PERMANENT, OTHER_ACCOUNT)
            return@withLock _status.value
        }
        set(SyncState.BOOTSTRAPPING)
        try {
            backupDatabase()
            session.setSync(tenantId, true)
            bootstrap(tenantId)
        } catch (e: ApiException) {
            return@withLock fail(e)
        }
        null
    }.let { it ?: syncNow() }

    /**
     * True when this phone's data was synced with one account and another is signed in now. Syncing would mix the two
     * accounts' data here and let the next account see it (analytics spec §9.3 MIG-09), so it is refused.
     */
    fun otherAccount(): Boolean {
        val bound = session.state.value.boundUser
        val user = session.userId()
        return !bound.isNullOrEmpty() && !user.isNullOrEmpty() && !bound.equals(user, ignoreCase = true)
    }

    /**
     * The person turned Cloud Sync off on this device. Local data stays; queued changes stay queued for a later
     * re-enable, and the automatic turn-on at sign-in leaves it off until they turn it on again or sign in anew.
     */
    fun pause() {
        session.setSync(session.state.value.tenantId, false)
        session.setSyncOff(true)
        set(SyncState.PAUSED)
    }

    /** The automatic turn-on found that the space's plan has no Cloud Sync: nothing is sent, the data stays here. */
    fun planRequired(readOnly: Boolean = false) {
        set(if (readOnly) SyncState.READ_ONLY_PLAN else SyncState.PLAN_REQUIRED, if (readOnly) READ_ONLY_MESSAGE else PLAN_MESSAGE)
    }

    /** The automatic turn-on refused because this phone's data belongs to another account (MIG-09). */
    fun refuseOtherAccount() = set(SyncState.ERROR_PERMANENT, OTHER_ACCOUNT)

    /** The automatic turn-on could not reach the cloud or was refused before sync started ([ApiException]). */
    fun startFailed(e: ApiException): SyncStatus = fail(e)

    private fun backupDatabase() {
        val dir = backupDir ?: return
        runCatching {
            db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(TRUNCATE)").close()
            val source = File(db.openHelper.writableDatabase.path ?: return)
            dir.mkdirs()
            source.copyTo(File(dir, "pre-sync-${time.now().toEpochMilli()}.db"), overwrite = true)
            // Keep the three newest backups.
            dir.listFiles { f -> f.name.startsWith("pre-sync-") }?.sortedByDescending { it.name }?.drop(3)?.forEach { it.delete() }
        }
    }

    // ------------------------------------------------------------------------------------------- bootstrap

    private suspend fun bootstrap(tenantId: String) {
        var pageToken: String? = null
        var cursor: String
        val remoteIds = mutableMapOf<String, MutableSet<String>>()
        do {
            val path = "/v1/sync/bootstrap?limit=500" + (pageToken?.let { "&page_token=$it" } ?: "")
            val page = api.call("GET", path, tenant = tenantId)
            cursor = page["cursor"]!!.jsonPrimitive.content
            val items = (page["items"] as? JsonArray).orEmpty().map { it.jsonObject }
            db.withTransaction {
                items.forEach { item ->
                    val type = item["resource_type"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    item["resource_id"]?.jsonPrimitive?.contentOrNull?.let { remoteIds.getOrPut(type) { mutableSetOf() }.add(it) }
                    applyUpsert(item, merging = true)
                }
            }
            pageToken = page["next_page_token"]?.jsonPrimitive?.contentOrNull
        } while (pageToken != null)

        db.withTransaction {
            adoptRemoteDefaultList()
            // Everything local that the cloud does not have yet goes up as a create.
            db.listGroups().active().filter { it.serverVersion == null && it.id !in remoteIds["group"].orEmpty() }.forEach { enqueue(EntityType.LIST_GROUP, it.id) }
            db.taskLists().active().filter { it.serverVersion == null && it.id !in remoteIds["list"].orEmpty() }.forEach { enqueue(EntityType.TASK_LIST, it.id) }
            db.tasks().all().filter { it.serverVersion == null && it.id !in remoteIds["task"].orEmpty() }.forEach { enqueue(EntityType.TASK, it.id) }
            db.noteFolders().active().filter { it.serverVersion == null && it.id !in remoteIds["note_folder"].orEmpty() }.forEach { enqueue(EntityType.NOTE_FOLDER, it.id) }
            db.notes().all().filter { it.serverVersion == null && it.id !in remoteIds["note"].orEmpty() }.forEach { enqueue(EntityType.NOTE, it.id) }
            db.events().all().filter { it.serverVersion == null && it.id !in remoteIds["event"].orEmpty() }.forEach { enqueue(EntityType.EVENT, it.id) }
            db.tags().active().filter { it.serverVersion == null && it.id !in remoteIds["tag"].orEmpty() }.forEach { enqueue(EntityType.TAG, it.id) }
            db.tags().assigned().filter { it.serverVersion == null && it.id !in remoteIds["tag_link"].orEmpty() }.forEach { enqueue(EntityType.TAG_LINK, it.id) }
            // A Private Space is never sent as a create (the cloud refuses it): it exists only because the cloud made it.
            db.spaces().configs().filter { it.serverVersion == null && it.id !in remoteIds["space_config"].orEmpty() && !SpaceTemplates.isPrivate(it) }
                .forEach { enqueue(EntityType.SPACE_CONFIG, it.id) }
            db.spaces().items().filter { it.serverVersion == null && it.id !in remoteIds["space_item"].orEmpty() }.forEach { enqueue(EntityType.SPACE_ITEM, it.id) }
            session.setCursor(cursor)
        }
    }

    /** The cloud has one default list per person. A local default list that never synced gives its tasks to it. */
    private suspend fun adoptRemoteDefaultList() {
        val lists = db.taskLists().active()
        val remoteDefault = lists.firstOrNull { it.isDefault && it.serverVersion != null } ?: return
        lists.filter { it.isDefault && it.serverVersion == null && it.id != remoteDefault.id }.forEach { local ->
            db.tasks().inList(local.id).forEach { task ->
                db.tasks().put(task.copy(listId = remoteDefault.id, modifiedUtc = time.now()))
                if (task.serverVersion != null) enqueue(EntityType.TASK, task.id)
            }
            db.taskLists().put(local.copy(isDefault = false, deletedUtc = time.now(), modifiedUtc = time.now()))
            sync.find(EntityType.TASK_LIST.wire, local.id)?.let { sync.complete(it.entityType, it.entityId, it.mutationId) }
        }
    }

    // ------------------------------------------------------------------------------------------- outbox

    /** Called by [OutboxRecorder] for every local change once sync is set up (also while paused). */
    suspend fun enqueue(type: EntityType, id: String) {
        val existing = sync.find(type.wire, id)
        val mutationId = if (existing != null && !existing.attempted) existing.mutationId else Ids.newId()
        sync.upsert(OutboxEntity(seq = existing?.seq ?: 0, entityType = type.wire, entityId = id, mutationId = mutationId, attempted = false,
            createdUtc = existing?.createdUtc ?: time.now().toEpochMilli(), editsJson = if (type == EntityType.TASK) stampTask(id, existing) else existing?.editsJson))
    }

    /**
     * Records when this task change was made (BL-098): the fields it changed take the current time, corrected by the
     * server offset; fields of earlier edits in the same entry keep their times. Retries never call this.
     */
    private suspend fun stampTask(id: String, existing: OutboxEntity?): String? {
        val task = db.tasks().get(id) ?: return existing?.editsJson
        val now = time.now().toEpochMilli() + clockOffsetMillis
        val previous = EditStamps.decode(existing?.editsJson)
        val base = task.remoteJson?.let { runCatching { WireMapper.json.parseToJsonElement(it).jsonObject }.getOrNull() }
        // A first entry for a task that never synced was made when it was last modified (offline work queued later).
        val at = if (previous == null && base == null) minOf(now, task.modifiedUtc.toEpochMilli() + clockOffsetMillis) else now
        return EditStamps.next(previous, base, WireMapper.task(task), at).encode()
    }

    // ------------------------------------------------------------------------------------------- sync now

    suspend fun syncNow(): SyncStatus = lock.withLock {
        val s = session.state.value
        when {
            !api.configured -> set(SyncState.LOCAL_ONLY)
            !s.signedIn -> set(SyncState.SIGN_IN_REQUIRED)
            otherAccount() -> set(SyncState.ERROR_PERMANENT, OTHER_ACCOUNT)
            s.tenantId == null -> set(SyncState.READY_OFF)
            // A sync stopped for good (access to the space ended) keeps saying why; a later run does not hide it.
            !s.syncEnabled -> if (_status.value.state != SyncState.ERROR_PERMANENT) set(SyncState.PAUSED)
            else -> try {
                set(SyncState.SYNCING)
                pullAgain = false
                autoSent.clear()
                runTenant = s.tenantId
                releaseHeld(s.tenantId)
                runEntitlements = null; runEntitlementsAsked = false
                push(s.tenantId)
                pull(s.tenantId)
                // After the space's data is here: claim Private Spaces (BL-094); a Space provisioned here arrives now.
                if (claimPrivateSpaces(s.tenantId)) pull(s.tenantId)
                pullAgain = false
                mergeDuplicateTags()
                // Note pictures are not downloaded: no Notes here (Todo-first desktop spec §8). Pictures of notes
                // written on this phone before still upload with their note.
                refreshTaskFileLimits(s.tenantId)
                // Conflict copies are created while pushing: send them in this same run, not at the next sync.
                if (sync.outbox().any { !it.attempted }) push(s.tenantId)
                if (pullAgain) { pullAgain = false; pull(s.tenantId) } // a sync_hint arrived after this run's pull
                val issues = sync.outbox().size
                val held = sync.held().size
                set(SyncState.SYNCED, when {
                    issues > 0 -> "$issues changes still waiting"
                    held == 1 -> "1 change is kept on this device until there is room in the cloud (see Sync issues)."
                    held > 1 -> "$held changes are kept on this device until there is room in the cloud (see Sync issues)."
                    else -> null
                }, synced = true)
            } catch (e: ApiException) {
                fail(e)
            }
        }
        _status.value
    }

    // ------------------------------------------------------------------------------------------- Private Spaces (BL-094)

    /** Account and space pairs the claim already ran for in this process (it is idempotent; once per launch is enough). */
    private val claimed = mutableSetOf<String>()

    /**
     * POST /v1/private-spaces/claim in the synced space (backend ADR 0011, runbook private-spaces §2), once per launch
     * and account: claims what an operator assigned to the signed-in account's verified address and provisions it in
     * the personal space; with nothing pending it changes nothing. It never fails the sync and shows no error:
     * 409 PERSONAL_SPACE_REQUIRED (something is pending, but this is not the personal space) leaves one sync issue;
     * 403 ENTITLEMENT_REQUIRED (no sync plan), 403 FORBIDDEN (demo) and other refusals are quiet; network and server
     * errors try again at the next sync. True when a Private Space of this space is not on this device yet (pull again).
     */
    private suspend fun claimPrivateSpaces(tenantId: String): Boolean {
        val key = (session.userId() ?: "") + "|" + tenantId
        if (key in claimed) return false
        val answer = try {
            api.call("POST", "/v1/private-spaces/claim", tenant = tenantId)
        } catch (e: ApiException) {
            when {
                e.isNetwork || e.status >= 500 || e.status == 429 || e.status == 408 || e.status == 401 -> Unit
                e.code == "PERSONAL_SPACE_REQUIRED" -> { claimed += key; noteClaimNeedsPersonalSpace() }
                else -> claimed += key
            }
            return false
        }
        claimed += key
        return (answer["private_spaces"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.any { p ->
            p["tenant_id"]?.jsonPrimitive?.contentOrNull == tenantId &&
                p["space_config_id"]?.jsonPrimitive?.contentOrNull?.let { db.spaces().config(it) == null } == true
        }
    }

    private suspend fun noteClaimNeedsPersonalSpace() {
        if (sync.observeIssues().first().any { it.entityType == PRIVATE_SPACE_ISSUE }) return
        sync.addIssue(SyncIssueEntity(entityType = PRIVATE_SPACE_ISSUE, entityId = "claim", title = "Private Space",
            message = "A Private Space is waiting for you. It arrives when this phone syncs your personal space.", createdUtc = time.now().toEpochMilli()))
    }

    private fun fail(e: ApiException): SyncStatus {
        when {
            e.isNetwork -> set(SyncState.OFFLINE, "Offline. Changes are saved on this device and will sync later.")
            e.code == "ENTITLEMENT_REQUIRED" -> {
                val readOnly = e.body?.get("entitlement_state")?.jsonPrimitive?.contentOrNull == "read_only"
                set(if (readOnly) SyncState.READ_ONLY_PLAN else SyncState.PLAN_REQUIRED, if (readOnly) READ_ONLY_MESSAGE else PLAN_MESSAGE)
            }
            e.code == "UNAUTHENTICATED" || e.status == 401 -> set(SyncState.AUTH_REQUIRED, "Sign in again to resume Cloud Sync. Nothing was deleted.")
            e.code == "TENANT_NOT_FOUND" -> {
                session.setSync(session.state.value.tenantId, false)
                session.setSyncOff(true) // not turned on again by itself: the person decides (Settings → Account & Cloud)
                set(SyncState.ERROR_PERMANENT, "You no longer have access to this space. Sync stopped; your local data is kept.")
            }
            e.status >= 500 || e.status == 429 || e.status == 408 -> set(SyncState.ERROR_RETRYABLE, "The cloud is busy. Todelora will retry.")
            else -> set(SyncState.ERROR_PERMANENT, e.message)
        }
        return _status.value
    }

    /**
     * Parents first; tags after everything they can label, links after tags; Space configurations after their tags and
     * Space items after their configurations and tasks (the cloud's bootstrap order, backend ADR 0010). Every other
     * resource type (settings, and kinds a later version adds) is ignored here while the cursor moves on.
     */
    private val typeOrder = listOf(EntityType.LIST_GROUP.wire, EntityType.TASK_LIST.wire, EntityType.TASK.wire, EntityType.NOTE_FOLDER.wire, EntityType.NOTE.wire, EntityType.EVENT.wire,
        EntityType.TAG.wire, EntityType.TAG_LINK.wire, EntityType.SPACE_CONFIG.wire, EntityType.SPACE_ITEM.wire)

    private fun isTag(type: String) = type == EntityType.TAG.wire || type == EntityType.TAG_LINK.wire

    /** mutation id -> completion record sent with it (append_completion), marked sent when the mutation is applied. */
    private val sentCompletions = mutableMapOf<String, String>()

    private suspend fun push(tenantId: String) {
        val pending = sync.outbox().sortedWith(compareBy({ typeOrder.indexOf(it.entityType) }, { it.seq }))
        val batch = mutableListOf<Pair<OutboxEntity, JsonObject>>()
        var batchBytes = 0
        for (row in pending) {
            val mutation = mutationFor(row)
            if (mutation == null) { sync.complete(row.entityType, row.entityId, row.mutationId); continue }
            if (row.entityType == EntityType.NOTE.wire && !uploadAssets(tenantId, row, mutation)) { sync.complete(row.entityType, row.entityId, row.mutationId); continue }
            if (row.entityType == EntityType.TASK.wire) uploadTaskFiles(tenantId, row, mutation)
            val size = mutation.toString().toByteArray().size
            // Requests stay below the server's 8 MiB limit: rich notes can be large.
            if (batch.isNotEmpty() && (batch.size >= 100 || batchBytes + size > MAX_PUSH_BYTES)) { send(tenantId, batch); batch.clear(); batchBytes = 0 }
            batch += row to mutation
            batchBytes += size
        }
        if (batch.isNotEmpty()) send(tenantId, batch)
    }

    private suspend fun send(tenantId: String, mutations: List<Pair<OutboxEntity, JsonObject>>) {
        sync.markAttempted(mutations.map { it.first.seq })
        val response = api.call("POST", "/v1/sync/push", buildJsonObject { put("mutations", buildJsonArray { mutations.forEach { add(it.second) } }) }, tenantId)
        val results = (response["results"] as? JsonArray).orEmpty().map { it.jsonObject }
        results.forEachIndexed { i, result -> handleResult(mutations[i].first, result) }
        mutations.forEach { autoSent.remove(it.first.mutationId) }
        // A merged conflict: pull now and sync more often for a while (bounded; never a retry loop).
        SyncHint.parse(response["sync_hint"] as? JsonObject)?.let { hint ->
            if (hint.pullNow) pullAgain = true
            onSyncHint?.invoke(hint)
        }
    }

    /**
     * Pictures go up before the note that uses them; content-addressed, so a picture already in the cloud is not resent.
     * False when the cloud has no room for a picture (507 STORAGE_QUOTA_EXCEEDED): the note and the picture stay on this
     * device, the note is not sent, and it is held until there is room ([releaseHeld]) instead of retried at every sync.
     */
    private suspend fun uploadAssets(tenantId: String, row: OutboxEntity, mutation: JsonObject): Boolean {
        val store = assets ?: return true
        val note = (mutation["resource"] ?: mutation["changes"]) as? JsonObject ?: return true
        for (sha in (note["assets"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }) {
            val (asset, bytes) = store.read(sha) ?: continue
            if (asset.uploaded) continue
            try {
                api.putBytes("/v1/note-assets/$sha", bytes, asset.mimeType, tenantId)
            } catch (e: ApiException) {
                if (!isNoRoom(e)) throw e
                refusedByLimit(row.entityType, row.entityId, STORAGE_QUOTA_EXCEEDED, e.body?.get("limit")?.jsonPrimitive?.contentOrNull,
                    e.message, about = "A picture in this note was not uploaded")
                return false
            }
            db.noteAssets().markUploaded(sha)
        }
        return true
    }

    private fun isNoRoom(e: ApiException) = e.code == STORAGE_QUOTA_EXCEEDED || e.status == 507

    /**
     * Files attached to a task go up before the task that lists them, so another device that sees the attachment can
     * fetch it. Content-addressed: a file already in the cloud is not resent, and an interrupted upload is sent again
     * whole. A file the server refuses for good (too large, no room) is marked failed and the task still syncs; the
     * user sees why on the task. Bytes are never put into the task JSON.
     */
    private suspend fun uploadTaskFiles(tenantId: String, row: OutboxEntity, mutation: JsonObject) {
        val store = taskFiles ?: return
        val task = (mutation["resource"] ?: mutation["changes"]) as? JsonObject ?: return
        val attachments = (task["attachments"] as? JsonArray) ?: return
        for (a in com.alondra1.app.domain.TaskAttachments.parse(attachments.toString())) {
            val sha = a.sha256 ?: continue
            val file = db.taskFiles().get(sha) ?: continue
            if (file.uploaded || !store.hasFile(sha)) continue
            try {
                val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { store.fileOf(sha).readBytes() }
                api.putBytes("/v1/task-files/$sha", bytes, "application/octet-stream", tenantId)
                db.taskFiles().markUploaded(sha)
            } catch (e: ApiException) {
                // No room in the cloud (507 STORAGE_QUOTA_EXCEEDED): the file stays here and is not retried at every sync;
                // the task is held and sent again with the file when there is room ([releaseHeld]).
                if (isNoRoom(e)) {
                    db.taskFiles().markFailed(sha, e.message ?: "There is no room in the cloud for this file.")
                    refusedByLimit(HELD_TASK_FILE, row.entityId, STORAGE_QUOTA_EXCEEDED, e.body?.get("limit")?.jsonPrimitive?.contentOrNull,
                        e.message, about = "A file on this task was not uploaded")
                    continue
                }
                // 408 UPLOAD_INCOMPLETE: the transfer broke off; retried like 429/503, never a permanent failure.
                if (e.isNetwork || e.status == 401 || e.status == 403 || e.status >= 500 || e.status == 429 || e.status == 408) throw e
                db.taskFiles().markFailed(sha, e.message ?: "The file could not be uploaded.")
            }
        }
    }

    /**
     * Retry for a file whose upload was refused (Dev-only spec U9): forget the error, queue the task that lists it again
     * (the upload runs before that task is pushed) and sync now. Returns the resulting status.
     */
    suspend fun retryTaskFile(taskId: String, sha: String): SyncStatus {
        db.taskFiles().clearError(sha)
        db.withTransaction { enqueue(EntityType.TASK, taskId) }
        return syncNow()
    }

    /**
     * What the signed-in space's plan allows for attachments, also without Cloud Sync (a Free space cannot sync, and
     * its tasks must not offer files the server would refuse). Called when the account or the space changes.
     */
    suspend fun refreshAttachmentAccess() {
        val s = session.state.value
        val tenant = s.tenantId
        if (!api.configured || !s.signedIn || tenant == null) {
            com.alondra1.app.data.repository.TaskFiles.access.value = com.alondra1.app.domain.AttachmentAccess.LOCAL
            return
        }
        com.alondra1.app.data.repository.TaskFiles.access.value = com.alondra1.app.domain.AttachmentAccess.AVAILABLE // until the server answers
        refreshTaskFileLimits(tenant)
    }

    /** The server's attachment limits, so the app refuses a file before the user waits for a transfer. */
    private suspend fun refreshTaskFileLimits(tenantId: String) {
        val limits = runCatching { api.call("GET", "/v1/task-files/limits", null, tenantId) }.getOrNull() ?: return
        com.alondra1.app.domain.AttachmentAccess.parse(limits["attachments"]?.jsonPrimitive?.contentOrNull)?.let { com.alondra1.app.data.repository.TaskFiles.access.value = it }
        limits["max_file_bytes"]?.jsonPrimitive?.longOrNull?.takeIf { it > 0 }?.let { com.alondra1.app.data.repository.TaskFiles.limitBytes = it }
        limits["max_per_task"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }?.let { com.alondra1.app.data.repository.TaskFiles.limitPerTask = it }
    }

    /**
     * Downloads an attachment added on another device, on demand (opening it). True when the bytes are now here;
     * false when the cloud does not have them (not uploaded yet, or Cloud Sync is off for this space).
     */
    suspend fun downloadTaskFile(sha: String, mediaType: String?): Boolean {
        val store = taskFiles ?: return false
        val s = session.state.value
        val tenant = s.tenantId?.takeIf { s.signedIn && s.syncEnabled && api.configured } ?: return false
        val bytes = api.getBytes("/v1/task-files/$sha", tenant) ?: return false
        return store.addDownloaded(sha, bytes, mediaType)
    }

    /** Builds create/patch/delete for the item's current local state; null when there is nothing to send. */
    private suspend fun mutationFor(row: OutboxEntity): JsonObject? {
        val (local, remoteJson, version, deleted) = when (row.entityType) {
            EntityType.LIST_GROUP.wire -> db.listGroups().get(row.entityId)?.let { Quad(WireMapper.group(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.TASK.wire -> db.tasks().get(row.entityId)?.let { Quad(WireMapper.task(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.TASK_LIST.wire -> db.taskLists().get(row.entityId)?.let { Quad(WireMapper.list(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.NOTE.wire -> db.notes().get(row.entityId)?.let { Quad(WireMapper.note(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.NOTE_FOLDER.wire -> db.noteFolders().get(row.entityId)?.let { Quad(WireMapper.folder(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.EVENT.wire -> db.events().get(row.entityId)?.let { Quad(WireMapper.event(it), null, it.serverVersion, it.deletedUtc != null) }
            EntityType.TAG.wire -> db.tags().get(row.entityId)?.let { Quad(WireMapper.tag(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.TAG_LINK.wire -> db.tags().link(row.entityId)?.let { Quad(WireMapper.tagLink(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.SPACE_CONFIG.wire -> db.spaces().config(row.entityId)?.let { Quad(WireMapper.spaceConfig(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            EntityType.SPACE_ITEM.wire -> db.spaces().item(row.entityId)?.let { Quad(WireMapper.spaceItem(it), it.remoteJson, it.serverVersion, it.deletedUtc != null) }
            else -> null
        } ?: return null
        val auto = autoResolve && row.entityType == EntityType.TASK.wire
        val base = remoteJson?.let { runCatching { WireMapper.json.parseToJsonElement(it).jsonObject }.getOrNull() }
        val changes = if (auto) AutoMutation.changes(base, local) else null
        return buildJsonObject {
            put("mutation_id", row.mutationId)
            put("resource_type", row.entityType)
            put("resource_id", row.entityId)
            if (auto) {
                // Automatic resolution (BL-098): the original edit times go with the change, unchanged on retries.
                val times = AutoMutation.times(EditStamps.decode(row.editsJson), if (version == null) null else base, local,
                    changes ?: JsonObject(emptyMap()), row.createdUtc)
                put("conflict_policy", "auto")
                put("edited_at", times.editedAt.toString())
                if (times.fieldEditedAt.isNotEmpty() && version != null && !deleted)
                    put("field_edited_at", buildJsonObject { times.fieldEditedAt.forEach { (k, v) -> put(k, v.toString()) } })
                autoSent += row.mutationId
            }
            when {
                version == null && deleted -> return null // created and deleted before it ever synced
                // Never a create for a Private Space (kind private, BL-094): only POST /v1/private-spaces/claim makes one.
                version == null && row.entityType == EntityType.SPACE_CONFIG.wire && db.spaces().config(row.entityId)?.let(SpaceTemplates::isPrivate) == true -> return null
                version == null -> { put("action", "create"); put("resource", local) }
                deleted -> { put("action", "delete"); put("base_version", version) }
                else -> {
                    put("action", "patch"); put("base_version", version); put("changes", changes ?: diff(remoteJson, local))
                    // One completion record per task change, appended by the server in the same transaction, so a
                    // completed occurrence is recorded exactly once (the receipt makes retries safe).
                    if (row.entityType == EntityType.TASK.wire) db.completions().oldestUnsent(row.entityId)?.let { c ->
                        put("append_completion", WireMapper.completion(c))
                        sentCompletions[row.mutationId] = c.id
                    }
                }
            }
        }
    }

    /** Merge patch from the last server copy to the local object: removed fields become null. */
    private fun diff(remoteJson: String?, local: JsonObject): JsonObject {
        val old = remoteJson?.let { runCatching { WireMapper.json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return local
        val out = local.toMutableMap<String, JsonElement>()
        old.keys.filter { it !in local }.forEach { out[it] = JsonNull }
        return JsonObject(out)
    }

    private suspend fun handleResult(row: OutboxEntity, result: JsonObject) {
        val status = result["status"]?.jsonPrimitive?.contentOrNull
        if (status == "applied" && row.mutationId in autoSent) return applyAuto(row, result)
        when (status) {
            "applied" -> db.withTransaction {
                (result["record"] as? JsonObject)?.let { applyRecord(row.entityType, it, force = true) }
                    ?: markDeletedSynced(row.entityType, row.entityId)
                sync.complete(row.entityType, row.entityId, row.mutationId)
                sync.release(row.entityType, row.entityId)
                sentCompletions.remove(row.mutationId)?.let { db.completions().markSent(it) }
                // More completions waiting (offline completions, or the task was created and completed before its first
                // sync): send the next one with another change.
                if (row.entityType == EntityType.TASK.wire && db.completions().unsentCount(row.entityId) > 0 &&
                    db.tasks().get(row.entityId)?.deletedUtc == null) enqueue(EntityType.TASK, row.entityId)
            }
            "conflict" -> db.withTransaction {
                val code = result["code"]?.jsonPrimitive?.contentOrNull
                if (row.entityType == EntityType.SPACE_CONFIG.wire && spaceConflict(row, code, result["current"] as? JsonObject,
                        result["current_deleted"]?.jsonPrimitive?.booleanOrNull == true)) {
                    sync.complete(row.entityType, row.entityId, row.mutationId)
                    return@withTransaction
                }
                keepBoth(row, result["current"] as? JsonObject, result["current_deleted"]?.jsonPrimitive?.booleanOrNull == true)
                sync.complete(row.entityType, row.entityId, row.mutationId)
            }
            else -> {
                // A tag that a Space (made on another device) still uses: the cloud kept it, so it comes back here.
                if (row.entityType == EntityType.TAG.wire && result["code"]?.jsonPrimitive?.contentOrNull == "TAG_IN_USE") {
                    db.withTransaction {
                        restoreTag(row.entityId)
                        sync.addIssue(SyncIssueEntity(entityType = row.entityType, entityId = row.entityId, title = titleOf(row.entityType, row.entityId),
                            message = "Not deleted: a Space uses this tag. Delete or change the Space first, or rename the tag.", createdUtc = time.now().toEpochMilli()))
                        sync.complete(row.entityType, row.entityId, row.mutationId)
                    }
                    return
                }
                // A Space whose tag the cloud refused as a duplicate name: after the pull the tag merges into the cloud's
                // tag, the Space is pointed at it and sent again. Nothing for the user to do.
                if (row.entityType == EntityType.SPACE_CONFIG.wire && result["code"]?.jsonPrimitive?.contentOrNull == "INVALID_REFERENCE" &&
                    db.spaces().config(row.entityId)?.let { db.tags().get(it.tagId)?.serverVersion == null } == true) {
                    sync.complete(row.entityType, row.entityId, row.mutationId); return
                }
                // Tags: a second tag with a name the cloud already has (merged into the cloud's tag after the pull), or a
                // link to a tag or item that is gone. Nothing for the user to do, so no sync issue.
                if (isTag(row.entityType)) { sync.complete(row.entityType, row.entityId, row.mutationId); return }
                val code = result["code"]?.jsonPrimitive?.contentOrNull
                if (code == LIMIT_REACHED || code == STORAGE_QUOTA_EXCEEDED) {
                    sync.complete(row.entityType, row.entityId, row.mutationId)
                    refusedByLimit(row.entityType, row.entityId, code, result["limit"]?.jsonPrimitive?.contentOrNull,
                        result["message"]?.jsonPrimitive?.contentOrNull)
                    return
                }
                val message = result["message"]?.jsonPrimitive?.contentOrNull ?: "The cloud did not accept this change."
                sync.addIssue(SyncIssueEntity(entityType = row.entityType, entityId = row.entityId, title = titleOf(row.entityType, row.entityId),
                    message = "Not synced: $message It is still on this device.", createdUtc = time.now().toEpochMilli()))
                sync.complete(row.entityType, row.entityId, row.mutationId)
            }
        }
    }

    /**
     * An auto task mutation is always applied (BL-098): the server's canonical task replaces the local one, the entry
     * leaves the outbox, and nothing is copied or shown. `resolution: deleted` (current_deleted) deletes it here. A newer
     * local edit made while the push was under way stays: the task only adopts the new version and server copy, and
     * that edit goes up next with its own times.
     */
    private suspend fun applyAuto(row: OutboxEntity, result: JsonObject): Unit = db.withTransaction {
        val record = result["record"] as? JsonObject
        val deleted = result["current_deleted"]?.jsonPrimitive?.booleanOrNull == true || result["resolution"]?.jsonPrimitive?.contentOrNull == "deleted"
        val newer = sync.find(row.entityType, row.entityId)?.let { it.mutationId != row.mutationId } == true
        when {
            deleted && record == null -> tombstone(row.entityType, row.entityId)
            record != null && newer && !deleted -> adoptVersion(row.entityType, row.entityId, record)
            record != null -> applyRecord(row.entityType, record, force = true)
        }
        sync.complete(row.entityType, row.entityId, row.mutationId)
        sync.release(row.entityType, row.entityId)
        sentCompletions.remove(row.mutationId)?.let { db.completions().markSent(it) }
        if (deleted) {
            // Nothing more can be sent for a deleted task; a newer local entry would only be dropped by the server.
            sync.find(row.entityType, row.entityId)?.let { sync.complete(it.entityType, it.entityId, it.mutationId) }
        } else if (db.completions().unsentCount(row.entityId) > 0 && db.tasks().get(row.entityId)?.deletedUtc == null) {
            enqueue(EntityType.TASK, row.entityId)
        }
        Unit
    }

    // ------------------------------------------------------------------------------------------- limits (PLAN-LIM-01)

    /**
     * The cloud refused a change because a limit was reached: a plan limit of hosted data (Free: 10,000 tasks, 50 MB;
     * `limit` hosted_tasks or hosted_bytes) or a technical cap. The item stays on this device, the server's message is
     * shown under Sync issues (once), and the item is held with the current usage instead of being sent again at every
     * sync. REST errors name a plan limit in `error.limit`; a push result may not, so a new task refused while the plan's
     * task limit is reached, and any hosted-storage refusal of a record, counts as the plan limit too.
     */
    private suspend fun refusedByLimit(type: String, id: String, code: String, limit: String?, serverMessage: String?, about: String? = null) {
        val e = entitlementsOfRun()
        val plan = when {
            limit == "hosted_tasks" || limit == "hosted_bytes" -> true
            limit != null -> false
            // A record: only the plan limits its bytes. An upload without `limit` hit the per-space picture or file quota.
            code == STORAGE_QUOTA_EXCEEDED -> about == null
            else -> type == EntityType.TASK.wire && e?.limitTasks != null && (e.usedTasks ?: 0) >= e.limitTasks
        }
        val reason = serverMessage?.trim()?.ifBlank { null }?.let { if (it.endsWith(".")) it else "$it." } ?: when {
            code == LIMIT_REACHED && plan -> "Your plan keeps up to ${e?.limitTasks?.let { java.text.NumberFormat.getIntegerInstance().format(it) } ?: "a limited number of"} tasks in the cloud."
            code == LIMIT_REACHED -> "The cloud has reached its limit for this kind of item."
            else -> "There is no room left in the cloud."
        }
        val tail = if (plan) " It stays on this device and syncs when there is room: deleting tasks, notes or pictures you no longer need frees room."
            else " It is still on this device."
        val message = (about?.let { "$it: " } ?: "Not synced: ") + reason + tail
        db.withTransaction {
            sync.hold(com.alondra1.app.data.local.HeldEntity(type, id, code, e?.limitTasks, e?.limitBytes, e?.usedTasks, e?.usedBytes, time.now().toEpochMilli()))
            val issueType = if (type == HELD_TASK_FILE) EntityType.TASK.wire else type
            if (sync.sameIssues(issueType, id, message) == 0) sync.addIssue(SyncIssueEntity(entityType = issueType, entityId = id,
                title = titleOf(issueType, id), message = message, createdUtc = time.now().toEpochMilli()))
        }
    }

    /** The space's entitlements (limits and usage), asked once per run and only when needed; null when unavailable. */
    private suspend fun entitlementsOfRun(): com.alondra1.app.auth.Entitlements? {
        if (!runEntitlementsAsked) {
            runEntitlementsAsked = true
            runEntitlements = runTenant?.let { fetchEntitlements(it) }
        }
        return runEntitlements
    }

    private suspend fun fetchEntitlements(tenantId: String) = try {
        com.alondra1.app.auth.Entitlements.from(api.call("GET", "/v1/me/entitlements", tenant = tenantId))
    } catch (e: ApiException) {
        null
    }

    /**
     * Held changes go back to the outbox when the cloud may have room for them: the plan's limits changed (another plan,
     * or none), or usage went down since they were refused (something was deleted). Otherwise they stay held, so a
     * space at its limit is asked once per sync for its entitlements and nothing is sent again. One that is still
     * refused is held again with the new usage.
     */
    private suspend fun releaseHeld(tenantId: String) {
        val held = sync.held()
        if (held.isEmpty()) return
        val e = fetchEntitlements(tenantId) ?: return
        db.withTransaction {
            held.filter { roomFor(it, e) }.forEach { h ->
                sync.release(h.entityType, h.entityId)
                if (h.entityType == HELD_TASK_FILE) {
                    db.tasks().get(h.entityId)?.let { task ->
                        com.alondra1.app.domain.TaskAttachments.parse(task.attachmentsJson).mapNotNull { it.sha256 }.forEach { db.taskFiles().clearError(it) }
                        enqueue(EntityType.TASK, task.id)
                    }
                } else {
                    EntityType.entries.firstOrNull { it.wire == h.entityType }?.let { enqueue(it, h.entityId) }
                }
            }
        }
    }

    private fun roomFor(h: com.alondra1.app.data.local.HeldEntity, e: com.alondra1.app.auth.Entitlements): Boolean = when {
        e.limitTasks != h.limitTasks || e.limitBytes != h.limitBytes -> true
        h.usedTasks == null || h.usedBytes == null -> e.usedTasks != null || e.usedBytes != null // unknown then, known now: try once
        else -> (e.usedTasks ?: Long.MAX_VALUE) < h.usedTasks || (e.usedBytes ?: Long.MAX_VALUE) < h.usedBytes
    }

    private suspend fun titleOf(type: String, id: String): String = when (type) {
        EntityType.LIST_GROUP.wire -> db.listGroups().get(id)?.name
        EntityType.TASK.wire -> db.tasks().get(id)?.title
        EntityType.TASK_LIST.wire -> db.taskLists().get(id)?.name
        EntityType.NOTE.wire -> db.notes().get(id)?.let { com.alondra1.app.domain.NoteRules.displayTitle(it) }
        EntityType.NOTE_FOLDER.wire -> db.noteFolders().get(id)?.name
        EntityType.EVENT.wire -> db.events().get(id)?.title
        EntityType.TAG.wire -> db.tags().get(id)?.name
        EntityType.SPACE_CONFIG.wire -> db.spaces().config(id)?.let { it.name ?: com.alondra1.app.domain.SpaceTemplates.englishName(it.template) }
        EntityType.SPACE_ITEM.wire -> db.spaces().item(id)?.title?.ifBlank { null } ?: "Space entry"
        else -> null
    } ?: "Item"

    /** A delete was applied: the local tombstone stays, so the item cannot come back from an older copy. */
    @Suppress("UNUSED_PARAMETER")
    private fun markDeletedSynced(type: String, id: String) = Unit

    /**
     * Both sides changed. The server copy takes the original id (so every device converges); the local version is saved
     * as a new item marked "(conflict copy)" and queued, so no edit is lost. The user sees it under Sync issues.
     */
    private suspend fun keepBoth(row: OutboxEntity, current: JsonObject?, currentDeleted: Boolean) {
        val now = time.now()
        val copyId = Ids.newId()
        var noteCopy: String? = null
        var report = true
        var mergedFiles: JsonArray? = null
        val title = titleOf(row.entityType, row.entityId)
        when (row.entityType) {
            // Attachments merge three-way on the original task (Dev-only spec BE-03): a file removed here is not brought
            // back, files added on either side are kept, and the copy carries no attachments, so nothing is duplicated.
            // When only attachments differ, the merge is all there is: no copy and no sync issue.
            EntityType.TASK.wire -> db.tasks().get(row.entityId)?.takeIf { it.deletedUtc == null }?.let { mine ->
                val base = mine.remoteJson?.let { runCatching { WireMapper.json.parseToJsonElement(it).jsonObject }.getOrNull() }
                val local = WireMapper.task(mine)
                val remoteExists = current != null && !currentDeleted
                val remoteFiles = (current?.get(row.entityType) as? JsonObject)?.get("attachments") as? JsonArray
                if (remoteExists) {
                    mergedFiles = com.alondra1.app.domain.AttachmentMerge.merge(base?.get("attachments") as? JsonArray, local["attachments"] as? JsonArray, remoteFiles)
                        .takeUnless { com.alondra1.app.domain.AttachmentMerge.sameIds(it, remoteFiles) }
                }
                report = !remoteExists || base == null || otherThanAttachments(base, local)
                if (report) {
                    // The original is gone on the server: the copy is where this device's files stay listed.
                    db.tasks().put(mine.copy(id = copyId, title = (mine.title + " (conflict copy)").take(500), serverVersion = null, remoteJson = null,
                        attachmentsJson = if (remoteExists) "[]" else mine.attachmentsJson, createdUtc = now, modifiedUtc = now))
                    enqueue(EntityType.TASK, copyId)
                }
            }
            EntityType.NOTE.wire -> db.notes().get(row.entityId)?.takeIf { it.deletedUtc == null }?.let {
                db.notes().put(it.copy(id = copyId, title = (com.alondra1.app.domain.NoteRules.displayTitle(it) + com.alondra1.app.domain.NoteMerge.CONFLICT_SUFFIX).take(500), serverVersion = null, remoteJson = null, createdUtc = now, modifiedUtc = now))
                enqueue(EntityType.NOTE, copyId)
                noteCopy = copyId
            }
            EntityType.EVENT.wire -> db.events().get(row.entityId)?.takeIf { it.deletedUtc == null }?.let {
                db.events().put(it.copy(id = copyId, title = (it.title + " (conflict copy)").take(500), serverVersion = null, createdUtc = now, modifiedUtc = now))
                enqueue(EntityType.EVENT, copyId)
            }
            EntityType.TASK_LIST.wire, EntityType.NOTE_FOLDER.wire -> Unit // containers: the server version wins below; contents keep their ids
            EntityType.TAG.wire, EntityType.TAG_LINK.wire, EntityType.SPACE_CONFIG.wire -> report = false // the cloud's state is shown, without an issue
            // A Space entry (a goal, a reflection) edited on two devices: the other version is shown, this one is kept as a copy.
            EntityType.SPACE_ITEM.wire -> db.spaces().item(row.entityId)?.takeIf { it.deletedUtc == null }?.let {
                db.spaces().putItem(it.copy(id = copyId, title = if (it.title.isBlank()) it.title else (it.title + " (conflict copy)").take(200),
                    serverVersion = null, remoteJson = null, createdUtc = now, modifiedUtc = now))
                enqueue(EntityType.SPACE_ITEM, copyId)
            }
        }
        if (current != null && !currentDeleted) applyRecord(row.entityType, current, force = true)
        if (currentDeleted) tombstone(row.entityType, row.entityId)
        mergedFiles?.let { files ->
            db.tasks().get(row.entityId)?.let { db.tasks().put(it.copy(attachmentsJson = files.toString(), modifiedUtc = now)) }
            enqueue(EntityType.TASK, row.entityId)
        }
        if (report) sync.addIssue(SyncIssueEntity(entityType = row.entityType, entityId = row.entityId, title = title,
            message = if (currentDeleted) "It was deleted on another device while you edited it here. Your version was kept as a conflict copy."
            else "It was changed on another device too. The other version is shown; yours was kept as a conflict copy.",
            createdUtc = now.toEpochMilli(), copyId = noteCopy))
    }

    /** True when the two task objects differ in more than attachments (and the modified time, which every edit changes). */
    private fun otherThanAttachments(a: JsonObject, b: JsonObject): Boolean =
        (a.keys + b.keys).filter { it != "attachments" && it != "modifiedUtc" }.any { !sameValue(a[it], b[it]) }

    /** Equal as task data: 1 and 1.0 are the same number; absent, null and an empty list are the same "nothing". */
    private fun sameValue(x: JsonElement?, y: JsonElement?): Boolean {
        fun empty(e: JsonElement?) = e == null || e is JsonNull || (e is JsonArray && e.isEmpty())
        if (empty(x) && empty(y)) return true
        if (x is JsonPrimitive && y is JsonPrimitive && !x.isString && !y.isString) {
            val a = x.content.toDoubleOrNull(); val b = y.content.toDoubleOrNull()
            if (a != null && b != null) return a == b
        }
        return x == y
    }

    // ------------------------------------------------------------------------------------------- pull

    private suspend fun pull(tenantId: String) {
        var cursor = session.cursor() ?: return bootstrap(tenantId)
        while (true) {
            val page = try {
                api.call("GET", "/v1/sync/changes?limit=500&cursor=$cursor", tenant = tenantId)
            } catch (e: ApiException) {
                if (e.code == "CURSOR_EXPIRED" || e.code == "INVALID_CURSOR") {
                    // Too old: download everything again and merge; unsent local changes stay queued.
                    bootstrap(tenantId); return
                }
                throw e
            }
            val changes = (page["changes"] as? JsonArray).orEmpty().map { it.jsonObject }
            val next = page["cursor"]!!.jsonPrimitive.content
            db.withTransaction {
                changes.forEach { change ->
                    when (change["action"]?.jsonPrimitive?.contentOrNull) {
                        "upsert" -> applyUpsert(change, merging = false)
                        "delete" -> applyDelete(change)
                    }
                }
                session.setCursor(next) // the cursor moves with the applied changes, in one transaction
            }
            cursor = next
            if (page["has_more"]?.jsonPrimitive?.booleanOrNull != true) break
        }
    }

    private suspend fun dirty(type: String, id: String) = sync.find(type, id) != null

    private suspend fun applyUpsert(item: JsonObject, merging: Boolean) {
        val type = item["resource_type"]?.jsonPrimitive?.contentOrNull ?: return
        if (type == "completion") { // completion history from another device (or this one): append-only, ids are global
            (item["record"] as? JsonObject)?.let(WireMapper::completionFrom)?.let { db.completions().insert(it) }
            return
        }
        if (type !in typeOrder) return // settings are kept by the clients that edit them
        val record = item["record"] as? JsonObject ?: return
        val id = record["id"]?.jsonPrimitive?.contentOrNull ?: return
        if (dirty(type, id)) {
            // Local edits win the race here and will be pushed; a real conflict is then reported by the server.
            if (merging) adoptVersion(type, id, record)
            return
        }
        applyRecord(type, record, force = false)
    }

    /** Re-enabling sync: a local item that exists in the cloud adopts its version so the next push is a patch. */
    private suspend fun adoptVersion(type: String, id: String, record: JsonObject) {
        val version = record["version"]?.jsonPrimitive?.longOrNull ?: return
        when (type) {
            EntityType.LIST_GROUP.wire -> db.listGroups().get(id)?.let { db.listGroups().put(it.copy(serverVersion = version, remoteJson = (record["group"] as? JsonObject)?.toString())) }
            EntityType.TASK.wire -> db.tasks().get(id)?.let { db.tasks().put(it.copy(serverVersion = version, remoteJson = (record["task"] as? JsonObject)?.toString())) }
            EntityType.TASK_LIST.wire -> db.taskLists().get(id)?.let { db.taskLists().put(it.copy(serverVersion = version, remoteJson = (record["list"] as? JsonObject)?.toString())) }
            EntityType.NOTE.wire -> db.notes().get(id)?.let { db.notes().put(it.copy(serverVersion = version, remoteJson = (record["note"] as? JsonObject)?.toString())) }
            EntityType.NOTE_FOLDER.wire -> db.noteFolders().get(id)?.let { db.noteFolders().put(it.copy(serverVersion = version, remoteJson = (record["note_folder"] as? JsonObject)?.toString())) }
            EntityType.EVENT.wire -> db.events().get(id)?.let { db.events().put(it.copy(serverVersion = version)) }
            EntityType.TAG.wire -> db.tags().get(id)?.let { db.tags().put(it.copy(serverVersion = version, remoteJson = (record["tag"] as? JsonObject)?.toString())) }
            EntityType.TAG_LINK.wire -> db.tags().link(id)?.let { db.tags().putLink(it.copy(serverVersion = version, remoteJson = (record["tag_link"] as? JsonObject)?.toString())) }
            EntityType.SPACE_CONFIG.wire -> db.spaces().config(id)?.let { db.spaces().putConfig(it.copy(serverVersion = version, remoteJson = (record["space_config"] as? JsonObject)?.toString())) }
            EntityType.SPACE_ITEM.wire -> db.spaces().item(id)?.let { db.spaces().putItem(it.copy(serverVersion = version, remoteJson = (record["space_item"] as? JsonObject)?.toString())) }
        }
    }

    private suspend fun applyRecord(type: String, record: JsonObject, force: Boolean) {
        val version = record["version"]?.jsonPrimitive?.longOrNull ?: return
        when (type) {
            EntityType.LIST_GROUP.wire -> (record["group"] as? JsonObject)?.let { o ->
                val local = db.listGroups().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.listGroups().put(WireMapper.groupFrom(o, version, local))
            }
            EntityType.TASK.wire -> (record["task"] as? JsonObject)?.let { o ->
                val local = db.tasks().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                val task = WireMapper.taskFrom(o, version, local)
                db.tasks().put(task)
                reminders.syncTask(task)
            }
            EntityType.TASK_LIST.wire -> (record["list"] as? JsonObject)?.let { o ->
                val local = db.taskLists().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.taskLists().put(WireMapper.listFrom(o, version, local))
                if (!force) adoptRemoteDefaultList()
            }
            EntityType.NOTE.wire -> (record["note"] as? JsonObject)?.let { o ->
                val local = db.notes().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                val note = WireMapper.noteFrom(o, version)
                db.notes().put(note)
                assets?.expect(com.alondra1.app.data.repository.NotesRepository.decodeIds(note.assetsJson))
            }
            EntityType.NOTE_FOLDER.wire -> (record["note_folder"] as? JsonObject)?.let { o ->
                val local = db.noteFolders().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.noteFolders().put(WireMapper.folderFrom(o, version))
            }
            EntityType.EVENT.wire -> (record["event"] as? JsonObject)?.let { o ->
                val local = db.events().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                val event = WireMapper.eventFrom(o, version)
                db.events().put(event)
                reminders.syncEvent(event)
            }
            EntityType.TAG.wire -> (record["tag"] as? JsonObject)?.let { o ->
                val local = db.tags().get(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.tags().put(WireMapper.tagFrom(o, version))
            }
            EntityType.TAG_LINK.wire -> (record["tag_link"] as? JsonObject)?.let { o ->
                val local = db.tags().link(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.tags().putLink(WireMapper.tagLinkFrom(o, version))
            }
            EntityType.SPACE_CONFIG.wire -> (record["space_config"] as? JsonObject)?.let { o ->
                // A Private Space (OpenAPI PrivateSpaceConfig) is accepted only with its provisioned id shape.
                val kind = (o["kind"] as? JsonPrimitive)?.contentOrNull
                val configId = (o["id"] as? JsonPrimitive)?.contentOrNull ?: return
                if ((kind == SpaceTemplates.KIND_PRIVATE || configId.startsWith("spp_")) && (kind != SpaceTemplates.KIND_PRIVATE || !SpaceTemplates.isPrivateId(configId))) return
                val local = db.spaces().config(configId)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.spaces().putConfig(WireMapper.spaceConfigFrom(o, version))
                // The same Space enabled here before this device synced (bootstrap): adopt the cloud's tags.
                if (local != null && local.serverVersion == null && local.deletedUtc == null) adoptSpaceTags(local, o)
            }
            EntityType.SPACE_ITEM.wire -> (record["space_item"] as? JsonObject)?.let { o ->
                val local = db.spaces().item(o["id"]!!.jsonPrimitive.content)
                if (!force && local?.serverVersion != null && local.serverVersion >= version) return
                db.spaces().putItem(WireMapper.spaceItemFrom(o, version))
            }
        }
    }

    private suspend fun applyDelete(change: JsonObject) {
        val type = change["resource_type"]?.jsonPrimitive?.contentOrNull ?: return
        val id = change["resource_id"]?.jsonPrimitive?.contentOrNull ?: return
        if (type !in typeOrder || dirty(type, id)) return
        tombstone(type, id)
    }

    private suspend fun tombstone(type: String, id: String) {
        val now = time.now()
        when (type) {
            EntityType.LIST_GROUP.wire -> db.listGroups().get(id)?.let { g ->
                db.listGroups().put(g.copy(deletedUtc = now)) // its lists become ungrouped (the server clears groupId)
                db.taskLists().active().filter { it.groupId == id }.forEach { db.taskLists().put(it.copy(groupId = null)) }
            }
            EntityType.TASK.wire -> db.tasks().get(id)?.let { db.tasks().put(it.copy(deletedUtc = now)); reminders.cancelTask(id) }
            EntityType.TASK_LIST.wire -> db.taskLists().get(id)?.let { db.taskLists().put(it.copy(deletedUtc = now)) }
            EntityType.NOTE.wire -> db.notes().get(id)?.let { db.notes().put(it.copy(deletedUtc = now)) }
            EntityType.NOTE_FOLDER.wire -> db.noteFolders().get(id)?.let { db.noteFolders().put(it.copy(deletedUtc = now)) } // its notes show in All notes
            EntityType.EVENT.wire -> db.events().get(id)?.let { db.events().put(it.copy(deletedUtc = now)); reminders.cancelEvent(id) }
            EntityType.TAG.wire -> db.tags().get(id)?.let { db.tags().put(it.copy(deletedUtc = now)) } // its links arrive as deletes too
            EntityType.TAG_LINK.wire -> db.tags().link(id)?.let { db.tags().putLink(it.copy(deletedUtc = now)) }
            // Deleting a Space deletes its items (the cloud sends their deletes too); tags, links and tasks stay.
            EntityType.SPACE_CONFIG.wire -> db.spaces().config(id)?.let { c ->
                db.spaces().putConfig(c.copy(deletedUtc = now, pinned = false))
                db.spaces().itemsOf(id).forEach { db.spaces().putItem(it.copy(deletedUtc = now)) }
            }
            EntityType.SPACE_ITEM.wire -> db.spaces().item(id)?.let { i ->
                db.spaces().putItem(i.copy(deletedUtc = now))
                // A goal's milestones and a metric's measurements go with it.
                db.spaces().itemsOf(i.spaceId).filter { it.parentId == id }.forEach { db.spaces().putItem(it.copy(deletedUtc = now)) }
            }
        }
    }

    private fun spaceConfig(o: JsonObject?) = o?.get("space_config") as? JsonObject

    /**
     * A Space configuration the cloud answered with a conflict. ALREADY_EXISTS: the same Space was enabled on another
     * device (derived id sp_<template>); this device adopts the cloud's copy and moves its task links from its own tag
     * to the cloud's tag (and category tags by key), so nothing is duplicated. A conflict because the cloud deleted the
     * Space while it was enabled again here: it is sent again as a create, which the cloud revives. True when handled.
     */
    private suspend fun spaceConflict(row: OutboxEntity, code: String?, current: JsonObject?, currentDeleted: Boolean): Boolean {
        val local = db.spaces().config(row.entityId) ?: return false
        if (currentDeleted || code == "NOT_FOUND") {
            // A Private Space deleted in the cloud is gone for good (never reissued, never re-created from here).
            if (local.deletedUtc != null || SpaceTemplates.isPrivate(local)) { tombstone(row.entityType, row.entityId); return true }
            db.spaces().putConfig(local.copy(serverVersion = null, remoteJson = null))
            enqueue(EntityType.SPACE_CONFIG, local.id)
            return true
        }
        if (code != "ALREADY_EXISTS" || current == null) return false
        val server = spaceConfig(current) ?: return false
        db.spaces().putConfig(WireMapper.spaceConfigFrom(server, current["version"]?.jsonPrimitive?.longOrNull ?: return false))
        adoptSpaceTags(local, server)
        return true
    }

    /** This device's never-synced copy of a Space gives way to the cloud's: its task links follow the cloud's tags. */
    private suspend fun adoptSpaceTags(local: com.alondra1.app.data.local.SpaceConfigEntity, server: JsonObject) {
        val serverTag = (server["tagId"] as? JsonPrimitive)?.contentOrNull ?: return
        if (serverTag != local.tagId) moveLinks(local.tagId, serverTag)
        val serverCategories = (server["categories"] as? JsonArray).orEmpty().mapNotNull { c ->
            val o = c as? JsonObject ?: return@mapNotNull null
            val key = (o["key"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val tag = (o["tagId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            key to tag
        }.toMap()
        com.alondra1.app.domain.SpaceCategoryRef.parse(local.categoriesJson).forEach { mine ->
            serverCategories[mine.key]?.takeIf { it != mine.tagId }?.let { moveLinks(mine.tagId, it) }
        }
    }

    /** Moves every assigned link of one tag to another (derived link ids, so other devices converge on the same links). */
    private suspend fun moveLinks(from: String, to: String) {
        val now = time.now()
        for (link in db.tags().linksOf(from)) {
            if (!link.removed) {
                val id = com.alondra1.app.domain.TagRules.linkId(to, link.objectType, link.objectRef)
                val existing = db.tags().link(id)?.takeIf { it.deletedUtc == null }
                if (existing == null || existing.removed) {
                    db.tags().putLink(existing?.copy(removed = false, modifiedUtc = now)
                        ?: link.copy(id = id, tagId = to, removed = false, createdUtc = now, modifiedUtc = now, serverVersion = null, remoteJson = null))
                    enqueue(EntityType.TAG_LINK, id)
                }
            }
            // A link the cloud never had simply goes; one it has is unassigned (removed), as unassigning always is.
            if (link.serverVersion == null) db.tags().putLink(link.copy(deletedUtc = now))
            else if (!link.removed) { db.tags().putLink(link.copy(removed = true, modifiedUtc = now)); enqueue(EntityType.TAG_LINK, link.id) }
        }
    }

    /** The cloud refused to delete the tag (TAG_IN_USE): the tag and the links deleted with it come back. */
    private suspend fun restoreTag(id: String) {
        val tag = db.tags().get(id) ?: return
        val deleted = tag.deletedUtc ?: return
        db.tags().allLinksOf(id).filter { it.deletedUtc == deleted }.forEach { db.tags().putLink(it.copy(deletedUtc = null)) }
        db.tags().put(tag.copy(deletedUtc = null))
    }

    /**
     * Two live tags with the same name (made on two devices offline): the one the cloud has keeps its id; a tag that
     * never reached the cloud (the cloud refused the name) hands its items over and disappears locally.
     */
    private suspend fun mergeDuplicateTags() = db.withTransaction {
        val now = time.now()
        for (group in db.tags().active().groupBy { it.nameKey }.values.filter { it.size > 1 }) {
            val sorted = group.sortedWith(compareBy({ it.serverVersion == null }, { it.createdUtc }))
            val keeper = sorted.first()
            for (other in sorted.drop(1).filter { it.serverVersion == null }) {
                for (link in db.tags().linksOf(other.id)) {
                    if (!link.removed && db.tags().countOn(link.objectType, link.objectRef) <= com.alondra1.app.domain.TagRules.MAX_PER_ITEM) {
                        val id = com.alondra1.app.domain.TagRules.linkId(keeper.id, link.objectType, link.objectRef)
                        val existing = db.tags().link(id)?.takeIf { it.deletedUtc == null }
                        if (existing == null || existing.removed) {
                            db.tags().putLink(existing?.copy(removed = false, modifiedUtc = now)
                                ?: link.copy(id = id, tagId = keeper.id, removed = false, createdUtc = now, modifiedUtc = now, serverVersion = null, remoteJson = null))
                            enqueue(EntityType.TAG_LINK, id)
                        }
                    }
                    db.tags().putLink(link.copy(deletedUtc = now))
                }
                // A Space that maps the duplicate (or uses it as a category) now maps the cloud's tag.
                for (space in db.spaces().configs()) {
                    val categories = com.alondra1.app.domain.SpaceCategoryRef.parse(space.categoriesJson)
                    if (space.tagId != other.id && categories.none { it.tagId == other.id }) continue
                    // A Private Space's mapping tag is the cloud's and never changes; only its category tags follow.
                    val remap = space.tagId == other.id && !SpaceTemplates.isPrivate(space)
                    db.spaces().putConfig(space.copy(tagId = if (remap) keeper.id else space.tagId,
                        categoriesJson = com.alondra1.app.domain.SpaceCategoryRef.encode(categories.map { if (it.tagId == other.id) it.copy(tagId = keeper.id) else it }),
                        modifiedUtc = now))
                    enqueue(EntityType.SPACE_CONFIG, space.id)
                }
                db.tags().put(other.copy(deletedUtc = now))
            }
        }
    }

    private companion object {
        const val MAX_PUSH_BYTES = 6 shl 20
        const val MAX_DOWNLOADS = 100
    }

    private data class Quad(val local: JsonObject, val remoteJson: String?, val version: Long?, val deleted: Boolean)
}
