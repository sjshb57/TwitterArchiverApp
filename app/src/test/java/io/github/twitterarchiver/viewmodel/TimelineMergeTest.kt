package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.data.IndexAccount
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineMergeTest {
    private fun post(id: String, text: String) =
        GlobalPost(0, text, id, "2026-01-01T00:00:00Z", emptyList(), 0, false, IndexAccount())

    @Test
    fun verifiedShardWinsButStaleShardDoesNotOverrideRecent() {
        val recent = listOf(post("1", "old"), post("2", "recent"), post("3", "only recent"))
        val months = mapOf(
            "2026-01" to listOf(post("1", "corrected")),
            "2025-12" to listOf(post("2", "stale"), post("4", "only historical"))
        )
        val merged = mergeTimelinePosts(recent, months, setOf("2026-01")).associate { it.tweetId to it.text }
        assertEquals(mapOf("1" to "corrected", "2" to "recent", "3" to "only recent", "4" to "only historical"), merged)
    }
}
