package com.alondra1.app.data.sync

import com.alondra1.app.auth.AccountRepository
import com.alondra1.app.auth.ApiException
import com.alondra1.app.auth.SessionStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Cloud Sync is on whenever someone is signed in with email, and off when no one is (product owner decision of
 * 2027-01-01, replacing the opt-in of AL1-SPEC-0011 §9.3 MIG-03). After a sign-in, at launch and when the app comes
 * back to the foreground, this finds (or creates, `POST /v1/tenants` type personal) the account's personal space, checks
 * its plan and starts sync: tasks made on this phone without an account are merged into the account without a question
 * (after a backup, no duplicates, cloud default list adopted; [SyncEngine.enable]), and the first sync claims Private
 * Spaces. It does nothing while Cloud Sync runs, after the person turned it off, or when this phone's data was synced
 * with another account (MIG-09: it is never sent to a second account). A plan without Cloud Sync keeps everything local
 * and is asked again later ([RECHECK_MILLIS], or at once from Settings), so sync starts when the plan changes.
 */
class AutoSync(
    private val account: AccountRepository,
    private val session: SessionStore,
    private val engine: SyncEngine,
    private val onSyncConfigured: (Boolean) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    enum class Outcome { NOT_SIGNED_IN, ALREADY_ON, TURNED_OFF, OTHER_ACCOUNT, NOT_YET, PLAN_REQUIRED, FAILED, STARTED }

    private val lock = Mutex()
    private var lastAttempt: Long? = null
    private val _notice = MutableStateFlow<String?>(null)

    /** A short message for a snackbar after sync started by itself (e.g. how many local tasks went to the account). */
    val notice: StateFlow<String?> = _notice
    fun noticeShown() { _notice.value = null }

    /** Starts Cloud Sync if it should run and does not. [force]: ask the plan again now (sign-in, Settings). */
    suspend fun ensure(force: Boolean = false): Outcome = lock.withLock {
        val s = session.state.value
        when {
            !account.configured || !s.signedIn -> Outcome.NOT_SIGNED_IN
            s.syncEnabled -> Outcome.ALREADY_ON
            s.syncOff -> Outcome.TURNED_OFF
            engine.otherAccount() -> { engine.refuseOtherAccount(); Outcome.OTHER_ACCOUNT }
            !force && lastAttempt?.let { clock() - it < RECHECK_MILLIS } == true -> Outcome.NOT_YET
            else -> start()
        }
    }

    /** Settings → Account & Cloud → Turn on Cloud Sync after the person turned it off. */
    suspend fun turnOn(): Outcome {
        session.setSyncOff(false)
        return ensure(force = true)
    }

    private suspend fun start(): Outcome {
        lastAttempt = clock()
        val space = try {
            account.personalSpace().also { space ->
                val plan = account.entitlements(space.id)
                if (!plan.sync || !plan.syncWrite) {
                    engine.planRequired(readOnly = plan.state == "read_only")
                    return Outcome.PLAN_REQUIRED
                }
            }
        } catch (e: ApiException) {
            engine.startFailed(e)
            return Outcome.FAILED
        }
        val local = engine.unsyncedTaskCount()
        val status = engine.enable(space.id)
        if (!session.state.value.syncEnabled) return Outcome.FAILED
        onSyncConfigured(true) // background sync and adaptive sync; a first run that failed is retried from here
        if (status.state == SyncState.SYNCED) _notice.value = when (local) {
            0 -> "Cloud Sync is on."
            1 -> "Cloud Sync is on. 1 task from this phone was synced to your account."
            else -> "Cloud Sync is on. $local tasks from this phone were synced to your account."
        }
        return Outcome.STARTED
    }

    companion object {
        /** How often a plan without Cloud Sync is asked again in the background (launch and foreground). */
        const val RECHECK_MILLIS = 10 * 60 * 1000L
    }
}
