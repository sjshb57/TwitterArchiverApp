package io.github.twitterarchiver.viewmodel

import android.app.Application
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.GitHubOperationException
import io.github.twitterarchiver.util.AccountUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

/** 建档与申请审批的持久化任务恢复。 */
internal class ArchiveSetupManager(
    private val app: Application,
    private val repo: Repository,
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<AdminState>,
    private val currentPat: () -> String?,
    private val pinRepo: (String) -> Unit,
    private val addNewlyCreated: (String) -> Unit,
    private val loadRequests: () -> Unit
) {
    private val pendingStore = PendingSetupStore(app)
    private var resumeJob: Job? = null
    private var actionJob: Job? = null

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any) =
        if (args.isEmpty()) app.getString(id) else app.getString(id, *args)

    fun cancelRecovery() {
        resumeJob?.cancel()
        actionJob?.cancel()
    }

    fun readPendingSetup() = pendingStore.read()

    private suspend fun updatePendingSetup(name: String, change: (PendingSetup?) -> PendingSetup?) {
        val updated = withContext(Dispatchers.IO) { pendingStore.update(name, change) }
        state.update { it.copy(pendingSetup = updated) }
    }

    private suspend fun markPendingSetup(name: String, since: String, issueNumber: Int? = null) =
        updatePendingSetup(name) { PendingSetup(name, since, System.currentTimeMillis(), issueNumber, repoCreated = false) }

    private suspend fun markRepoCreated(name: String) =
        updatePendingSetup(name) { it?.copy(repoCreated = true, paused = false, lastError = "") }

    private suspend fun markSetupAttempt(name: String) =
        updatePendingSetup(name) { it?.copy(lastAttemptAt = System.currentTimeMillis(), paused = false, lastError = "") }

    private suspend fun markDispatchAttempt(name: String) {
        val now = System.currentTimeMillis()
        updatePendingSetup(name) { it?.copy(lastAttemptAt = now, dispatchAttemptAt = now, paused = false, lastError = "") }
    }

    private suspend fun recordFailure(
        name: String, error: Throwable, uncertainDispatch: Boolean = false, waitingForWorkflow: Boolean = false
    ) {
        val response = error as? GitHubOperationException
        val permanent = shouldPauseSetup(error, waitingForWorkflow)
        updatePendingSetup(name) {
            it?.copy(paused = permanent, lastError = error.message.orEmpty(),
                dispatchAttemptAt = if (uncertainDispatch && response?.definitive == true) 0L else it.dispatchAttemptAt)
        }
    }

    private suspend fun markSetupDispatched(name: String) =
        updatePendingSetup(name) { it?.copy(setupDispatched = true, paused = false, lastError = "") }

    private suspend fun clearPendingSetup(name: String) = updatePendingSetup(name) { null }

    fun approveRequest(number: Int, rawAccount: String) = startArchive(rawAccount, "", number)

    fun createArchive(rawName: String, since: String) = startArchive(rawName, since)

    private fun startArchive(rawName: String, since: String, issueNumber: Int? = null) {
        val name = AccountUtil.normalize(rawName)
        if (!AccountUtil.isValidHandle(name)) {
            state.update { it.copy(message = str(R.string.request_invalid_handle)) }
            return
        }
        val errorId = if (issueNumber == null) R.string.admin_create_repo_failed else R.string.admin_create_failed
        runAction({ str(errorId, it.message.orEmpty()) }) { pat ->
            pinRepo(name)
            if (issueNumber == null) state.update { it.copy(message = str(R.string.admin_creating_repo)) }
            if (readPendingSetup().containsKey(pendingSetupKey(name))) {
                state.update { it.copy(message = str(R.string.admin_setup_waiting, name)) }
            } else if (prepareCreation(pat, name, since, issueNumber)) {
                dispatchSetup(pat, name, since, fromUser = true)
            }
        }
    }

    fun rejectRequest(number: Int) = runAction({ str(R.string.admin_action_failed, it.message.orEmpty()) }) { pat ->
        val pending = readPendingSetup().values.firstOrNull { it.issueNumber == number }
        if (pending != null) {
            state.update { it.copy(message = str(R.string.admin_setup_waiting, pending.repo)) }
        } else {
            repo.closeIssue(pat, number).getOrThrow()
            state.update { it.copy(message = str(R.string.admin_request_rejected)) }
            loadRequests()
        }
    }

    private suspend fun prepareCreation(pat: String, name: String, since: String, issue: Int? = null): Boolean {
        when (repo.repoExists(pat, name)) {
            true -> {
                state.update { it.copy(message = str(R.string.admin_approve_exists, name)) }
                return false
            }
            null -> {
                state.update { it.copy(message = str(R.string.admin_setup_waiting, name)) }
                return false
            }
            false -> Unit
        }
        if (currentPat() != pat) return false
        markPendingSetup(name, since, issue)
        return createPendingRepo(pat, name)
    }

    private suspend fun createPendingRepo(pat: String, name: String): Boolean {
        if (currentPat() != pat) return false
        markSetupAttempt(name)
        val result = repo.generateRepo(pat, name)
        if (result.isFailure) {
            result.exceptionOrNull()?.let { recordFailure(name, it) }
            state.update { it.copy(message = str(R.string.admin_create_repo_failed,
                result.exceptionOrNull()?.message.orEmpty())) }
            return false
        }
        markRepoCreated(name)
        addNewlyCreated(name)
        state.update { it.copy(message = str(R.string.admin_repo_created)) }
        return true
    }

    private suspend fun awaitSetupReady(pat: String, name: String): Boolean {
        repeat(27) {
            if (repo.workflowExists(pat, name, "setup.yml")) return true
            kotlinx.coroutines.delay(1500.milliseconds)
        }
        return false
    }

    private suspend fun dispatchSetup(pat: String, name: String, since: String, fromUser: Boolean) {
        if (currentPat() != pat) return
        markSetupAttempt(name)
        val ready = try {
            awaitSetupReady(pat, name)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            recordFailure(name, e, waitingForWorkflow = true)
            state.update { it.copy(message = str(R.string.admin_retry_setup_failed, name, e.message.orEmpty())) }
            return
        }
        if (!ready) {
            state.update { it.copy(message = str(R.string.admin_workflow_not_ready, name)) }
            return
        }
        if (currentPat() != pat) return
        markDispatchAttempt(name)
        repo.dispatchWorkflow(pat, name, "setup.yml", mapOf("since" to since))
            .onSuccess {
                markSetupDispatched(name)
                finishSetup(pat, name)
            }
            .onFailure { e ->
                recordFailure(name, e, uncertainDispatch = true, waitingForWorkflow = true)
                val id = if (fromUser) R.string.admin_setup_failed else R.string.admin_retry_setup_failed
                state.update { it.copy(message = str(id, name, e.message.orEmpty())) }
            }
    }

    private suspend fun finishSetup(pat: String, name: String) {
        if (currentPat() != pat) {
            return
        }
        val item = readPendingSetup()[pendingSetupKey(name)] ?: return
        completePendingApproval(item, { repo.closeIssue(pat, it) }, { clearPendingSetup(name) })
            .onSuccess {
                val message = if (item.issueNumber == null) R.string.admin_setup_triggered else R.string.admin_approved
                state.update { it.copy(message = str(message, name)) }
            }
            .onFailure { e ->
                recordFailure(name, e)
                state.update { it.copy(message = str(R.string.admin_close_pending, name, e.message.orEmpty())) }
            }
        if (item.issueNumber != null) loadRequests()
    }

    private suspend fun resumeSetup(pat: String, item: PendingSetup, manual: Boolean = false) {
        if (currentPat() != pat || item.paused && !manual) return
        when (item.recoveryPhase) {
            SetupRecoveryPhase.CREATE_REPO -> resumeCreation(pat, item, manual)
            SetupRecoveryPhase.WAIT_FOR_WORKFLOW -> dispatchSetup(pat, item.repo, item.since, fromUser = manual)
            SetupRecoveryPhase.VERIFY_DISPATCH -> resolveDispatch(pat, item, manual)
            SetupRecoveryPhase.FINISH -> finishSetup(pat, item.repo)
        }
    }

    private suspend fun pauseSetup(name: String, messageId: Int) {
        val message = str(messageId, name)
        updatePendingSetup(name) { it?.copy(paused = true, lastError = message) }
        state.update { it.copy(message = message) }
    }

    private suspend fun resumeCreation(pat: String, item: PendingSetup, manual: Boolean) {
        if (System.currentTimeMillis() - item.lastAttemptAt < 120_000L) {
            state.update { it.copy(message = str(R.string.admin_setup_waiting, item.repo)) }
            return
        }
        when (creationRecovery(repo.repoExists(pat, item.repo), manual)) {
            CreationRecovery.ADOPT -> {
                markRepoCreated(item.repo)
                addNewlyCreated(item.repo)
            }
            CreationRecovery.CREATE -> if (!createPendingRepo(pat, item.repo)) return
            CreationRecovery.PAUSE -> {
                pauseSetup(item.repo, R.string.admin_setup_repo_uncertain)
                return
            }
            CreationRecovery.WAIT -> return
        }
        dispatchSetup(pat, item.repo, item.since, fromUser = manual)
    }

    private suspend fun resolveDispatch(pat: String, item: PendingSetup, manual: Boolean) {
        if (manual && System.currentTimeMillis() - maxOf(item.createdAt, item.lastAttemptAt) >= 120_000L) {
            dispatchSetup(pat, item.repo, item.since, fromUser = true)
        } else if (!manual) {
            pauseSetup(item.repo, R.string.admin_setup_uncertain)
        } else {
            state.update { it.copy(message = str(R.string.admin_setup_waiting, item.repo)) }
        }
    }

    fun retryPendingSetup(name: String) = runPendingAction(name) { pat, item ->
        resumeSetup(pat, item, manual = true)
    }

    fun confirmPendingDispatch(name: String) = runPendingAction(name) { pat, item ->
        if (item.recoveryPhase == SetupRecoveryPhase.VERIFY_DISPATCH && repo.repoExists(pat, item.repo) == true) {
            markSetupDispatched(item.repo)
            finishSetup(pat, item.repo)
        } else {
            state.update { it.copy(message = str(R.string.admin_setup_waiting, item.repo)) }
        }
    }

    fun cancelPendingSetup(name: String) = runPendingAction(name) { _, item ->
        clearPendingSetup(item.repo)
        state.update { it.copy(message = str(R.string.admin_setup_cancelled, item.repo)) }
    }

    private fun runPendingAction(name: String, action: suspend (String, PendingSetup) -> Unit) =
        runAction({ str(R.string.admin_retry_setup_failed, name, it.message.orEmpty()) }) { pat ->
            val item = readPendingSetup()[pendingSetupKey(name)] ?: return@runAction
            if (currentPat() == pat) action(pat, item)
        }

    private fun runAction(errorMessage: (Exception) -> String, action: suspend (String) -> Unit) {
        val pat = currentPat() ?: return
        if (state.value.busy) return
        actionJob = scope.launch {
            state.update { it.copy(busy = true) }
            try {
                action(pat)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                state.update { it.copy(message = errorMessage(e)) }
            } finally {
                state.update { it.copy(busy = false) }
            }
        }
    }

    fun resumePendingSetups() {
        val pat = currentPat() ?: return
        if (resumeJob?.isActive == true || state.value.busy) return
        val pending = readPendingSetup()
        if (pending.isEmpty()) return
        resumeJob = scope.launch {
            val now = System.currentTimeMillis()
            for (key in pending.keys) {
                if (currentPat() != pat || state.value.busy) break
                val item = readPendingSetup()[key] ?: continue
                if (item.paused) continue
                if (!item.setupDispatched && now - maxOf(item.createdAt, item.lastAttemptAt) < 120_000L) continue
                state.update { it.copy(busy = true) }
                try {
                    resumeSetup(pat, item)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    state.update { it.copy(message = str(R.string.admin_retry_setup_failed, item.repo, e.message.orEmpty())) }
                } finally {
                    state.update { it.copy(busy = false) }
                }
            }
        }
    }

}
