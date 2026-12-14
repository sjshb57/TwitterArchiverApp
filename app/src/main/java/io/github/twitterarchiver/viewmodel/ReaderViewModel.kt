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

data class ReaderState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val refreshError: String? = null,
    val profile: Profile = Profile(),
    val allTweets: List<Tweet> = emptyList(),
    val visibleTweets: List<Tweet> = emptyList(),
    val activeDay: String? = null,
    val searchQuery: String = "",
    val ascending: Boolean = false,
    val error: String? = null
)

/** 阅读器：某账号的时间线/日期树/搜索/排序 */
class ReaderViewModel(private val repo: Repository = Repository.shared) : ViewModel() {

    private val _state = MutableStateFlow(ReaderState())
    val state: StateFlow<ReaderState> = _state.asStateFlow()

    private var repoName = ""
    private var account = ""

    private var loadJob: Job? = null

    fun load(repoName: String, account: String, forceRefresh: Boolean = false) {
        this.repoName = repoName
        this.account = account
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
                val tweets = repo.getTweets(repoName, account, forceRefresh)
                    .filter { it.hasFile || it.isVirtual }
                searchJob?.cancel()
                _state.update { prev -> prev.copy(
                    loading = false,
                    refreshing = false,
                    refreshError = null,
                    error = null,
                    profile = profile,
                    allTweets = tweets,
                    visibleTweets = applyFilters(tweets, prev)
                ) }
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
        searchJob?.cancel()
        _state.update { s ->
            val list = if (day == null) s.allTweets else s.allTweets.filter { localDayOf(it) == day }
            s.copy(
                activeDay = day,
                searchQuery = "",
                visibleTweets = sortTweets(list, s.ascending)
            )
        }
    }

    /** 搜索 */
    private var searchJob: Job? = null

    fun search(q: String) {
        searchJob?.cancel()
        _state.update { it.copy(searchQuery = q) }
        if (q.isBlank()) {
            selectDay(_state.value.activeDay)
            _state.update { it.copy(searchQuery = "") }
            return
        }
        searchJob = viewModelScope.launch {
            delay(SEARCH_DEBOUNCE_MS.milliseconds)
            val s = _state.value
            val hit = withContext(Dispatchers.Default) { matchQuery(s.allTweets, q) }
            _state.update { current ->
                if (current.allTweets !== s.allTweets || current.searchQuery != q) current
                else current.copy(visibleTweets = sortTweets(hit, current.ascending))
            }
        }
    }

    /** 切换时间排序：旧→新 / 新→旧 */
    fun toggleSort() {
        _state.update { s -> s.copy(
            ascending = !s.ascending,
            visibleTweets = sortTweets(s.visibleTweets, !s.ascending)
        ) }
    }

    private fun matchQuery(list: List<Tweet>, q: String): List<Tweet> {
        SearchUtil.extractTCode(q.trim())?.let { code ->
            return list.filter { it.tweetId.endsWith(code) }
        }
        if (SearchUtil.isFullTweetId(q.trim())) return list.filter { it.tweetId == q.trim() }
        val hasAscii = SearchUtil.hasAsciiLetter(q)
        val lower = q.lowercase(java.util.Locale.ROOT)

        val checkDateTime = q.any { it.isDigit() }
        return list.filter {
            SearchUtil.matches(it.text, q, lower, hasAscii) ||
                SearchUtil.matches(it.bodyText, q, lower, hasAscii) ||
                it.tweetId.contains(q) ||
                (
                    checkDateTime && (
                        localDayOf(it).contains(q) ||
                            DateUtil.localTimeOf(it.epochMs, it.timestamp).contains(q)
                        )
                    )
        }
    }

    private fun applyFilters(all: List<Tweet>, prev: ReaderState): List<Tweet> {
        val byDay =
            if (prev.activeDay == null) all else all.filter { localDayOf(it) == prev.activeDay }
        val res = if (prev.searchQuery.isBlank()) byDay else matchQuery(all, prev.searchQuery)
        return sortTweets(res, prev.ascending)
    }

    private fun sortTweets(list: List<Tweet>, asc: Boolean): List<Tweet> =
        list.sortedWith(DateUtil.timeComparator(asc) { it.epochMs })
}
