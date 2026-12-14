package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.CrossReply
import io.github.twitterarchiver.data.IndexAccount
import io.github.twitterarchiver.data.ThreadItem
import io.github.twitterarchiver.data.ThreadLoadResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThreadLoaderTest {
    private val local = ThreadLoadResult(null, listOf(
        ThreadItem("1", "owner", "@owner", "", "local", emptyList(), "2026-01-01T00:00:00Z", true, false)
    ))

    @Test
    fun unavailableCrossIndexRetainsLocalReplies() {
        val result = mergeThread("0", local, null)
        assertEquals(local.items, result.items)
        assertTrue(result.repliesIncomplete)
    }

    @Test
    fun invalidAccountIndexNeverUsesAnotherAccount() {
        val replies = listOf(CrossReply(-1, "2", "reply", "2026-01-01T01:00:00Z", "0"))
        val result = mergeThread("0", local, replies to listOf(IndexAccount(r = "a", a = "a")))
        assertEquals(local.items, result.items)
        assertTrue(result.repliesIncomplete)
    }

    @Test
    fun validCrossReplyIsMergedWithoutDuplicates() {
        val replies = listOf(
            CrossReply(0, "1", "duplicate", "2026-01-01T00:00:00Z", "0"),
            CrossReply(0, "2", "reply", "2026-01-01T01:00:00Z", "0")
        )
        val result = mergeThread("0", local, replies to listOf(IndexAccount(r = "a", a = "a", u = "@a")))
        assertEquals(listOf("1", "2"), result.items.map { it.tweetId })
        assertEquals("@a", result.items.last().authorUsername)
        assertFalse(result.repliesIncomplete)
    }
}
