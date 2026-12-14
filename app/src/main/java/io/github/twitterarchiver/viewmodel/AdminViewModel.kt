package io.github.twitterarchiver.viewmodel

import android.app.Application
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.AppStrings
import io.github.twitterarchiver.data.ArchiveRepo
import io.github.twitterarchiver.data.GitHubIssue
import io.github.twitterarchiver.data.HealthSort
import io.github.twitterarchiver.data.RepoHealth
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.RotationConfig
import io.github.twitterarchiver.data.SecureStore
import io.github.twitterarchiver.data.WorkflowRun
import io.github.twitterarchiver.util.DateUtil
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit

/** 4 个仪表盘之一 */
enum class DashRepo(val repo: String, @androidx.annotation.StringRes val titleRes: Int) {
    HOME("home", R.string.dash_home),
    DISPATCHER("Dispatcher", R.string.dash_dispatcher),
    HEALTH("", R.string.dash_health),
    STARTER("project-starter", R.string.dash_starter),
    ALL_ARCHIVES("", R.string.dash_all_archives)
}

data class AdminState(
    val hasPat: Boolean = false,
    val message: String? = null,
    val runsByRepo: Map<String, List<WorkflowRun>> = emptyMap(),
    val loadingRepo: String? = null,
    val allArchives: List<ArchiveRepo> = emptyList(),
    val archivesLoading: Boolean = false,
    val pinnedRepos: List<String> = emptyList(),
    val repoStatus: Map<String, String> = emptyMap(),
    val requests: List<GitHubIssue> = emptyList(),
    val requestsLoading: Boolean = false,
    val checking: Boolean = false,
    val checkProgress: Int = 0,
    val checkTotal: Int = 0,
    val missingBanner: List<MissingItem> = emptyList(),
    val missingPinned: List<MissingItem> = emptyList(),
    val missingAvatar: List<MissingItem> = emptyList(),
    val integrityFailures: List<MissingItem> = emptyList(),
    val newlyCreated: List<String> = emptyList(),
    val pendingSetup: Map<String, PendingSetup> = emptyMap(),
    val checkDone: Boolean = false,
    val hasCheckedOnce: Boolean = false,
    val busy: Boolean = false,
    val patVerifying: Boolean = false,
    val health: List<RepoHealth> = emptyList(),
    val healthLoading: Boolean = false,
    val healthError: String? = null,
    val rotation: RotationConfig? = null,
    val healthSort: HealthSort = HealthSort.STALE
)

data class MissingItem(
    val repo: String,
    val account: String,
    val displayName: String,
    val avatarName: String = ""
)

/** 手动操作和后台恢复共用 busy。在主线程启动任务前先占用，拒绝时保留当前任务。 */
@androidx.annotation.MainThread
internal fun MutableStateFlow<AdminState>.beginAdminAction(pat: String?): String? {
    val error = when {
        pat.isNullOrBlank() -> R.string.admin_no_token
        value.busy -> R.string.admin_action_busy
        else -> null
    }
    if (error != null) {
        update { it.copy(message = AppStrings[error]) }
        return null
    }
    update { it.copy(busy = true) }
    return pat
}

class AdminViewModel(app: Application) : AndroidViewModel(app) {

    private fun str(@androidx.annotation.StringRes id: Int, vararg args: Any) =
        if (args.isEmpty()) getApplication<Application>().getString(id)
        else getApplication<Application>().getString(id, *args)

    private val repo = Repository.shared

    @Volatile
    private var patValue: String? = null
    private val store = SecureStore(app)

    private val _state = MutableStateFlow(AdminState())
    val state: StateFlow<AdminState> = _state.asStateFlow()

    private val setupManager = ArchiveSetupManager(
        app, repo, viewModelScope, _state, { patValue },
        ::pinRepo, ::addNewlyCreated, ::loadRequests
    )

    fun clearMessage() { _state.update { it.copy(message = null) } }

    fun checkPat() {
        viewModelScope.launch {
            val pat = store.getPat()
            patValue = pat
            _state.update { it.copy(hasPat = !pat.isNullOrBlank()) }
        }
    }
    fun savePat(pat: String) {
        viewModelScope.launch {
            _state.update { it.copy(patVerifying = true, message = null) }
            val user = repo.verifyToken(pat).getOrElse { err ->
                _state.update { it.copy(patVerifying = false, message = err.message ?: str(R.string.admin_verify_failed)) }
                return@launch
            }
            store.savePat(pat)
            patValue = pat
            _state.update { it.copy(
                patVerifying = false,
                hasPat = pat.isNotBlank(),
                message = str(R.string.admin_token_saved, user.login)
            ) }
        }
    }
    fun clearPat() {
        viewModelScope.launch {
            patValue = null
            setupManager.cancelRecovery()
            requestsJob?.cancel()
            opJob?.cancel()
            store.clearPat()
            _state.update { it.copy(hasPat = false, requests = emptyList(), requestsLoading = false,
                message = str(R.string.admin_token_cleared)) }
        }
    }

    fun loadRuns(repoName: String, silent: Boolean = false) {
        val pat = patValue ?: return
        viewModelScope.launch {
            if (!silent) _state.update { it.copy(loadingRepo = repoName) }
            repo.fetchWorkflowRuns(pat, repoName)
                .onSuccess { runs ->
                    _state.update { it.copy(
                        runsByRepo = it.runsByRepo + (repoName to runs),
                        loadingRepo = null
                    ) }
                }
                .onFailure { e ->
                    _state.update { st ->
                        if (silent) st.copy(loadingRepo = null)
                        else st.copy(loadingRepo = null,
                            message = str(R.string.admin_load_failed, e.message.orEmpty()))
                    }
                }
        }
    }

    suspend fun checkRepoExists(name: String): Boolean? {
        val pat = patValue ?: return null
        return repo.repoExists(pat, name)
    }

    fun refreshNewlyCreatedStatus() {
        val pat = patValue ?: return
        val names = _state.value.newlyCreated
        if (names.isEmpty()) return
        viewModelScope.launch {
            val gate = kotlinx.coroutines.sync.Semaphore(6)
            val result = java.util.concurrent.ConcurrentHashMap<String, String>()
            kotlinx.coroutines.coroutineScope {
                names.map { name ->
                    async {
                        gate.withPermit {
                            repo.fetchWorkflowRuns(pat, name).onSuccess { runs ->
                                val own = runs.filterNot {
                                    (it.name ?: "").contains("pages", ignoreCase = true)
                                }
                                val justCreated = _state.value.pendingSetup[pendingSetupKey(name)]?.let {
                                    System.currentTimeMillis() - it.createdAt < 120_000
                                } ?: false
                                result[name] = when {
                                    own.isEmpty() && justCreated -> "running"
                                    own.isEmpty() -> "unknown"
                                    own.any { it.status == "queued" || it.status == "in_progress" } -> "running"
                                    own.first().conclusion == "success" -> "success"
                                    else -> "failure"
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            _state.update { it.copy(repoStatus = it.repoStatus + result) }
        }
    }

    private val nonArchiveRepos = setOf("home", "Dispatcher", ".github", "project-starter")

    fun setHealthSort(sort: HealthSort) {
        _state.update { it.copy(healthSort = sort) }
    }

    fun loadHealth() {
        val pat = patValue ?: return
        if (_state.value.healthLoading) return
        viewModelScope.launch {
            _state.update { it.copy(healthLoading = true, healthError = null) }
            val repos = repo.fetchOrgRepos(pat).getOrElse {
                _state.update { it.copy(
                    healthLoading = false,
                    healthError = str(R.string.admin_repo_list_failed, it.message.orEmpty())) }
                return@launch
            }.filter { it.name !in nonArchiveRepos && !it.archived }

            val rotation = repo.fetchRotationConfig(pat, repos.size)
            val now = System.currentTimeMillis()
            val list = repos.map { r ->
                val days = r.pushedAt?.let {
                    val t = DateUtil.epochMillis(it)
                    if (t > 0) ((now - t) / 86_400_000L).toInt() else null
                }
                RepoHealth(
                    name = r.name,
                    sizeKb = r.size,
                    daysSincePush = days,
                    overdue = rotation != null && days != null && days > rotation.overdueDays,
                    private = r.private
                )
            }

            _state.update { it.copy(
                healthLoading = false,
                health = list,
                rotation = rotation,
                healthError = if (rotation == null) str(R.string.admin_rotation_unreadable) else null
            ) }
        }
    }

    fun refreshRunningStatus() = refreshStatus(onlyRunning = true)
    fun refreshAllStatus() = refreshStatus(onlyRunning = false)

    private fun refreshStatus(onlyRunning: Boolean) {
        val pat = patValue ?: return
        val st = _state.value
        val names = if (onlyRunning) {
            st.repoStatus.filterValues { it == "running" }.keys.toList()
        } else {
            (st.repoStatus.keys + st.newlyCreated).distinct()
        }
        if (names.isEmpty()) return
        viewModelScope.launch {
            val gate = kotlinx.coroutines.sync.Semaphore(6)
            val result = java.util.concurrent.ConcurrentHashMap<String, String>()
            kotlinx.coroutines.coroutineScope {
                names.map { name ->
                    async {
                        gate.withPermit {
                            repo.fetchWorkflowRuns(pat, name).onSuccess { runs ->
                                val own = runs.filterNot {
                                    (it.name ?: "").contains("pages", ignoreCase = true)
                                }
                                if (own.isNotEmpty()) {
                                    result[name] = when {
                                        own.any { it.status == "queued" || it.status == "in_progress" } -> "running"
                                        own.first().conclusion == "success" -> "success"
                                        else -> "failure"
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
            _state.update { it.copy(repoStatus = it.repoStatus + result) }
        }
    }

    fun loadAllArchives() {
        viewModelScope.launch {
            _state.update { it.copy(archivesLoading = true) }
            try {
                val repos = repo.getRepos()
                _state.update { it.copy(allArchives = repos, archivesLoading = false) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(archivesLoading = false,
                    message = str(R.string.admin_accounts_failed, e.message.orEmpty())) }
            }
        }
    }

    private var integrityJob: Job? = null
    // 检测期间完成的修复不能被随后到达的旧检测结果覆盖。
    private val repairsDuringCheck = mutableListOf<(AdminState) -> AdminState>()

    fun runIntegrityCheck(failedOnly: Boolean = false) {
        if (integrityJob?.isActive == true) return
        integrityJob = viewModelScope.launch {
            val previous = _state.value
            val all = try {
                previous.allArchives.ifEmpty { repo.getRepos() }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(message = str(R.string.admin_accounts_failed, e.message.orEmpty())) }
                return@launch
            }
            val failed = previous.integrityFailures.map { it.repo to it.account }.toSet()
            val archives = if (failedOnly) all.filter { (it.repoName to it.account) in failed } else all
            if (archives.isEmpty()) {
                _state.update { it.copy(message = str(R.string.admin_no_accounts)) }
                return@launch
            }
            val targets = archives.map { it.repoName to it.account }.toSet()
            fun retained(items: List<MissingItem>) = if (failedOnly) items.filterNot { (it.repo to it.account) in targets }
                else emptyList()
            val banner = retained(previous.missingBanner)
            val pinned = retained(previous.missingPinned)
            val avatar = retained(previous.missingAvatar)
            val failures = retained(previous.integrityFailures)
            _state.update { it.copy(
                checking = true, checkDone = false, checkProgress = 0,
                checkTotal = archives.size, missingBanner = banner,
                missingPinned = pinned, missingAvatar = avatar, integrityFailures = failures) }

            try {
                val latestAvatar = try {
                    repo.getRecentTimelineAccounts().associate { "${it.r}/${it.a}" to it.av }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }

                scanArchiveIntegrity(repo, archives, latestAvatar) { report ->
                    _state.update {
                        val progress = it.copy(
                            checkProgress = report.checked,
                            missingBanner = banner + report.missingBanner,
                            missingPinned = pinned + report.missingPinned,
                            missingAvatar = avatar + report.missingAvatar,
                            integrityFailures = failures + report.failures
                        )
                        repairsDuringCheck.fold(progress) { state, repair -> repair(state) }
                    }
                }
                _state.update { it.copy(checkDone = true, hasCheckedOnce = true) }
                saveMissingCache()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(message = str(R.string.admin_action_failed, e.message.orEmpty())) }
            } finally {
                repairsDuringCheck.clear()
                _state.update { it.copy(checking = false) }
            }
        }
    }

    fun addNewlyCreated(repoName: String) {
        val prefs = getApplication<Application>()
            .getSharedPreferences("integrity_check", android.content.Context.MODE_PRIVATE)
        val cur = (prefs.getString("newly_created", "") ?: "").split("\n").filter { it.isNotBlank() }
        if (repoName in cur) return
        val updated = listOf(repoName) + cur
        prefs.edit { putString("newly_created", updated.joinToString("\n")) }
        _state.update { it.copy(newlyCreated = updated) }
    }

    fun removeNewlyCreated(repoName: String) {
        val prefs = getApplication<Application>()
            .getSharedPreferences("integrity_check", android.content.Context.MODE_PRIVATE)
        val cur = (prefs.getString("newly_created", "") ?: "").split("\n")
            .filter { it.isNotBlank() && it != repoName }
        prefs.edit { putString("newly_created", cur.joinToString("\n")) }
        _state.update { it.copy(newlyCreated = cur) }
    }

    fun loadNewlyCreated() {
        val prefs = getApplication<Application>()
            .getSharedPreferences("integrity_check", android.content.Context.MODE_PRIVATE)
        val cur = (prefs.getString("newly_created", "") ?: "").split("\n").filter { it.isNotBlank() }
        _state.update { it.copy(newlyCreated = cur, pendingSetup = setupManager.readPendingSetup()) }
    }

    fun loadMissingCache() {
        if (_state.value.checking || _state.value.hasCheckedOnce) return
        val prefs = getApplication<Application>()
            .getSharedPreferences("integrity_check", android.content.Context.MODE_PRIVATE)
        val checked = prefs.getBoolean("checked_once", false)
        if (!checked) return
        fun parse(key: String): List<MissingItem> {
            val raw = prefs.getString(key, "") ?: ""
            if (raw.isBlank()) return emptyList()
            return raw.split("\n").mapNotNull { line ->
                val p = line.split("\t")
                if (p.size >= 3) MissingItem(p[0], p[1], p[2], p.getOrElse(3) { "" }) else null
            }.distinctBy { it.repo to it.account }
        }
        _state.update { it.copy(
            missingBanner = parse("missing_banner"),
            missingPinned = parse("missing_pinned"),
            missingAvatar = parse("missing_avatar"),
            integrityFailures = parse("integrity_failures"),
            hasCheckedOnce = true) }
    }

    private fun saveMissingCache() {
        val state = _state.value
        val prefs = getApplication<Application>()
            .getSharedPreferences("integrity_check", android.content.Context.MODE_PRIVATE)
        fun ser(list: List<MissingItem>) =
            list.joinToString("\n") { "${it.repo}\t${it.account}\t${it.displayName}\t${it.avatarName}" }
        prefs.edit {
            putBoolean("checked_once", true)
                .putString("missing_banner", ser(state.missingBanner))
                .putString("missing_pinned", ser(state.missingPinned))
                .putString("missing_avatar", ser(state.missingAvatar))
                .putString("integrity_failures", ser(state.integrityFailures))
        }
    }

    private fun List<MissingItem>.without(repoName: String, account: String) =
        filterNot { it.repo == repoName && it.account == account }

    private fun updateMissing(change: (AdminState) -> AdminState) {
        loadMissingCache()
        _state.update(change)
        if (_state.value.checking) repairsDuringCheck.add(change)
        else if (_state.value.hasCheckedOnce) saveMissingCache()
    }

    fun clearCheck() {
        _state.update { it.copy(checkDone = false) }
    }

    fun cancelRun(repoName: String, runId: Long) = op {
        repo.cancelRun(it, repoName, runId).getOrThrow()
        str(R.string.admin_pause_requested)
    }

    fun rerunRun(repoName: String, runId: Long) = op {
        repo.rerunRun(it, repoName, runId).getOrThrow()
        str(R.string.admin_retry_requested)
    }

    fun triggerWorkflow(
        repoName: String, workflow: String, inputs: Map<String, String> = emptyMap(),
        onDispatched: () -> Unit = {}
    ) = op {
        repo.dispatchWorkflow(it, repoName, workflow, inputs).getOrThrow()
        pinRepo(repoName)
        onDispatched()
        str(R.string.admin_workflow_triggered, workflow)
    }

    private fun pinRepo(repoName: String) {
        val newPinned = listOf(repoName) + _state.value.pinnedRepos.filter { it != repoName }
        _state.update { it.copy(
            pinnedRepos = newPinned.take(20),
            repoStatus = it.repoStatus + (repoName to "running")
        ) }
    }

    private var opJob: Job? = null

    private fun op(
        @androidx.annotation.StringRes failure: Int = R.string.admin_action_failed,
        action: suspend (String) -> String
    ) {
        val pat = _state.beginAdminAction(patValue) ?: return
        opJob = viewModelScope.launch {
            try {
                val message = action(pat)
                _state.update { it.copy(message = message) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(message = str(failure, e.message.orEmpty())) }
            } finally {
                _state.update { it.copy(busy = false) }
            }
        }
    }

    private var requestsJob: Job? = null

    fun loadRequests() {
        val pat = patValue ?: return
        requestsJob?.cancel()
        requestsJob = viewModelScope.launch {
            _state.update { it.copy(requestsLoading = true) }
            try {
                val reqs = repo.getRequests(pat)
                currentCoroutineContext().ensureActive()
                if (patValue == pat) _state.update { it.copy(requests = reqs, requestsLoading = false) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(requestsLoading = false, message = str(R.string.admin_requests_failed, e.message.orEmpty())) }
            }
        }
    }

    fun approveRequest(number: Int, rawAccount: String) = setupManager.approveRequest(number, rawAccount)
    fun rejectRequest(number: Int) = setupManager.rejectRequest(number)
    fun createArchive(rawName: String, since: String) = setupManager.createArchive(rawName, since)
    fun resumePendingSetups() = setupManager.resumePendingSetups()
    fun retryPendingSetup(name: String) = setupManager.retryPendingSetup(name)
    fun confirmPendingDispatch(name: String) = setupManager.confirmPendingDispatch(name)
    fun cancelPendingSetup(name: String) = setupManager.cancelPendingSetup(name)

    suspend fun readFile(repoName: String, path: String): Result<Pair<String, String>> {
        val pat = patValue ?: return Result.failure(Exception(str(R.string.admin_no_token)))
        return repo.fetchFileContent(pat, repoName, path)
    }
    /** 读取 profile.json */
    suspend fun readProfile(repoName: String, account: String): Result<Pair<String, String>> {
        val pat = patValue ?: return Result.failure(Exception(str(R.string.admin_no_token)))
        return repo.fetchFileContent(pat, repoName, "accounts/$account/wayback_snapshots/profile.json")
    }
    /** 写 profile.json */
    suspend fun writeProfile(
        repoName: String, account: String, content: String, sha: String, hasPinned: Boolean
    ): Result<Unit> {
        val pat = patValue ?: return Result.failure(Exception(str(R.string.admin_no_token)))
        return repo.putFileContent(pat, repoName, "accounts/$account/wayback_snapshots/profile.json",
            content, sha, str(R.string.admin_profile_commit, account)).onSuccess {
            if (hasPinned) updateMissing { it.copy(missingPinned = it.missingPinned.without(repoName, account)) }
        }
    }
    /** 上传 banner（图片 base64） */
    fun uploadBanner(repoName: String, account: String, base64NoWrap: String, sha: String) =
        op {
            repo.putFileContentRaw(it, repoName,
                "accounts/$account/wayback_snapshots/avatar/1500x500.jpg",
                base64NoWrap, sha, str(R.string.admin_banner_commit, account)).getOrThrow()
            updateMissing { state -> state.copy(missingBanner = state.missingBanner.without(repoName, account)) }
            str(R.string.admin_banner_uploaded)
        }

    fun fixLatestAvatar(repoName: String, account: String, knownTarget: String? = null) =
        op(R.string.admin_fix_failed) {
            val message = repo.fixLatestAvatar(it, repoName, account, knownTarget).getOrThrow()
            updateMissing { state -> state.copy(missingAvatar = state.missingAvatar.without(repoName, account)) }
            message
        }

    suspend fun writeFile(repoName: String, path: String, content: String, sha: String): Result<Unit> {
        val pat = patValue ?: return Result.failure(Exception(str(R.string.admin_no_token)))
        return repo.putFileContent(pat, repoName, path, content, sha, str(R.string.admin_file_commit, path))
    }
}
