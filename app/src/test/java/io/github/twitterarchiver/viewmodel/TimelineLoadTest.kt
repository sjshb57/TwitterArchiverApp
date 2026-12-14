package io.github.twitterarchiver.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.github.twitterarchiver.data.CrossReply
import io.github.twitterarchiver.data.GitHubApi
import io.github.twitterarchiver.data.GlobalIndexMeta
import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.data.IndexAccount
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.Tweet
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TimelineLoadTest {
    private val releaseA = CompletableDeferred<Unit>()
    private var attempts = 0
    private val repository = object : Repository() {
        override suspend fun getTweets(repo: String, account: String, forceRefresh: Boolean): List<Tweet> {
            if (account == "A") releaseA.await()
            if (account == "C" && ++attempts == 1) throw IOException("offline")
            return listOf(Tweet(file = "t.html", tweetId = account, images = listOf("one.jpg")))
        }
    }

    @Before
    fun setup() = Dispatchers.setMain(StandardTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    // 近期列表加载还会启动清单任务，不能依赖 StateFlow 一定发出短暂的 loadingFull。
    private suspend fun ViewModel.awaitLoads() {
        val parent = viewModelScope.coroutineContext.job
        while (true) {
            val children = parent.children.toList()
            if (children.isEmpty()) return
            children.joinAll()
        }
    }

    private class TimelineApi(var offline: Boolean = false) : GitHubApi() {
        private val author = IndexAccount("repo", "account")
        private val posts = (1..80).map {
            GlobalPost(0, if (it == 65) "needle" else "text", it.toString(), "2026-12-01T12:00:00Z",
                emptyList(), 0, false, author)
        }

        override suspend fun fetchRecentTimeline(forceNetwork: Boolean): Pair<List<IndexAccount>, List<GlobalPost>> {
            if (offline) throw IOException("unavailable")
            return listOf(author) to posts
        }

        override suspend fun fetchGlobalMeta(forceNetwork: Boolean) =
            GlobalIndexMeta(posts.size, "", listOf(author), emptyList())

        override suspend fun fetchCrossReplies() = emptyMap<String, List<CrossReply>>()
    }

    @Test
    fun jumpPublishesTargetOnlyWithThePageContainingIt() = runTest {
        val vm = GlobalTimelineViewModel(TimelineApi())
        vm.awaitLoads()
        vm.search("needle")
        val post = vm.state.first { it.searchTotal == 1 }.visible.single()
        vm.jumpToPost(post)
        val day = vm.state.first { it.jumpTarget == post.tweetId }
        assertEquals(post.displayDate, day.activeDate)
        assertEquals(post, day.visible[64])
    }

    @Test
    fun successfulManifestCannotHideRecentTimelineFailure() = runTest {
        val api = TimelineApi(offline = true)
        val vm = GlobalTimelineViewModel(api)
        vm.awaitLoads()
        assertEquals(80, vm.state.value.globalTotal)
        assertNotNull(vm.state.value.error)
        api.offline = false
        vm.load(force = true)
        vm.awaitLoads()
        assertEquals(30, vm.state.value.visible.size)
        assertNull(vm.state.value.error)
    }

    @Test
    fun slowMediaCannotReplaceTheNextAccount() = runTest {
        val vm = ImagesViewModel(repository)
        vm.load("repo", "A")
        runCurrent()
        vm.load("repo", "B")
        vm.state.first { !it.loading }
        releaseA.complete(Unit)
        vm.awaitLoads()
        assertEquals("B", vm.state.value.all.single().tweetId)
    }

    @Test
    fun cachedStatsStillSupersedePendingRequests() = runTest {
        val vm = ProfileStatsViewModel(repository)
        vm.load("repo", "B")
        vm.stats.first { !it.loading }
        vm.load("repo", "A")
        runCurrent()
        vm.load("repo", "B")
        releaseA.complete(Unit)
        vm.awaitLoads()
        assertEquals("repo/B", vm.stats.value.key)
    }

    @Test
    fun failedStatsCanBeRetried() = runTest {
        val vm = ProfileStatsViewModel(repository)
        vm.load("repo", "C")
        assertTrue(vm.stats.first { !it.loading }.failed)
        vm.load("repo", "C")
        assertEquals(1, vm.stats.first { !it.loading }.tweets)
    }
}
