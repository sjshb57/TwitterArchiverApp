package io.github.twitterarchiver.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.AppStrings
import io.github.twitterarchiver.data.Profile
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.Tweet
import io.github.twitterarchiver.util.DateUtil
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
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds

private const val SEARCH_DEBOUNCE_MS = 200L

data class ReaderFeed(
    val posts: List<Tweet> = emptyList(),
    val replies: List<Tweet> = emptyList()
)

internal fun buildReaderFeed(ordered: List<Tweet>, pinnedId: String): ReaderFeed {
    val posts = ArrayList<Tweet>()
    val pinned = ArrayList<Tweet>()
    val replies = ArrayList<Tweet>()
    for (tweet in ordered) {
        if (!tweet.hasFile || tweet.isVirtual) continue
        when {
            tweet.isReply -> replies.add(tweet)
            tweet.tweetId == pinnedId || tweet.isPinned -> pinned.add(tweet)
            else -> posts.add(tweet)
        }
    }
    return ReaderFeed(if (pinned.isEmpty()) posts else pinned + posts, replies)
}

data class ReaderState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val refreshError: String? = null,
    val profile: Profile = Profile(),
    val allTweets: List<Tweet> = emptyList(),
    val feed: ReaderFeed = ReaderFeed(),
    val filtering: Boolean = false,
    val replyCounts: Map<String, Int> = emptyMap(),
    val activeDay: String? = null,
    val searchQuery: String = "",
    val ascending: Boolean = false,
    val error: String? = null
)

/** 阅读器：某账号的时间线/日期树/搜索/排序 */
class ReaderViewModel(private val repo: Repository = Repository.shared) : ViewModel() {

    private val _state = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    private var loadJob: Job? = null

    fun load(repoName: String, account: String, forceRefresh: Boolean = false) {
        loadJob?.cancel()
        if (!forceRefresh) searchJob?.cancel()
        loadJob = viewModelScope.launch {
            if (!forceRefresh) _state.value = ReaderState(loading = true)
            else _state.update { it.copy(refreshing = true, refreshError = null) }
            try {
                val profile = try {
                    repo.getProfile(repoName, account, forceRefresh)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!forceRefresh) throw e
                    android.util.Log.w("ReaderViewModel", "Profile refresh failed", e)
                    _state.value.profile
                }
                val raw = repo.getTweets(repoName, account, forceRefresh)
                val (tweets, replyCounts) = withContext(Dispatchers.Default) {
                    val ordered = sortTweets(raw.filter { it.hasFile || it.isVirtual }, false)
                    val counts = HashMap<String, Int>()
                    for (t in ordered) {
                        if (!t.isVirtual && t.isReply && t.conversationId.isNotBlank()) {
                            counts[t.conversationId] = (counts[t.conversationId] ?: 0) + 1
                        }
                    }
                    ordered to counts
                }
                while (true) {
                    val prev = _state.value
                    val feed = withContext(Dispatchers.Default) { applyFilters(tweets, prev, profile.pinned) }
                    val current = _state.value
                    if (!sameFilters(prev, current)) continue
                    searchJob?.cancel()
                    _state.value = current.copy(
                        loading = false, refreshing = false, refreshError = null, error = null,
                        profile = profile, allTweets = tweets, feed = feed, replyCounts = replyCounts, filtering = false
                    )
                    break
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (forceRefresh) _state.update {
                    it.copy(loading = false, refreshing = false,
                        refreshError = AppStrings.get(R.string.load_failed, e.message.orEmpty()))
                }
                else _state.value = ReaderState(loading = false, error = AppStrings.get(R.string.load_failed, e.message.orEmpty()))
            }
        }
    }

    fun clearRefreshError() { _state.update { it.copy(refreshError = null) } }

    private fun localDayOf(t: Tweet): String = DateUtil.localDateOf(t.epochMs, t.timestamp)

    fun selectDay(day: String?) {
        _state.update { it.copy(activeDay = day, searchQuery = "") }
        updateVisible()
    }

    private var searchJob: Job? = null

    fun search(q: String) {
        _state.update { it.copy(searchQuery = q) }
        updateVisible(debounce = q.isNotBlank())
    }

    /** 切换时间排序：旧→新 / 新→旧 */
    fun toggleSort() {
        _state.update { it.copy(ascending = !it.ascending) }
        updateVisible()
    }

    private fun sameFilters(a: ReaderState, b: ReaderState): Boolean =
        a.activeDay == b.activeDay && a.searchQuery == b.searchQuery && a.ascending == b.ascending

    private fun updateVisible(debounce: Boolean = false) {
        searchJob?.cancel()
        _state.update { it.copy(filtering = true) }
        val snapshot = _state.value
        searchJob = viewModelScope.launch {
            if (debounce) delay(SEARCH_DEBOUNCE_MS.milliseconds)
            val feed = withContext(Dispatchers.Default) {
                applyFilters(snapshot.allTweets, snapshot, snapshot.profile.pinned)
            }
            _state.update { current ->
                if (current.allTweets !== snapshot.allTweets || !sameFilters(snapshot, current)) current
                else current.copy(feed = feed, filtering = false)
            }
        }
    }

    private suspend fun matchQuery(list: List<Tweet>, q: String): List<Tweet> {
        SearchUtil.extractTCode(q.trim())?.let { code ->
            return list.filter { it.tweetId.endsWith(code) }
        }
        if (SearchUtil.isFullTweetId(q.trim())) return list.filter { it.tweetId == q.trim() }
        val hasAscii = SearchUtil.hasAsciiLetter(q)
        val lower = q.lowercase(java.util.Locale.ROOT)

        val checkDateTime = q.any { it.isDigit() }
        val context = currentCoroutineContext()
        return list.filterIndexed { index, tweet ->
            if (index % 1024 == 0) context.ensureActive()
            SearchUtil.matches(tweet.text, q, lower, hasAscii) ||
                SearchUtil.matches(tweet.bodyText, q, lower, hasAscii) ||
                tweet.tweetId.contains(q) ||
                (
                    checkDateTime && (
                        localDayOf(tweet).contains(q) ||
                            DateUtil.localTimeOf(tweet.epochMs, tweet.timestamp).contains(q)
                        )
                    )
        }
    }

    private suspend fun applyFilters(all: List<Tweet>, prev: ReaderState, pinnedId: String): ReaderFeed {
        val res = when {
            prev.searchQuery.isNotBlank() -> matchQuery(all, prev.searchQuery)
            prev.activeDay != null -> all.filter { localDayOf(it) == prev.activeDay }
            else -> all
        }
        return buildReaderFeed(if (prev.ascending) sortTweets(res, true) else res, pinnedId)
    }

    private fun sortTweets(list: List<Tweet>, asc: Boolean): List<Tweet> =
        list.sortedWith(DateUtil.timeComparator(asc) { it.epochMs })
}
