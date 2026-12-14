package io.github.twitterarchiver.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.AppStrings
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.util.MediaUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 媒体类型 */
enum class MediaType { IMAGE, VIDEO, OTHER }

data class MediaItem(
    val url: String,
    val type: MediaType,
    val tweetId: String = ""
)

data class ImagesState(
    val key: String = "",
    val loading: Boolean = true,
    val all: List<MediaItem> = emptyList(),
    val error: String? = null
)

/** 某账号的全部媒体（图片 + 视频 + 其他如 GIF），按类型可筛选 */
class ImagesViewModel(private val repo: Repository = Repository.shared) : ViewModel() {

    private val _state = MutableStateFlow(ImagesState())
    val state: StateFlow<ImagesState> = _state.asStateFlow()

    private var loadJob: Job? = null

    fun load(repoName: String, account: String) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val key = "$repoName/$account"
            _state.value = ImagesState(key = key)
            try {
                val tweets = repo.getTweets(repoName, account)
                val items = withContext(Dispatchers.Default) {
                    val ordered = tweets.filter { it.hasFile }
                        .sortedWith(io.github.twitterarchiver.util.DateUtil
                            .timeComparator(ascending = false) { it.epochMs })
                    val result = mutableListOf<MediaItem>()
                    val seen = HashSet<Pair<String, String>>()
                    for (t in ordered) {
                        currentCoroutineContext().ensureActive()
                        for (url in MediaUtil.resolveImages(repoName, account, t.images)) {
                            if (seen.add(t.tweetId to url)) result.add(MediaItem(url, classify(url), t.tweetId))
                        }
                        for (rel in t.wantedVideos + t.embeddedVideos) {
                            val url = MediaUtil.resolveAsset(repoName, account, rel)
                            if (seen.add(t.tweetId to url)) result.add(MediaItem(url, MediaType.VIDEO, t.tweetId))
                        }
                    }
                    result
                }
                _state.value = ImagesState(key = key, loading = false, all = items)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                _state.value = ImagesState(key = key, loading = false, error = AppStrings.get(R.string.load_failed, e.message.orEmpty()))
            }
        }
    }

    private fun classify(url: String): MediaType {
        val lower = url.substringAfterLast('.').lowercase()
        return when (lower) {
            "jpg", "jpeg", "png", "webp", "bmp" -> MediaType.IMAGE
            "mp4", "mov", "webm", "m4v" -> MediaType.VIDEO
            "gif" -> MediaType.OTHER
            else -> MediaType.OTHER
        }
    }
}
