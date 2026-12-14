package io.github.twitterarchiver.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.AppStrings
import io.github.twitterarchiver.data.CrossReply
import io.github.twitterarchiver.data.GitHubApi
import io.github.twitterarchiver.data.GlobalIndexStore
import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.data.GlobalShard
import io.github.twitterarchiver.data.IndexAccount
import io.github.twitterarchiver.data.ThreadLoadResult
import io.github.twitterarchiver.data.sameAccountOrder
import io.github.twitterarchiver.util.SearchUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

data class GlobalState(
    val loading: Boolean = true,
    val visible: List<GlobalPost> = emptyList(),
    val query: String = "",
    val filtering: Boolean = false,
    val error: String? = null,
    val totalCount: Int = 0,
    val canLoadMore: Boolean = false,
    val loadingFull: Boolean = false,
    val globalTotal: Int = 0,
    val shards: List<GlobalShard> = emptyList(),
    val downloadedMonths: Set<String> = emptySet(),
    val staleMonths: Set<String> = emptySet(),
    val orphanMonths: Set<String> = emptySet(),
    val monthProgress: Map<String, Float> = emptyMap(),
    val indexError: String? = null,
    val dayCounts: Map<String, Int> = emptyMap(),
    val activeDate: String? = null,
    val filterAccounts: Set<Pair<String, String>> = emptySet(),
    val accounts: List<IndexAccount> = emptyList(),
    val searchTotal: Int = 0,
    val searchMissingMonth: String? = null,
    val jumpTarget: String? = null
)

private const val SEARCH_DEBOUNCE_MS = 200L

class GlobalTimelineViewModel(private val api: GitHubApi = GitHubApi.shared) : ViewModel() {

    private val _state = MutableStateFlow(GlobalState())
    val state: StateFlow<GlobalState> = _state.asStateFlow()
    private val _threadRevision = MutableStateFlow(0L)
    val threadRevision: StateFlow<Long> = _threadRevision.asStateFlow()

    private var allPosts: List<GlobalPost> = emptyList()
    private var filtered: List<GlobalPost> = emptyList()
    private var allAccounts: List<IndexAccount> = emptyList()
    private var currentFilters: Set<Pair<String, String>> = emptySet()
    private var crossReplies: Map<String, List<CrossReply>> = emptyMap()
    private val pageSize = 30
    private var page = 0
    private var recentLoaded = false
    private var fullLoaded = false
    private var meta: io.github.twitterarchiver.data.GlobalIndexMeta? = null
    private var recentPosts: List<GlobalPost> = emptyList()
    private var recentAccounts: List<IndexAccount>? = null
    private val monthPosts = LinkedHashMap<String, List<GlobalPost>>()
    private var loadedMonths: Set<String> = emptySet()
    private val shardMonths: Set<String> get() = meta?.shards.orEmpty().map { it.month }.toSet()
    private var activeDate: String? = null
    private val monthLock = kotlinx.coroutines.sync.Mutex()
    private val shardLocks = HashMap<String, kotlinx.coroutines.sync.Mutex>()
    private fun shardLock(month: String) = shardLocks.getOrPut(month) { kotlinx.coroutines.sync.Mutex() }
    private var loadJob: Job? = null
    private var fullJob: Job? = null
    private var dateJob: Job? = null
    private var crossRepliesJob: Job? = null
    private var crossRepliesFailure: Exception? = null
    private fun generation(month: String): Long = GlobalIndexStore.generation(month)

    private fun bumpDeleteEpoch(month: String) = GlobalIndexStore.invalidate(month)

    private suspend fun downloadedMonths(): Set<String> =
        withContext(Dispatchers.IO) { GlobalIndexStore.downloadedMonths() }

    init { load() }

    fun load(force: Boolean = false) {
        if (!force && (recentLoaded || loadJob?.isActive == true)) return
        loadJob?.cancel()
        if (force) {
            fullJob?.cancel()
            crossRepliesJob?.cancel()
            dateJob?.cancel()
            fullJob = null
        }
        loadJob = viewModelScope.launch {
            _state.update { it.copy(loading = true, error = null, indexError = null) }
            if (force) {
                fullLoaded = false
                lastNarrow = null
                _state.update { it.copy(loadingFull = false) }
            }
            try {
                val (accts, recent) = api.fetchRecentTimeline(forceNetwork = force)
                recentAccounts = accts
                val recentUnique = recent.distinctBy { it.tweetId }
                recentPosts = recentUnique
                val accounts = meta?.accounts ?: accts
                if (allAccounts != accounts) crossReplies = emptyMap()
                allAccounts = accounts
                recentLoaded = true
                page = 0
                monthLock.withLock { rebuildFromLoaded() }
                loadFull(forceNetwork = force)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.update { it.copy(error = AppStrings.get(R.string.load_failed, e.message.orEmpty())) }
                loadFullAsInitial(forceNetwork = force)
            }
        }
    }

    /** 只取分片清单；历史内容一律按需下载，冷启动不主动拉取任何整年。 */
    private fun loadFull(forceNetwork: Boolean = false) {
        if (fullLoaded || fullJob?.isActive == true) return
        fullJob = viewModelScope.launch {
            _state.update { it.copy(loadingFull = true) }
            try {
                val m = api.fetchGlobalMeta(forceNetwork)
                monthLock.withLock {
                    val previous = meta
                    val oldShards = previous?.shards.orEmpty().associateBy { it.month }
                    val newShards = m.shards.associateBy { it.month }
                    val changed = oldShards.keys.filter {
                        oldShards[it] != newShards[it] || previous?.accounts != m.accounts
                    }
                    changed.forEach { month ->
                        bumpDeleteEpoch(month)
                        if (month !in newShards) monthPosts.remove(month)
                    }
                    loadedMonths = loadedMonths - changed.toSet()
                    meta = m
                    if (allAccounts != m.accounts) {
                        crossReplies = emptyMap()
                        _threadRevision.update { it + 1 }
                    }
                    allAccounts = m.accounts
                    rebuildFromLoaded()
                }
                fullLoaded = true
                val epochs = m.shards.associate { it.month to generation(it.month) }
                val local = downloadedMonths()
                _state.update { it.copy(
                    globalTotal = m.total,
                    shards = m.shards
                ) }
                updateDownloaded(local)
                loadCrossReplies()
                m.shards.filter { it.month in local }
                    .forEach {
                        loadShard(it, rebuild = false,
                            expectedEpoch = epochs.getValue(it.month), onlyLocal = true)
                    }
                monthLock.withLock { rebuildFromLoaded() }
                _state.update { it.copy(loadingFull = false) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                fullLoaded = false
                _state.update { it.copy(
                    loadingFull = false,
                    indexError = AppStrings.get(
                        R.string.index_manifest_failed,
                        "${e::class.java.simpleName} ${e.message.orEmpty()}".trim()
                    )
                ) }
            }
        }
    }

    /** 下载并合入某一年的全部月份 */
    fun downloadYear(year: String) {
        val m = meta ?: return
        val shards = m.shardsOf(year).sortedByDescending { it.month }
        val epochs = shards.associate { it.month to generation(it.month) }
        viewModelScope.launch {
            for (shard in shards)
                loadShard(shard, rebuild = false, expectedEpoch = epochs.getValue(shard.month))
            monthLock.withLock { rebuildFromLoaded() }
        }
    }

    /** 下载并合入单个月份 */
    fun downloadMonth(month: String) {
        val shard = meta?.shards?.find { it.month == month } ?: return
        val epoch = generation(month)
        viewModelScope.launch { loadShard(shard, expectedEpoch = epoch) }
    }

    fun deleteMonth(month: String) = deleteMonths(setOf(month))

    fun deleteYear(year: String) {
        val months = (loadedMonths + meta?.shardsOf(year).orEmpty().map { it.month } +
            _state.value.staleMonths + _state.value.orphanMonths).filter { it.startsWith(year) }.toSet()
        deleteMonths(months, year)
    }

    private fun deleteMonths(months: Set<String>, year: String? = null) {
        months.forEach(::bumpDeleteEpoch)
        viewModelScope.launch {
            val targets = if (year == null) months else {
                val extra = downloadedMonths().filter { it.startsWith(year) && it !in months }
                extra.forEach(::bumpDeleteEpoch)
                months + extra
            }
            for (month in targets) {
                try {
                    shardLock(month).withLock {
                        withContext(Dispatchers.IO) { GlobalIndexStore.deleteMonth(month) }
                        monthLock.withLock {
                            loadedMonths = loadedMonths - month
                            monthPosts.remove(month)
                        }
                    }
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    _state.update { it.copy(indexError = AppStrings.get(R.string.load_failed, e.message.orEmpty())) }
                }
            }
            monthLock.withLock {
                rebuildFromLoaded()
                updateDownloaded(downloadedMonths())
            }
        }
    }

    private suspend fun loadShard(
        shard: GlobalShard,
        rebuild: Boolean = true,
        expectedEpoch: Long = generation(shard.month),
        onlyLocal: Boolean = false
    ) = shardLock(shard.month).withLock {
        if (generation(shard.month) != expectedEpoch) return@withLock
        if (shard.month in loadedMonths) return@withLock
        val m = meta ?: return@withLock
        if (m.shards.none { it == shard }) return@withLock
        try {
            loadShardLocked(shard, m, expectedEpoch, onlyLocal, rebuild)
        } finally {
            _state.update { it.copy(monthProgress = it.monthProgress - shard.month) }
        }
    }

    private suspend fun loadShardLocked(
        shard: GlobalShard,
        m: io.github.twitterarchiver.data.GlobalIndexMeta,
        epochBefore: Long,
        onlyLocal: Boolean,
        rebuild: Boolean
    ) {
        if (!onlyLocal) _state.update { it.copy(
            indexError = null, monthProgress = it.monthProgress + (shard.month to 0f)) }
        val fresh = try {
            var lastPct = -1
            api.fetchGlobalShard(shard, m.accounts, expectedGeneration = epochBefore, onlyLocal = onlyLocal) { done ->
                if (!onlyLocal && shard.bytes > 0) {
                    val p = (done.toFloat() / shard.bytes).coerceIn(0f, 1f)
                    val pct = (p * 100).toInt()
                    if (pct != lastPct) {
                        lastPct = pct
                        _state.update { it.copy(
                            monthProgress = it.monthProgress + (shard.month to p)) }
                    }
                }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            _state.update {
                it.copy(
                    indexError = AppStrings.get(
                        R.string.shard_download_failed, shard.month,
                        "${e::class.java.simpleName} ${e.message.orEmpty()}".trim()
                    )
                )
            }
            null
        }
        val posts = fresh ?: try { api.fetchStaleGlobalShard(shard.month) } catch (fallbackError: Exception) {
            currentCoroutineContext().ensureActive()
            android.util.Log.w("GlobalTimeline", "Stale shard read failed", fallbackError)
            null
        } ?: return
        monthLock.withLock {
            if (shard.month in loadedMonths) return@withLock
            if (generation(shard.month) != epochBefore) return@withLock
            monthPosts[shard.month] = posts
            if (fresh != null) loadedMonths = loadedMonths + shard.month
            if (rebuild) rebuildFromLoaded()
            updateDownloaded(downloadedMonths())
        }
    }

    private fun updateDownloaded(months: Set<String>) {
        val known = months.intersect(meta?.shards.orEmpty().map { it.month }.toSet())
        _state.update { it.copy(
            downloadedMonths = known.intersect(loadedMonths),
            staleMonths = known - loadedMonths,
            orphanMonths = months - known
        ) }
    }

    /** 用「近期时间线 + 已加载的月份」重建总表 */
    private suspend fun rebuildFromLoaded() {
        val recent = recentPosts
        val fresh = loadedMonths
        val (merged, counts) = withContext(Dispatchers.Default) {
            val posts = mergeTimelinePosts(recent, monthPosts, fresh)
            val m = HashMap<String, Int>()
            for (p in posts) {
                val d = p.displayDate
                if (d.isNotBlank()) m[d] = (m[d] ?: 0) + 1
            }
            posts to m
        }
        searchJob?.cancel()
        allPosts = merged
        lastNarrow = null
        _state.update { it.copy(dayCounts = counts) }
        applyFilter(_state.value.query, pendingJump, resetPage = false)
    }

    private fun loadCrossReplies() {
        crossRepliesJob?.cancel()
        crossRepliesFailure = null
        crossRepliesJob = viewModelScope.launch {
            val accounts = meta?.accounts
            try {
                check(accounts != null && sameAccountOrder(recentAccounts, accounts)) {
                    "Account index versions differ"
                }
                val replies = api.fetchCrossReplies()
                currentCoroutineContext().ensureActive()
                if (accounts == allAccounts) {
                    crossReplies = replies
                    _threadRevision.update { it + 1 }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                crossRepliesFailure = e
            }
        }
    }

    private suspend fun ensureCrossReplies(): Boolean {
        if (meta == null) return false
        if (crossRepliesFailure != null || crossRepliesJob == null || crossRepliesJob?.isCancelled == true) loadCrossReplies()
        val job = crossRepliesJob ?: return false
        job.join()
        return job === crossRepliesJob && !job.isCancelled && crossRepliesFailure == null
    }

    private val threadLoader = ThreadLoader(api)

    suspend fun loadThread(post: GlobalPost): ThreadLoadResult = threadLoader.load(post) {
        if (ensureCrossReplies()) crossReplies[post.tweetId].orEmpty() to allAccounts else null
    }

    /** timeline-recent 拿不到时的兜底：直接走分片清单 */
    private fun loadFullAsInitial(forceNetwork: Boolean) {
        _state.update { it.copy(loading = false) }
        loadFull(forceNetwork)
    }

    fun pickDate(date: String) {
        dateJob?.cancel()
        val months = io.github.twitterarchiver.util.DateUtil.utcMonthsForLocalDate(date)
        val shards = meta?.shards.orEmpty().filter { it.month in months && it.month !in loadedMonths }
        if (shards.isNotEmpty()) {
            val epochs = shards.associate { it.month to generation(it.month) }
            dateJob = viewModelScope.launch {
                for (shard in shards) loadShard(shard, expectedEpoch = epochs.getValue(shard.month))
                activeDate = date
                applyFilter(_state.value.query)
            }
            return
        }
        activeDate = date
        applyFilter(_state.value.query)
    }

    fun clearDate() {
        dateJob?.cancel()
        activeDate = null
        applyFilter(_state.value.query)
    }

    fun clearIndexError() {
        _state.update { it.copy(indexError = null) }
    }

    fun search(q: String) = applyFilter(q)

    /** 多选筛选：传入选中的账号集合（空=全部） */
    fun filterByAccounts(accounts: Set<IndexAccount>) {
        currentFilters = accounts.map { it.r to it.a }.toSet()
        applyFilter(_state.value.query)
    }

    /** 应用账号筛选 + 搜索词 */
    private var searchJob: Job? = null
    private data class Narrow(
        val query: String,
        val result: List<GlobalPost>,
        val date: String?,
        val accounts: Set<Pair<String, String>>
    )

    @Volatile private var lastNarrow: Narrow? = null

    // 合并本地分片可能打断筛选。目标一直保留到对应的分页已经显示并完成滚动。
    private var pendingJump: String? = null

    private fun applyFilter(q: String, jumpTo: String? = null, resetPage: Boolean = true) {
        searchJob?.cancel()
        val debounce = q.isNotBlank() && q != lastNarrow?.query
        pendingJump = jumpTo
        if (resetPage) page = 0
        _state.update { it.copy(query = q, filtering = it.filtering || resetPage || jumpTo != null, jumpTarget = null) }
        val unfiltered = q.isBlank() && currentFilters.isEmpty() && activeDate == null
        if (unfiltered && jumpTo == null) {
            lastNarrow = null
            filtered = allPosts
            emitPage()
            return
        }
        searchJob = viewModelScope.launch {
            if (debounce) delay(SEARCH_DEBOUNCE_MS.milliseconds)
            val prev = lastNarrow
            val posts = allPosts
            val date = activeDate
            val accounts = currentFilters
            val (result, index) = withContext(Dispatchers.Default) {
                val matches = computeFiltered(posts, q, date, accounts, prev)
                matches to if (jumpTo == null) -1 else matches.indexOfFirst { it.tweetId == jumpTo }
            }
            lastNarrow = Narrow(q, result, date, accounts)
            filtered = result
            if (index >= 0) page = maxOf(page, index / pageSize) else pendingJump = null
            emitPage()
        }
    }

    private suspend fun computeFiltered(
        posts: List<GlobalPost>, raw: String, date: String?,
        accounts: Set<Pair<String, String>>, prev: Narrow?
    ): List<GlobalPost> {
        val trimmed = raw.trim()
        val code = SearchUtil.extractTCode(trimmed)
        val fullId = SearchUtil.isFullTweetId(trimmed)
        val previous = prev?.takeIf {
            date == it.date && accounts == it.accounts && SearchUtil.canNarrowQuery(it.query, raw)
        }
        val source = if (previous != null && code == null && !fullId) previous.result
        else if (date == null && accounts.isEmpty()) posts
        else posts.filter {
            (date == null || it.displayDate.startsWith(date)) &&
                (accounts.isEmpty() || (it.account.r to it.account.a) in accounts)
        }
        if (raw.isBlank()) return source
        if (code != null) return source.filter { it.tweetId.endsWith(code) }
        if (fullId) return source.filter { it.tweetId == trimmed }

        val hasAscii = SearchUtil.hasAsciiLetter(raw)
        val lower = raw.lowercase(java.util.Locale.ROOT)
        val context = currentCoroutineContext()
        return source.filterIndexed { index, post ->
            if (index % 1024 == 0) context.ensureActive()
            SearchUtil.matches(post.text, raw, lower, hasAscii) ||
                SearchUtil.matches(post.account.n, raw, lower, hasAscii) ||
                SearchUtil.matches(post.account.u, raw, lower, hasAscii) ||
                post.tweetId.contains(raw)
        }
    }

    fun jumpToPost(post: GlobalPost) {
        dateJob?.cancel()
        val day = post.displayDate
        lastNarrow = null
        activeDate = day.takeIf { it.isNotBlank() }
        applyFilter("", jumpTo = post.tweetId)
    }

    fun clearJumpTarget(id: String) {
        if (pendingJump != id) return
        pendingJump = null
        _state.update { it.copy(jumpTarget = null) }
    }

    fun loadMore() {
        if (!_state.value.canLoadMore || _state.value.filtering) return
        page++
        emitPage()
    }

    private fun emitPage() {
        val end = ((page + 1) * pageSize).coerceAtMost(filtered.size)
        val query = _state.value.query
        val missing = if (filtered.isEmpty() && query.isNotBlank()) {
            SearchUtil.monthFromTweetId(query.trim())?.takeIf { it !in loadedMonths && it in shardMonths }
        } else null
        _state.update { it.copy(
            filtering = false,
            activeDate = activeDate,
            jumpTarget = pendingJump,
            searchTotal = if (query.isBlank()) 0 else filtered.size,
            searchMissingMonth = missing,
            loading = false,
            visible = filtered.take(end),
            totalCount = filtered.size,
            canLoadMore = end < filtered.size,
            accounts = allAccounts,
            filterAccounts = currentFilters
        ) }
    }
}
