package io.github.twitterarchiver.data

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class RepositoryTest {
    @get:Rule val folder = TemporaryFolder()

    private class ControlledApi : GitHubApi() {
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        override suspend fun fetchIndexManifest(repo: String): IndexManifest? = null
        override suspend fun fetchIndexBytes(repo: String, account: String): ByteArray {
            if (calls.incrementAndGet() == 1) {
                started.complete(Unit)
                awaitCancellation()
            }
            return """[{"timestamp":"2026-01-01T00:00:00Z","tweet_id":"2"}]""".toByteArray()
        }
    }

    @Test
    fun refreshInvalidatesPreviousInFlightLoad() = runBlocking {
        withTimeout(10_000L) {
            val api = ControlledApi()
            val repo = Repository(api) { folder.root }
            val previous = async { repo.getTweets("repo", "account") }
            api.started.await()
            val fresh = repo.getTweets("repo", "account", forceRefresh = true)
            assertEquals(listOf("2"), fresh.map { it.tweetId })
            assertEquals(fresh, previous.await())
            assertEquals(fresh, repo.getTweets("repo", "account"))
            assertEquals(2, api.calls.get())
        }
    }

    @Test
    fun clearCancelsPreviousLoadAndPreventsDiskRepopulation() = runBlocking {
        withTimeout(10_000L) {
            val api = ControlledApi()
            val repo = Repository(api) { folder.root }
            val previous = async { runCatching { repo.getTweets("repo", "account") } }
            api.started.await()
            repo.clearAllCaches()
            assertTrue(previous.await().exceptionOrNull() is IOException)
            assertFalse(File(folder.root, "index_cache").exists())
            assertEquals(listOf("2"), repo.getTweets("repo", "account").map { it.tweetId })
        }
    }

    @Test
    fun recentTimelineCacheRejectsOldGenerations() {
        val file = File(folder.root, "timeline.json")
        val old = RecentTimelineCache.epoch()
        RecentTimelineCache.beginClear()
        try {
            RecentTimelineCache.write(old, file, byteArrayOf(1))
            assertFalse(file.exists())
        } finally {
            RecentTimelineCache.endClear()
        }
        RecentTimelineCache.write(old, file, byteArrayOf(2))
        assertFalse(file.exists())
        RecentTimelineCache.write(RecentTimelineCache.epoch(), file, byteArrayOf(3))
        assertEquals(3.toByte(), file.readBytes().single())
    }
}
