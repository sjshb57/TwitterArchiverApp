package io.github.twitterarchiver.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.data.Repository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ProfileStats(
    val loading: Boolean = true,
    val failed: Boolean = false,
    val tweets: Int = 0,
    val images: Int = 0,
    /** 这份数字属于哪个账号，用于避免显示上一个账号的结果 */
    val key: String = ""
)

/** 账号统计。全应用一个实例，内部按 repo/account 缓存结果 */
class ProfileStatsViewModel(private val repo: Repository = Repository.shared) : ViewModel() {

    private val _stats = MutableStateFlow(ProfileStats())
    val stats: StateFlow<ProfileStats> = _stats.asStateFlow()

    private val cache = java.util.concurrent.ConcurrentHashMap<String, ProfileStats>()
    private var job: Job? = null

    fun load(repoName: String, account: String) {
        val key = "$repoName/$account"
        job?.cancel()
        cache[key]?.let { _stats.value = it; return }
        _stats.value = ProfileStats(loading = true, key = key)
        job = viewModelScope.launch {
            val result = try {
                val tweets = repo.getTweets(repoName, account)
                withContext(Dispatchers.Default) {
                    var count = 0
                    var images = 0
                    for (tweet in tweets) {
                        if (tweet.hasFile) {
                            count++
                            images += tweet.images.size
                        }
                    }
                    ProfileStats(loading = false, tweets = count, images = images, key = key)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _stats.value = ProfileStats(loading = false, failed = true, key = key)
                return@launch
            }
            cache[key] = result
            _stats.value = result
        }
    }
}
